package dev.wakemesh.runtime.pairing

import com.google.protobuf.ByteString
import dev.wakemesh.channel.HpkeKeys
import dev.wakemesh.channel.TlsIdentity
import dev.wakemesh.channel.identity
import dev.wakemesh.channel.newKeyStore
import dev.wakemesh.channel.pairing.PairingInvitation
import dev.wakemesh.protocol.DeviceRole
import dev.wakemesh.protocol.MemberRight
import dev.wakemesh.protocol.MembershipTrust
import dev.wakemesh.protocol.VerifiedMembership
import dev.wakemesh.runtime.core.NodeGroup
import dev.wakemesh.runtime.security.NodeKeys
import dev.wakemesh.runtime.storage.GroupRecord
import dev.wakemesh.runtime.storage.StorageException
import java.net.InetAddress
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Two nodes with their managers over a real TLS connection. */
class PairingManagerTest {
    private companion object {
        val stationTls = newKeyStore().identity
        val phoneTls = newKeyStore().identity
        val otherTls = newKeyStore().identity
    }

    private val clock = AtomicLong(1_000)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private inner class Node(tls: TlsIdentity) : PairingHost {
        private val sign = KeyPairGenerator.getInstance("EC")
            .apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        private val keys = NodeKeys(
            tls = tls,
            signKey = ByteString.copyFrom(sign.public.encoded),
            signer = { message -> Signature.getInstance("SHA256withECDSA").run { initSign(sign.private); update(message); sign() } },
            hpke = HpkeKeys.generate(),
        )
        override val model = "SM-X130"
        @Volatile
        var node = NodeGroup(UUID.randomUUID().toString(), 1, null)
        @Volatile
        var isDiskFull = false
        @Volatile
        var address: InetAddress? = InetAddress.getLoopbackAddress()
        val manager = PairingManager(this, scope)
        val group get() = node.group?.verified()?.document

        override suspend fun nodeGroup() = node

        override suspend fun changeGroup(membership: VerifiedMembership, trust: MembershipTrust) {
            if (isDiskFull) throw StorageException("disk is full")
            node = NodeGroup(node.deviceId, membership.document.epoch, GroupRecord.of(membership, trust))
        }

        override fun keys(mayReplace: Boolean) = keys
        override fun localAddress() = address
        override fun monotonicMs() = clock.get()
        override fun utcMs() = clock.get()
        override fun newId() = UUID.randomUUID().toString()

        suspend inline fun <reified S : PairingState> await(crossinline condition: (S) -> Boolean = { true }): S =
            withTimeout(10_000) { manager.state.first { it is S && condition(it) } as S }

        suspend fun problem() = await<PairingState.Failed>().problem
    }

    private val station = Node(stationTls)
    private val phone = Node(phoneTls)

    @AfterEach
    fun close() {
        listOf(station, phone).forEach { it.manager.cancel() }
        scope.cancel()
    }

    private suspend fun Node.code(): String {
        manager.invite(withCode = true)
        return checkNotNull(await<PairingState.Inviting>().code)
    }

    private suspend fun compare(to: Node = station, role: DeviceRole = DeviceRole.BEDROOM, rights: Set<MemberRight> = emptySet()) {
        phone.manager.join(to.code(), role, rights)
        assertEquals(phone.await<PairingState.Comparing>().check, to.await<PairingState.Comparing>().check)
    }

    private suspend fun pair(to: Node = station, role: DeviceRole = DeviceRole.BEDROOM) {
        compare(to, role)
        // The order of the two confirmations does not matter.
        phone.manager.confirm()
        assertTrue(phone.await<PairingState.Comparing>().isConfirmed)
        to.manager.confirm()
        phone.await<PairingState.Done>()
        to.await<PairingState.Done>()
    }

    @Test
    fun `two stations join one after the other`() = runBlocking {
        pair()
        assertEquals(station.group, phone.group)
        val office = Node(otherTls)
        pair(office, DeviceRole.OFFICE)
        assertEquals(3, phone.group?.epoch)
        assertEquals(3, phone.group?.membersCount)
        assertEquals(phone.group, office.group)
        assertEquals(station.group?.groupId, office.group?.groupId)
    }

    @Test
    fun `without a camera both show the fingerprints`() = runBlocking {
        station.manager.invite(withCode = false)
        val invitation = station.await<PairingState.Inviting>()
        assertNull(invitation.code)
        phone.manager.join(invitation.host, invitation.port, DeviceRole.OFFICE, setOf(MemberRight.CONTROL_ACTIVE))
        val onPhone = phone.await<PairingState.Comparing>()
        val onStation = station.await<PairingState.Comparing>()
        assertEquals(onPhone.check, onStation.check)
        assertEquals("SM-X130", onPhone.model)
        assertEquals(setOf(MemberRight.CONTROL_ACTIVE), onStation.rights)
        station.manager.confirm()
        phone.manager.confirm()
        station.await<PairingState.Done>()
        assertNotNull(phone.group)
    }

    @Test
    fun `a station that is a member already is announced and replaced`() = runBlocking {
        pair()
        compare()
        assertTrue(phone.await<PairingState.Comparing>().replacesMember)
        phone.manager.confirm()
        station.manager.confirm()
        station.await<PairingState.Done>()
        phone.await<PairingState.Done>()
        assertEquals(3, station.group?.epoch)
        assertEquals(2, phone.group?.membersCount)
    }

    @Test
    fun `leaving the screen of the station is noticed by the phone at once`() = runBlocking {
        compare()
        station.manager.cancel()
        assertEquals(PairingState.Idle, station.manager.state.value)
        assertEquals(PairingProblem.CONNECTION, phone.problem())
        assertNull(phone.group)
    }

    @Test
    fun `leaving the screen of the phone ends the confirmation of the station`() = runBlocking {
        compare()
        station.manager.confirm()
        phone.manager.cancel()
        assertEquals(PairingProblem.CONNECTION, station.problem())
        assertEquals(PairingState.Idle, phone.manager.state.value)
        assertNull(station.group)
        // Both can start again.
        pair()
    }

    @Test
    fun `an unused invitation expires`() = runBlocking {
        station.code()
        clock.addAndGet(PairingInvitation.LIFETIME_MS)
        assertEquals(PairingProblem.EXPIRED, station.problem())
    }

    @Test
    fun `a full disk is reported on both sides`() = runBlocking {
        station.isDiskFull = true
        compare()
        station.manager.confirm()
        phone.manager.confirm()
        assertEquals(PairingProblem.STORAGE, station.problem())
        assertEquals(PairingProblem.STORAGE, phone.problem())
        assertNull(station.group)
        // The phone has used the epoch, so the next attempt replaces the station that never joined.
        station.isDiskFull = false
        compare()
        assertTrue(phone.await<PairingState.Comparing>().replacesMember)
    }

    @Test
    fun `a second phone with the same code is refused`() = runBlocking {
        val code = station.code()
        phone.manager.join(code, DeviceRole.BEDROOM, emptySet())
        phone.await<PairingState.Comparing>()
        val late = Node(otherTls)
        late.manager.join(code, DeviceRole.BEDROOM, emptySet())
        assertEquals(PairingProblem.ALREADY_USED, late.problem())
        assertInstanceOf(PairingState.Comparing::class.java, station.manager.state.value)
        Unit
    }

    @Test
    fun `what cannot work is said before anything is sent`() = runBlocking {
        phone.manager.join("https://example.org", DeviceRole.BEDROOM, emptySet())
        assertEquals(PairingProblem.BAD_CODE, phone.problem())
        phone.manager.join("example.org", 80, DeviceRole.BEDROOM, emptySet())
        assertEquals(PairingProblem.BAD_CODE, phone.problem())
        station.address = null
        station.manager.invite(withCode = true)
        assertEquals(PairingProblem.NO_NETWORK, station.problem())
        station.address = InetAddress.getLoopbackAddress()
        pair()
        phone.manager.invite(withCode = true)
        assertEquals(PairingProblem.OWNS_GROUP, phone.problem())
        station.manager.join(Node(otherTls).code(), DeviceRole.OFFICE, emptySet())
        assertEquals(PairingProblem.NOT_OWNER, station.problem())
    }

    @Test
    fun `the state does not reveal the code`() = runBlocking {
        val code = station.code()
        assertTrue(code !in station.manager.state.value.toString())
    }
}
