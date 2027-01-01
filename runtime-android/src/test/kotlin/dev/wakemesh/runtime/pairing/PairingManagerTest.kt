package dev.wakemesh.runtime.pairing

import com.google.protobuf.ByteString
import dev.wakemesh.channel.TlsIdentity
import dev.wakemesh.channel.identity
import dev.wakemesh.channel.newKeyStore
import dev.wakemesh.channel.pairing.PairingInvitation
import dev.wakemesh.protocol.DeviceRole
import dev.wakemesh.protocol.MemberRight
import dev.wakemesh.protocol.MembershipTrust
import dev.wakemesh.protocol.VerifiedMembership
import dev.wakemesh.runtime.core.NodeGroup
import dev.wakemesh.runtime.storage.GroupRecord
import dev.wakemesh.runtime.storage.StorageException
import java.net.InetAddress
import java.net.Socket
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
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

    private inner class Node(tls: TlsIdentity, io: CoroutineDispatcher = Dispatchers.IO) : PairingHost {
        private val keys = testKeys(tls) { beforeSigning() }
        override val model = "SM-X130"
        @Volatile
        var node = NodeGroup(UUID.randomUUID().toString(), 1, null)
        @Volatile
        var isAllowed = true
        @Volatile
        var isDiskFull = false
        @Volatile
        var address: InetAddress? = InetAddress.getLoopbackAddress()
        @Volatile
        var beforeSigning: () -> Unit = {}
        val manager = PairingManager(this, scope, io)
        val group get() = node.group?.verified()?.document

        override suspend fun nodeGroup() = node

        override suspend fun changeGroup(membership: VerifiedMembership, trust: MembershipTrust) {
            if (isDiskFull) throw StorageException("disk is full")
            node = NodeGroup(node.deviceId, membership.document.epoch, GroupRecord.of(membership, trust))
        }

        /** Group, device and address. */
        @Volatile
        var remembered: Triple<String, String, InetAddress>? = null

        override fun rememberAddress(groupId: String, deviceId: String, address: InetAddress) {
            remembered = Triple(groupId, deviceId, address)
        }

        override fun keys(mayReplace: Boolean) = keys
        override val mayUseNetwork get() = isAllowed
        override fun localAddress() = address
        override fun bindToLocalNetwork(socket: Socket, target: InetAddress) = Unit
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
        val group = checkNotNull(phone.group).groupId
        assertEquals(Triple(group, station.node.deviceId, InetAddress.getLoopbackAddress()), phone.remembered)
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
    fun `a station whose record of the group is damaged can join again`() = runBlocking {
        pair()
        val damaged = checkNotNull(station.node.group).copy(message = ByteString.copyFromUtf8("damaged"))
        station.node = station.node.copy(group = damaged)
        pair()
        assertEquals(phone.group, station.group)
        assertEquals(3, station.group?.epoch)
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
    fun `nothing is saved on the phone after its owner has left`() = runBlocking {
        phone.beforeSigning = { phone.manager.cancel() }
        compare()
        station.manager.confirm()
        phone.manager.confirm()
        assertEquals(PairingProblem.CONNECTION, station.problem())
        assertEquals(PairingState.Idle, phone.manager.state.value)
        // The station notices the end before the phone has come to the saving.
        withTimeout(10_000) { scope.coroutineContext.job.children.toList().joinAll() }
        assertNull(phone.group)
        assertNull(station.group)
    }

    @Test
    fun `nothing is saved on the station after its owner has left`() = runBlocking {
        // No work that is started from now on runs, so leaving has to work without it.
        val io = HoldingDispatcher()
        val slow = Node(otherTls, io)
        compare(slow)
        slow.manager.confirm()
        assertTrue(slow.await<PairingState.Comparing>().isConfirmed)
        io.isHolding = true
        slow.manager.cancel()
        phone.manager.confirm()
        assertEquals(PairingProblem.CONNECTION, phone.problem())
        assertNull(slow.group)
        io.release()
    }

    @Test
    fun `the other device hears a no`() = runBlocking {
        compare()
        station.manager.decline()
        assertEquals(PairingProblem.DECLINED, phone.problem())
        assertEquals(PairingState.Idle, station.manager.state.value)
        compare()
        station.manager.confirm()
        phone.manager.decline()
        assertEquals(PairingProblem.DECLINED, station.problem())
        assertEquals(PairingState.Idle, phone.manager.state.value)
        assertNull(phone.group)
        assertNull(station.group)
    }

    @Test
    fun `a station that still compares hears the no of the phone`() = runBlocking {
        compare()
        phone.manager.decline()
        assertEquals(PairingProblem.DECLINED, station.problem())
        assertNull(station.group)
        compare()
        phone.manager.cancel()
        assertEquals(PairingProblem.CONNECTION, station.problem())
        pair()
    }

    @Test
    fun `a comparison that nobody answers expires`() = runBlocking {
        compare()
        clock.addAndGet(PairingInvitation.LIFETIME_MS)
        assertEquals(PairingProblem.EXPIRED, station.problem())
    }

    @Test
    fun `a station says that it leaves the group of another phone`() = runBlocking {
        pair()
        compare()
        assertFalse(station.await<PairingState.Comparing>().leavesGroup)
        val other = Node(otherTls)
        other.manager.join(station.code(), DeviceRole.OFFICE, emptySet())
        assertTrue(station.await<PairingState.Comparing>().leavesGroup)
        other.manager.cancel()
    }

    @Test
    fun `a new attempt ends the running one`() = runBlocking {
        compare()
        val code = station.code()
        assertEquals(PairingProblem.CONNECTION, phone.problem())
        phone.manager.join(code, DeviceRole.BEDROOM, emptySet())
        phone.await<PairingState.Comparing>()
        station.await<PairingState.Comparing>()
        Unit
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
    fun `what cannot work is said`() = runBlocking {
        phone.manager.join("https://example.org", DeviceRole.BEDROOM, emptySet())
        assertEquals(PairingProblem.BAD_CODE, phone.problem())
        phone.manager.join("example.org", 80, DeviceRole.BEDROOM, emptySet())
        assertEquals(PairingProblem.BAD_CODE, phone.problem())
        station.address = null
        station.manager.invite(withCode = true)
        assertEquals(PairingProblem.NO_NETWORK, station.problem())
        station.address = InetAddress.getLoopbackAddress()
        station.isAllowed = false
        station.manager.invite(withCode = true)
        assertEquals(PairingProblem.NO_PERMISSION, station.problem())
        station.isAllowed = true
        phone.isAllowed = false
        phone.manager.join("127.0.0.1", 80, DeviceRole.BEDROOM, emptySet())
        assertEquals(PairingProblem.NO_PERMISSION, phone.problem())
        phone.isAllowed = true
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

/** Runs everything on [Dispatchers.IO] until it holds. */
private class HoldingDispatcher : CoroutineDispatcher() {
    private val held = CopyOnWriteArrayList<Pair<CoroutineContext, Runnable>>()

    @Volatile
    var isHolding = false

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        if (isHolding) held += context to block else Dispatchers.IO.dispatch(context, block)
    }

    fun release() {
        isHolding = false
        held.forEach { (context, block) -> Dispatchers.IO.dispatch(context, block) }
    }
}
