package dev.wakemesh.runtime.core

import dev.wakemesh.channel.identity
import dev.wakemesh.channel.newKeyStore
import dev.wakemesh.channel.pairing.GroupOwner
import dev.wakemesh.channel.pairing.NodeIdentity
import dev.wakemesh.protocol.DeviceRole
import dev.wakemesh.runtime.pairing.testKeys
import java.io.File
import java.util.UUID
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/** A node that has joined the group of a phone. */
class StationEditTest {
    @TempDir
    lateinit var directory: File

    private suspend fun join(device: CoreDevice) {
        val node = device.core.nodeGroup()
        val phone = testKeys(newKeyStore().identity)
        val station = testKeys(newKeyStore().identity)
        val owner = NodeIdentity(UUID.randomUUID().toString(), phone.tlsPublicKey, phone.signKey, phone.hpke.publicKey)
        val member = NodeIdentity(node.deviceId, station.tlsPublicKey, station.signKey, station.hpke.publicKey)
        val composition = GroupOwner(owner, phone.signer)
            .found(UUID.randomUUID().toString(), node.epoch + 1, member.asMember(DeviceRole.BEDROOM))
        device.core.changeGroup(composition, composition.nextTrust)
    }

    @Test
    fun `the alarms of a station can still be changed after a managing confirmation`() = runTest {
        val device = CoreDevice(this, directory).also { it.core.refresh() }
        assertEquals(EditResult.SAVED, device.save(daily(device)))
        val id = device.onlyAlarm().alarmId.value
        val ordinary = PrivateUi(device)
        testScheduler.runCurrent()
        assertTrue(ordinary.views.last().canEdit)

        join(device)
        testScheduler.runCurrent()
        // The open screen learns it at once, and the refusal says what to do.
        assertFalse(ordinary.views.last().canEdit)
        val off = daily(device, alarmId = id, base = 1, enabled = false)
        assertEquals(EditResult.ADMIN_REQUIRED, ordinary.edit(off))
        assertEquals(EditResult.ADMIN_REQUIRED, ordinary.edit(AlarmEdit.Remove(id, 1)))
        assertEquals(EditResult.ADMIN_REQUIRED, ordinary.edit(daily(device, "08:00")))

        val managing = PrivateUi(device, manages = true)
        testScheduler.runCurrent()
        assertTrue(managing.views.last().canEdit)
        assertEquals(EditResult.SAVED, managing.edit(off))
        assertEquals(EditResult.SAVED, managing.edit(daily(device, "08:00")))
        assertEquals(EditResult.SAVED, managing.edit(AlarmEdit.Remove(id, 2)))
    }
}
