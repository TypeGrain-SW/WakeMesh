package dev.wakemesh.runtime.core

import com.google.protobuf.ByteString
import dev.wakemesh.channel.HpkeKeys
import dev.wakemesh.channel.pairing.GroupOwner
import dev.wakemesh.channel.pairing.NodeIdentity
import dev.wakemesh.domain.model.DeviceId
import dev.wakemesh.domain.model.Phase
import dev.wakemesh.protocol.DeviceRole
import dev.wakemesh.protocol.MemberRight
import dev.wakemesh.protocol.VerifiedMembership
import dev.wakemesh.runtime.storage.StorageException
import java.io.File
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

private const val GROUP = "10000000-0000-4000-8000-000000000001"
private const val PHONE = "20000000-0000-4000-8000-000000000001"

private fun ecKeys(): KeyPair =
    KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()

/** A composition is saved together with the state and never costs an alarm. */
class GroupStorageTest {
    @TempDir
    lateinit var directory: File

    private val signKeys = ecKeys()
    private val phone = identity(PHONE, signKeys)
    private val owner = GroupOwner(phone) { message ->
        Signature.getInstance("SHA256withECDSA").run {
            initSign(signKeys.private)
            update(message)
            sign()
        }
    }

    private fun identity(id: String, sign: KeyPair = ecKeys()) = NodeIdentity(
        deviceId = id,
        tlsKey = ByteString.copyFrom(ecKeys().public.encoded),
        signKey = ByteString.copyFrom(sign.public.encoded),
        hpkeKey = HpkeKeys.generate().publicKey,
    )

    private fun CoreDevice.composition(epoch: Long = 2, rights: Set<MemberRight> = emptySet()): VerifiedMembership =
        owner.found(GROUP, epoch, identity(state.self.value).asMember(DeviceRole.BEDROOM, rights))

    private suspend fun CoreDevice.join(composition: VerifiedMembership) =
        core.changeGroup(composition, composition.nextTrust)

    private suspend fun failureOf(block: suspend () -> Unit): Throwable? = runCatching { block() }.exceptionOrNull()

    @Test
    fun `the composition survives a restart and later changes, and the own alarm still rings`() = runTest {
        val device = CoreDevice(this, directory)
        device.core.refresh()
        assertEquals(EditResult.SAVED, device.save(daily(device)))
        val composition = device.composition(rights = setOf(MemberRight.CONTROL_ACTIVE))
        device.join(composition)
        assertEquals(DeviceId(PHONE), device.state.household.ownerId)
        assertEquals(setOf(device.state.self), device.state.household.controllers)

        device.advanceTo("2027-01-04T07:00")
        assertEquals(Phase.RINGING, device.phase(device.occurrence("2027-01-04")))
        device.restartProcess()
        device.core.refresh()
        assertEquals(2, device.state.household.membershipEpoch)
        val saved = checkNotNull(device.memory.saved().group)
        assertEquals(composition.message, checkNotNull(saved.verified()).message)
        assertEquals(composition.nextTrust, saved.trust)
    }

    @Test
    fun `nothing changes when the disk is full`() = runTest {
        val device = CoreDevice(this, directory)
        device.core.refresh()
        val before = device.state
        device.diskFull = true
        assertInstanceOf(StorageException::class.java, failureOf { device.join(device.composition()) })
        assertEquals(before.household, device.state.household)
        device.diskFull = false
        device.restartProcess()
        device.core.refresh()
        assertEquals(before.household, device.state.household)
        assertNull(device.memory.saved().group)
    }

    @Test
    fun `an older composition and one without this node are refused`() = runTest {
        val device = CoreDevice(this, directory)
        device.core.refresh()
        val current = device.composition(epoch = 5)
        device.join(current)
        val foreign = owner.found(GROUP, 6, identity("20000000-0000-4000-8000-000000000009").asMember(DeviceRole.OFFICE))
        for (refused in listOf(device.composition(epoch = 5), device.composition(epoch = 4), foreign)) {
            assertInstanceOf(IllegalArgumentException::class.java, failureOf { device.join(refused) })
        }
        val newer = device.composition(epoch = 6)
        val wrongTrust = newer.nextTrust.copy(ownerSignKey = ByteString.copyFrom(ecKeys().public.encoded))
        assertInstanceOf(IllegalArgumentException::class.java, failureOf { device.core.changeGroup(newer, wrongTrust) })
        assertEquals(current.message, device.memory.saved().group?.verified()?.message)
        assertEquals(5, device.state.household.membershipEpoch)
    }

    @Test
    fun `a node that is locked or works without its database does not join`() = runTest {
        val device = CoreDevice(this, directory)
        device.core.refresh()
        assertEquals(EditResult.SAVED, device.save(daily(device)))
        val composition = device.composition()
        device.boot()
        assertInstanceOf(StorageException::class.java, failureOf { device.join(composition) })
        device.unlocked = true
        device.core.onUserUnlocked()
        device.join(composition)
        assertEquals(2, device.state.household.membershipEpoch)
    }

    @Test
    fun `a damaged composition does not cost the alarms`() = runTest {
        val device = CoreDevice(this, directory)
        device.core.refresh()
        assertEquals(EditResult.SAVED, device.save(daily(device)))
        val composition = device.composition()
        device.join(composition)
        val saved = device.memory.saved()
        val group = checkNotNull(saved.group)
        val damaged = listOf(
            group.copy(message = ByteString.copyFromUtf8("rubbish")),
            group.copy(message = group.message.substring(0, group.message.size() - 1)),
            group.copy(trust = group.trust.copy(ownerSignKey = ByteString.copyFrom(ecKeys().public.encoded))),
        )
        var last = saved
        for (record in damaged) {
            last = device.memory.commit(last, last.state, record)
            assertNull(device.memory.saved().group?.verified())
        }
        device.restartProcess()
        device.core.refresh()
        assertEquals(1, device.state.alarms.size)
        device.advanceTo("2027-01-04T07:00")
        assertEquals(Phase.RINGING, device.phase(device.occurrence("2027-01-04")))
    }
}
