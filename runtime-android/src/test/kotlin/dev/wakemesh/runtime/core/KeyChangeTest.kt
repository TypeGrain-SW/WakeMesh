package dev.wakemesh.runtime.core

import dev.wakemesh.channel.FrameOpener
import dev.wakemesh.channel.FrameRefusal
import dev.wakemesh.channel.FrameSealer
import dev.wakemesh.channel.OpenResult
import dev.wakemesh.channel.SealResult
import dev.wakemesh.channel.pairing.GroupOwner
import dev.wakemesh.delivery.ack
import dev.wakemesh.domain.model.DeviceId
import dev.wakemesh.domain.model.Input
import dev.wakemesh.domain.model.MessageId
import dev.wakemesh.domain.model.Phase
import dev.wakemesh.domain.model.ReconcileReason
import dev.wakemesh.domain.publicapi.PublicAction
import dev.wakemesh.protocol.AckReason
import dev.wakemesh.protocol.AckResult
import dev.wakemesh.protocol.DeviceRole
import dev.wakemesh.protocol.EnvelopeHeader
import dev.wakemesh.protocol.Payload
import dev.wakemesh.protocol.WireCodec
import dev.wakemesh.runtime.receiver.WakeSource
import dev.wakemesh.runtime.security.OWN_UID
import dev.wakemesh.runtime.security.SessionManager
import dev.wakemesh.runtime.storage.StorageException
import java.io.File
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir

/** The phone replaces its signing key (ADR-007). Both keys are in the fake key store, as in the real one. */
@OptIn(ExperimentalCoroutinesApi::class)
class KeyChangeTest {
    @TempDir
    lateinit var directory: File

    private fun onPair(block: suspend TestScope.(DevicePair) -> Unit) = runTest { block(DevicePair(this, directory)) }

    private suspend fun DevicePair.replaceKey() {
        phone.core.replaceSignKey()
        test.runCurrent()
    }

    private val CoreDevice.epoch get() = state.household.membershipEpoch

    private suspend fun CoreDevice.changes() = memory.saved().keyChanges

    private suspend fun DevicePair.keyInForce() =
        checkNotNull(phone.memory.saved().group?.verified()).nextTrust.ownerSignKey

    private suspend fun DevicePair.checkHourly() {
        phone.core.submit(Input.Reconcile(ReconcileReason.PERIODIC), WakeSource.SYSTEM)
        test.runCurrent()
    }

    /** Plans and a Stop pass in both directions. */
    private suspend fun DevicePair.assertTheyWorkTogether(time: String) {
        saveForBoth(time)
        assertEquals(phone.state.alarms.keys, station.state.alarms.keys)
        assertTrue(phone.outbox.rows.isEmpty())
        advanceBothTo("2027-01-04T$time")
        assertTrue(phone.playing.isNotEmpty() && station.playing.isNotEmpty())
        station.hub.openPublic(OWN_UID) {}.act(OWN_UID, checkNotNull(station.public.station.ringing).token, PublicAction.STOP)
        test.runCurrent()
        assertTrue(phone.playing.isEmpty() && station.playing.isEmpty())
    }

    @Test
    fun `a connected station takes the new key at once, and the old one goes`() = onPair {
        it.start()
        it.connect()
        val old = it.phone.keys.signKey
        it.replaceKey()

        assertEquals(listOf(3L, 3L), listOf(it.phone.epoch, it.station.epoch))
        assertTrue(it.phone.changes().isEmpty())
        assertEquals(1, it.phone.signKeys.count)
        assertNotEquals(old, it.phone.keys.signKey)
        assertEquals(it.phone.keys.signKey, it.keyInForce())
        it.assertTheyWorkTogether("07:00")

        // The places change their roles, so the new key now comes first.
        it.replaceKey()
        assertEquals(4, it.station.epoch)
        assertEquals(1, it.phone.signKeys.count)
    }

    @Test
    fun `a station that was away takes the change first, also after a restart and another composition`() = onPair {
        it.startWithAlarm()
        it.disconnect()
        it.replaceKey()
        assertEquals(setOf(it.station.state.self.value), it.phone.changes().keys)
        assertEquals(2, it.phone.signKeys.count)
        val current = checkNotNull(it.phone.memory.saved().group?.verified())
        val third = strangerKeys().identityOf(THIRD).asMember(DeviceRole.OFFICE)
        val keys = checkNotNull(it.phone.keys.signingIn(current, it.phone.state.self.value))
        val owner = GroupOwner(keys.identityOf(it.phone.state.self.value), keys.signer)
        it.phone.core.changeGroup(owner.add(current, third, mayReplace = false), current.nextTrust)

        it.phone.restartProcess()
        it.phone.core.refresh()
        it.connect()
        assertEquals(listOf(4L, 4L), listOf(it.phone.epoch, it.station.epoch))
        // The new station has never known the old key.
        assertTrue(it.phone.changes().isEmpty())
        assertEquals(1, it.phone.signKeys.count)
        it.saveForBoth("08:00")
        assertEquals(2, it.station.state.alarms.size)
    }

    @Test
    fun `the station gets the change when only it speaks, and its Stop is not lost`() = onPair {
        it.startWithAlarm()
        it.disconnect()
        it.replaceKey()
        it.advanceBothTo("2027-01-04T07:00")
        it.station.hub.openPublic(OWN_UID) {}.act(OWN_UID, checkNotNull(it.station.public.station.ringing).token, PublicAction.STOP)
        assertEquals(setOf(it.ring()), it.phone.playing)
        it.connect(phoneSpeaks = false)
        advanceTimeBy(2_000)
        runCurrent()

        assertEquals(3, it.station.epoch)
        assertTrue(it.phone.playing.isEmpty())
        assertEquals(Phase.DISMISSED, it.phone.phase(it.ring()))
        assertTrue(it.phone.changes().isEmpty() && it.station.outbox.rows.isEmpty())
    }

    @Test
    fun `any later frame confirms the change when the answer was lost`() = onPair {
        it.startWithAlarm()
        it.disconnect()
        it.replaceKey()
        val toStation = mutableListOf<ByteArray>()
        it.onWay = { frame -> toStation += frame; null }
        it.connect()
        it.disconnect()
        // The station takes the change, but nothing that it says arrives.
        toStation.forEach { frame -> it.station.core.onFrame(it.phone.state.self, frame) }
        assertEquals(3, it.station.epoch)
        assertEquals(1, it.phone.changes().size)

        it.onWay = { frame -> frame }
        it.connect()
        assertTrue(it.phone.changes().isEmpty())
        it.saveForBoth("08:00")
        assertEquals(2, it.station.state.alarms.size)
    }

    @Test
    fun `the change is repeated every hour and holds the second replacement back`() = onPair {
        it.startWithAlarm()
        it.onWay = { null }
        it.replaceKey()
        assertThrows<IllegalArgumentException> { it.phone.core.replaceSignKey() }
        assertEquals(2, it.phone.signKeys.count)
        assertEquals(3, it.phone.epoch)

        it.onWay = { frame -> frame }
        it.checkHourly()
        assertEquals(3, it.station.epoch)
        assertTrue(it.phone.changes().isEmpty())
        it.replaceKey()
        assertEquals(4, it.station.epoch)
    }

    @Test
    fun `a station that was removed before the replacement still learns it`() = onPair {
        it.startWithAlarm()
        it.disconnect()
        it.removeStation()
        it.replaceKey()
        it.addThird()
        assertEquals(1, it.phone.changes().size)
        assertEquals(2, it.phone.signKeys.count)

        it.connect()
        assertTrue(it.station.isAlone())
        assertTrue(it.phone.memory.saved().farewells.isEmpty() && it.phone.changes().isEmpty())
        assertEquals(1, it.phone.signKeys.count)
    }

    /** Another composition after the change: the removed station could not check it. */
    private suspend fun DevicePair.addThird() {
        val current = checkNotNull(phone.memory.saved().group?.verified())
        val keys = checkNotNull(phone.keys.signingIn(current, phone.state.self.value))
        val third = strangerKeys().identityOf(THIRD).asMember(DeviceRole.OFFICE)
        val next = GroupOwner(keys.identityOf(phone.state.self.value), keys.signer).add(current, third, mayReplace = false)
        phone.core.changeGroup(next, current.nextTrust)
    }

    @Test
    fun `a station that is removed before it has taken the change takes both`() = onPair {
        it.startWithAlarm()
        it.disconnect()
        it.replaceKey()
        it.removeStation()
        assertEquals(1, it.phone.changes().size)
        assertEquals(1, it.phone.memory.saved().farewells.size)

        it.connect()
        assertTrue(it.station.isAlone())
        assertTrue(it.phone.memory.saved().farewells.isEmpty() && it.phone.changes().isEmpty())
        assertEquals(1, it.phone.signKeys.count)
    }

    @Test
    fun `a station that is paired again with other keys does not hold the old key`() = onPair {
        it.startWithAlarm()
        it.disconnect()
        it.replaceKey()
        val current = checkNotNull(it.phone.memory.saved().group?.verified())
        val keys = checkNotNull(it.phone.keys.signingIn(current, it.phone.state.self.value))
        val reset = strangerKeys().identityOf(it.station.state.self.value).asMember(DeviceRole.BEDROOM)
        val next = GroupOwner(keys.identityOf(it.phone.state.self.value), keys.signer).add(current, reset, mayReplace = true)
        it.phone.core.changeGroup(next, current.nextTrust)
        assertTrue(it.phone.changes().isEmpty())
        it.checkHourly()
        assertEquals(1, it.phone.signKeys.count)
    }

    @Test
    fun `a replacement that the phone could not save has not happened`() = onPair {
        it.start()
        it.connect()
        val old = it.keyInForce()
        it.phone.diskFull = true
        assertThrows<StorageException> { it.phone.core.replaceSignKey() }
        it.checkHourly()
        // Until a write succeeds nobody knows which key the disk names.
        assertEquals(2, it.phone.signKeys.count)
        it.phone.diskFull = false
        it.checkHourly()
        assertEquals(1, it.phone.signKeys.count)
        assertEquals(old, it.phone.keys.signKey)
        assertEquals(2, it.phone.epoch)
        it.assertTheyWorkTogether("08:00")
    }

    @Test
    fun `a full disk does not hold up a station that has taken the change`() = onPair {
        it.startWithAlarm()
        it.disconnect()
        it.replaceKey()
        it.phone.diskFull = true
        it.connect()
        assertEquals(3, it.station.epoch)
        assertEquals(1, it.phone.changes().size)
        it.advanceBothTo("2027-01-04T07:00")
        it.station.hub.openPublic(OWN_UID) {}.act(OWN_UID, checkNotNull(it.station.public.station.ringing).token, PublicAction.STOP)
        runCurrent()
        assertTrue(it.phone.playing.isEmpty())

        it.phone.diskFull = false
        it.checkHourly()
        assertTrue(it.phone.changes().isEmpty())
        assertEquals(1, it.phone.signKeys.count)
    }

    @Test
    fun `an old key that the key store does not delete goes later`() = onPair {
        it.startWithAlarm()
        it.disconnect()
        it.replaceKey()
        it.phone.signKeys.isBroken = true
        it.connect()
        assertTrue(it.phone.changes().isEmpty())
        assertEquals(2, it.phone.signKeys.count)
        // The composition chooses the signer although the old key comes first.
        it.saveForBoth("08:00")
        assertEquals(2, it.station.state.alarms.size)

        it.phone.signKeys.isBroken = false
        it.checkHourly()
        assertEquals(1, it.phone.signKeys.count)
    }

    @Test
    fun `a frame that the station has not signed confirms nothing`() = onPair {
        it.startWithAlarm()
        it.disconnect()
        it.replaceKey()
        it.phone.core.onFrame(it.station.state.self, byteArrayOf(1, 2, 3))
        it.phone.core.onFrame(DeviceId(THIRD), byteArrayOf(1, 2, 3))
        assertEquals(1, it.phone.changes().size)
    }

    /** What the phone has sent to the station, as a station that does not know the change yet reads it. */
    private fun DevicePair.asTheStationReads(frames: List<ByteArray>): List<OpenResult> {
        val opener = FrameOpener(station.state.self.value, station.keys.hpke, WireCodec())
        return frames.map { frame -> opener.open(frame, composition, station.clock.utcMs) }
            .filter { it != OpenResult.Rejected(FrameRefusal.NOT_FOR_US) }
    }

    @Test
    fun `a station that lags gets nothing but the change`() = onPair {
        it.startWithAlarm()
        it.disconnect()
        it.replaceKey()
        val frames = mutableListOf<ByteArray>()
        it.onWay = { frame -> frames += frame; null }
        it.connect()
        it.saveForBoth("08:00")
        advanceTimeBy(10_000)
        runCurrent()

        val read = it.asTheStationReads(frames)
        assertTrue(read.isNotEmpty())
        // Everything else would be signed with a key that it does not know.
        assertTrue(read.all { result -> (result as? OpenResult.Accepted)?.message?.payload is Payload.Membership }, read.toString())
        assertTrue(it.phone.outbox.rows.isNotEmpty(), "the plan waits")

        it.onWay = { frame -> frame }
        it.checkHourly()
        runCurrent()
        assertEquals(2, it.station.state.alarms.size)
    }

    @Test
    fun `a refusal of the change is not answered with the change`() = onPair {
        it.startWithAlarm()
        it.disconnect()
        it.replaceKey()
        val frames = mutableListOf<ByteArray>()
        it.onWay = { frame -> frames += frame; null }
        it.connect()
        frames.clear()

        val (phone, station) = it.phone.state.self.value to it.station.state.self.value
        val now = it.station.clock.utcMs
        val header = EnvelopeHeader(PAIR_GROUP, station, phone, "d0000000-0000-4000-8000-000000000001", 2, now, now + 60_000)
        val refusal = Payload.Ack(ack(MessageId("d0000000-0000-4000-8000-000000000002"), AckResult.REJECTED, AckReason.FORBIDDEN))
        val sealed = FrameSealer(station, it.station.keys.signer, WireCodec()).seal(header, refusal, it.composition) as SealResult.Sealed
        it.phone.core.onFrame(it.station.state.self, sealed.frame)
        runCurrent()
        assertTrue(it.asTheStationReads(frames).isEmpty())
        assertEquals(1, it.phone.changes().size)
    }

    @Test
    fun `only the owner replaces its key`() = onPair {
        it.start()
        assertThrows<IllegalArgumentException> { it.station.core.replaceSignKey() }
        assertEquals(1, it.station.signKeys.count)
    }

    private suspend fun DevicePair.managing(device: CoreDevice) = PrivateUi(device, manages = true).also { test.runCurrent() }

    private fun PrivateUi.awaiting() = views.last().devices.filter { it.awaitsKey }.map { it.deviceId }

    @Test
    fun `the screen replaces the key and shows who has not confirmed it`() = onPair {
        it.startWithAlarm()
        it.disconnect()
        val station = it.station.state.self.value
        val ui = it.managing(it.phone)
        assertEquals(GroupResult.DONE, ui.replaceKey())
        runCurrent()
        assertEquals(listOf(station), ui.awaiting())
        // The second one has to wait.
        assertEquals(GroupResult.FAILED, ui.replaceKey())
        assertEquals(3, it.phone.epoch)

        it.connect()
        assertTrue(ui.awaiting().isEmpty())
        assertEquals(GroupResult.DONE, ui.replaceKey())
        runCurrent()
        assertEquals(4, it.station.epoch)
        assertTrue(ui.awaiting().isEmpty())
    }

    @Test
    fun `a removed station that is gone is forgotten, and the key can be replaced again`() = onPair {
        it.startWithAlarm()
        it.disconnect()
        val station = it.station.state.self.value
        val ui = it.managing(it.phone)
        assertEquals(GroupResult.DONE, ui.replaceKey())
        // A member is not forgotten: it would stay in the group without the new key.
        assertEquals(GroupResult.FAILED, ui.forget(station))
        assertEquals(1, it.phone.changes().size)

        assertEquals(GroupResult.DONE, ui.remove(station))
        runCurrent()
        assertEquals(listOf(station), ui.awaiting())
        assertEquals(GroupResult.FAILED, ui.replaceKey())
        assertEquals(GroupResult.DONE, ui.forget(station))
        runCurrent()
        assertTrue(ui.views.last().devices.isEmpty())
        assertTrue(it.phone.memory.saved().farewells.isEmpty() && it.phone.changes().isEmpty())
        assertEquals(1, it.phone.signKeys.count)
        assertEquals(GroupResult.DONE, ui.replaceKey())
        assertEquals(GroupResult.FAILED, ui.forget(station))

        // As the question says: if it is there after all, it keeps its plan.
        it.connect()
        assertEquals(1, it.station.state.alarms.size)
        assertEquals(2, it.station.epoch)
    }

    @Test
    fun `a station that the disk does not forget stays in the list`() = onPair {
        it.startWithAlarm()
        it.disconnect()
        val station = it.station.state.self.value
        val ui = it.managing(it.phone)
        assertEquals(GroupResult.DONE, ui.remove(station))
        it.phone.diskFull = true
        assertEquals(GroupResult.FAILED, ui.forget(station))
        runCurrent()
        assertEquals(listOf(station), ui.views.last().devices.map { device -> device.deviceId })

        it.phone.diskFull = false
        it.connect()
        assertTrue(it.station.isAlone(), "the farewell was not lost")
    }

    @Test
    fun `the key is replaced and a station forgotten only after a fresh managing confirmation on the phone`() = onPair {
        it.startWithAlarm()
        it.disconnect()
        val station = it.station.state.self.value
        val ui = it.managing(it.phone)
        assertEquals(GroupResult.DONE, ui.remove(station))
        val viewer = PrivateUi(it.phone)
        assertEquals(listOf(GroupResult.REFUSED, GroupResult.REFUSED), listOf(viewer.replaceKey(), viewer.forget(station)))
        assertEquals(GroupResult.FAILED, it.managing(it.station).replaceKey())

        val fresh = it.managing(it.phone)
        assertThrows<ForeignCallerException> { fresh.client.replaceKey(OWN_UID + 1, fresh.sessionId) }
        assertThrows<ForeignCallerException> { fresh.client.forgetDevice(OWN_UID + 1, fresh.sessionId, station) }
        assertEquals(GroupResult.REFUSED, fresh.client.replaceKey(OWN_UID, "another session"))
        assertEquals(GroupResult.REFUSED, fresh.client.forgetDevice(OWN_UID, "another session", station))
        repeat(20) { _ ->
            advanceTimeBy(SessionManager.FRESH_AUTH_MS / 20)
            fresh.client.touch(OWN_UID, fresh.sessionId)
        }
        assertTrue(fresh.ended.isEmpty())
        assertEquals(listOf(GroupResult.REFUSED, GroupResult.REFUSED), listOf(fresh.replaceKey(), fresh.forget(station)))
        assertEquals(3, it.phone.epoch)
        assertEquals(1, it.phone.memory.saved().farewells.size)
    }
}
