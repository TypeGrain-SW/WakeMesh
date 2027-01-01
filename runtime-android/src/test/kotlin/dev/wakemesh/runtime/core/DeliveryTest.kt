package dev.wakemesh.runtime.core

import dev.wakemesh.channel.FrameOpener
import dev.wakemesh.channel.FrameSealer
import dev.wakemesh.channel.OpenResult
import dev.wakemesh.channel.SealResult
import dev.wakemesh.channel.identity
import dev.wakemesh.channel.newKeyStore
import dev.wakemesh.channel.pairing.GroupOwner
import dev.wakemesh.channel.pairing.NodeIdentity
import dev.wakemesh.delivery.DeliveryPolicy
import dev.wakemesh.domain.model.ArmState
import dev.wakemesh.domain.model.DeviceId
import dev.wakemesh.domain.model.Input
import dev.wakemesh.domain.model.OccurrenceId
import dev.wakemesh.domain.model.Phase
import dev.wakemesh.domain.model.ReconcileReason
import dev.wakemesh.domain.publicapi.PublicAction
import dev.wakemesh.domain.publicapi.PublicActionResult
import dev.wakemesh.protocol.DeviceRole
import dev.wakemesh.protocol.EnvelopeHeader
import dev.wakemesh.protocol.Kind
import dev.wakemesh.protocol.Payload
import dev.wakemesh.protocol.VerifiedMembership
import dev.wakemesh.protocol.WireCodec
import dev.wakemesh.runtime.pairing.testKeys
import dev.wakemesh.runtime.receiver.WakeSource
import dev.wakemesh.runtime.security.OWN_UID
import dev.wakemesh.runtime.security.SessionManager
import dev.wakemesh.runtime.storage.StorageException
import dev.wakemesh.runtime.storage.at
import java.io.File
import java.time.LocalTime
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir

@OptIn(ExperimentalCoroutinesApi::class)
class DeliveryTest {
    @TempDir
    lateinit var directory: File

    private fun onPair(block: suspend TestScope.(DevicePair) -> Unit) = runTest { block(DevicePair(this, directory)) }

    private suspend fun CoreDevice.press(action: PublicAction): PublicActionResult =
        hub.openPublic(OWN_UID) {}.act(OWN_UID, checkNotNull(public.station.ringing).token, action)

    @Test
    fun `an alarm of the phone rings on the station, and a Stop on one silences the other`() = onPair {
        it.start()
        it.connect()
        it.saveForBoth()
        assertEquals(LocalTime.of(7, 0), it.station.onlyAlarm().spec?.localTime)
        assertNotNull(it.station.nextTimer)

        it.advanceBothTo("2027-01-04T07:00")
        assertEquals(Phase.RINGING, it.phone.phase(it.ring()))
        assertEquals(Phase.RINGING, it.station.phase(it.ring()))
        it.station.press(PublicAction.STOP)
        runCurrent()

        assertTrue(it.phone.playing.isEmpty() && it.station.playing.isEmpty())
        assertEquals(Phase.DISMISSED, it.phone.phase(it.ring()))
        assertFalse(it.station.public.otherStationMayRing)
        assertTrue(it.station.outbox.rows.isEmpty() && it.phone.outbox.rows.isEmpty())
    }

    @Test
    fun `a Stop without a connection waits on the disk and arrives after a restart`() = onPair {
        it.start()
        it.connect()
        it.saveForBoth()
        it.disconnect()
        it.advanceBothTo("2027-01-04T07:00")
        assertEquals(PublicActionResult.APPLIED_PARTIAL_DELIVERY, it.phone.press(PublicAction.STOP))
        assertEquals(setOf(it.ring()), it.station.playing)
        assertEquals(1, it.phone.outbox.rows.size)

        it.phone.restartProcess()
        it.phone.core.refresh()
        it.connect()

        assertTrue(it.station.playing.isEmpty())
        assertFalse(it.phone.public.otherStationMayRing)
        assertTrue(it.phone.outbox.rows.isEmpty())
    }

    @Test
    fun `a lost frame is sent again`() = onPair {
        it.start()
        it.connect()
        it.onWay = { null }
        it.saveForBoth()
        assertTrue(it.station.state.alarms.isEmpty())

        it.onWay = { frame -> frame }
        advanceTimeBy(3_000)
        runCurrent()
        assertEquals(1, it.station.state.alarms.size)
        assertTrue(it.phone.outbox.rows.isEmpty())
    }

    @Test
    fun `a changed frame is refused and changes nothing`() = onPair {
        it.start()
        it.connect()
        it.onWay = { frame -> frame.copyOf().also { bytes -> bytes[bytes.size - 1] = (bytes.last() + 1).toByte() } }
        it.saveForBoth()

        assertTrue(it.station.state.alarms.isEmpty())
        assertTrue(it.station.logs.any { line -> "SIGNATURE" in line })
    }

    @Test
    fun `a frame that arrives over the connection of another device is refused`() = onPair {
        it.start()
        it.connect()
        val caught = mutableListOf<ByteArray>()
        it.onWay = { frame -> caught += frame; null }
        it.saveForBoth()
        val frames = caught.toList()

        frames.forEach { frame -> it.station.core.onFrame(DeviceId("c0000000-0000-4000-8000-000000000001"), frame) }
        assertTrue(frames.isNotEmpty() && it.station.state.alarms.isEmpty())
        frames.forEach { frame -> it.station.core.onFrame(it.phone.state.self, frame) }
        assertEquals(1, it.station.state.alarms.size)
    }

    @Test
    fun `a Stop that the disk refuses still silences the station but is not confirmed`() = onPair {
        it.start()
        it.connect()
        it.saveForBoth()
        it.advanceBothTo("2027-01-04T07:00")
        it.station.diskFull = true
        it.phone.press(PublicAction.STOP)
        runCurrent()
        assertTrue(it.station.playing.isEmpty())
        assertTrue(it.phone.public.otherStationMayRing, "the station may ring again after a restart")

        it.station.diskFull = false
        advanceTimeBy(5_000)
        runCurrent()
        assertFalse(it.phone.public.otherStationMayRing)
        assertEquals(Phase.DISMISSED, it.station.memory.saved().state.occurrences.getValue(it.ring()).phase)
    }

    @Test
    fun `a Stop on a device with a full disk still reaches the other one`() = onPair {
        it.start()
        it.connect()
        it.saveForBoth()
        it.advanceBothTo("2027-01-04T07:00")
        it.phone.diskFull = true
        it.phone.outbox.isBroken = true
        it.phone.press(PublicAction.STOP)
        runCurrent()

        assertTrue(it.phone.playing.isEmpty() && it.station.playing.isEmpty())
        assertFalse(it.phone.public.otherStationMayRing)
    }

    @Test
    fun `a station does not promise to ring for a plan that it did not save`() = onPair {
        it.start()
        it.connect()
        it.station.memory.failWrites = true
        it.saveForBoth()
        fun armState() = it.phone.state.occurrences.getValue(it.ring()).targets.getValue(it.station.state.self).armState
        assertNotEquals(ArmState.ARMED, armState())
        assertTrue(it.station.memory.saved().state.alarms.isEmpty())

        it.station.memory.failWrites = false
        advanceTimeBy(20_000)
        runCurrent()
        assertEquals(ArmState.ARMED, armState())
        assertEquals(1, it.station.memory.saved().state.alarms.size)
    }

    @Test
    fun `a snapshot does not confirm a Stop that the station did not save`() = onPair {
        it.start()
        it.connect()
        it.saveForBoth()
        it.advanceBothTo("2027-01-04T07:00")
        it.station.diskFull = true
        it.phone.press(PublicAction.STOP)
        runCurrent()
        it.disconnect()
        it.connect()
        assertTrue(it.phone.public.otherStationMayRing)

        it.station.diskFull = false
        advanceTimeBy(20_000)
        runCurrent()
        assertFalse(it.phone.public.otherStationMayRing)
        assertEquals(Phase.DISMISSED, it.station.memory.saved().state.occurrences.getValue(it.ring()).phase)
    }

    @Test
    fun `nothing waits for a removed member, and its Stop changes nothing any more`() = onPair {
        it.start()
        it.connect()
        it.saveForBoth()
        it.disconnect()
        it.saveForBoth("08:00")
        assertEquals(1, it.phone.outbox.rows.size)
        it.advanceBothTo("2027-01-04T07:00")
        it.station.press(PublicAction.STOP)

        val other = testKeys(newKeyStore().identity)
        val replacement = NodeIdentity("c0000000-0000-4000-8000-000000000001", other.tlsPublicKey, other.signKey, other.hpke.publicKey)
        val next = it.owner().found(PAIR_GROUP, 3, replacement.asMember(DeviceRole.BEDROOM))
        it.phone.core.changeGroup(next, next.nextTrust)
        assertTrue(it.phone.outbox.rows.isEmpty())
        it.connect()
        assertEquals(1, it.phone.playing.size)
        assertTrue(it.phone.logs.any { line -> "Frame refused" in line })
    }

    @Test
    fun `expired messages leave the disk without a connection`() = onPair {
        it.start()
        it.saveForBoth()
        assertEquals(1, it.phone.outbox.rows.size)

        it.phone.clock.advanceTo(it.phone.clock.utcMs + 25 * 3_600_000L)
        it.phone.core.submit(Input.Reconcile(ReconcileReason.PERIODIC), WakeSource.SYSTEM)
        assertTrue(it.phone.outbox.rows.isEmpty())
    }

    @Test
    fun `the process is kept alive only while there are peers, and never before the sound`() = onPair {
        it.phone.core.refresh()
        assertEquals(setOf(false to false), it.phone.kept.toSet())
        it.start()
        assertTrue(it.phone.kept.last().first)

        it.saveForBoth()
        it.phone.kept.clear()
        it.phone.advanceTo("2027-01-04T07:00")
        assertEquals(true to true, it.phone.kept.first())
        it.phone.kept.clear()
        it.phone.core.refresh()
        assertEquals(listOf(true to true), it.phone.kept)
    }

    @Test
    fun `the locked storage leaves the process as it is, a damaged one lets it go`() = onPair {
        it.start()
        it.phone.kept.clear()
        it.phone.boot()
        it.phone.core.refresh()
        assertTrue(it.phone.kept.isEmpty())

        it.phone.store.unreadable = true
        it.phone.boot(isUnlocked = true)
        assertEquals(setOf(false), it.phone.kept.map { (hasPeers, _) -> hasPeers }.toSet())
    }

    @Test
    fun `an unreadable queue does not cost the alarm`() = onPair {
        it.start()
        it.saveForBoth()
        it.phone.outbox.isBroken = true
        it.phone.restartProcess()
        it.phone.core.refresh()
        it.phone.advanceTo("2027-01-04T07:00")
        assertEquals(setOf(it.ring()), it.phone.playing)
    }

    /** A frame of the phone in the epoch that the station knows. */
    private suspend fun DevicePair.sendToStation(document: VerifiedMembership) {
        val header = EnvelopeHeader(
            PAIR_GROUP, phone.state.self.value, station.state.self.value, "d0000000-0000-4000-8000-000000000001",
            composition.document.epoch, phone.clock.utcMs, phone.clock.utcMs + 60_000,
        )
        val sealer = FrameSealer(phone.state.self.value, phone.keys.signer, WireCodec())
        val sealed = sealer.seal(header, Payload.Membership(document.message), composition) as SealResult.Sealed
        station.core.onFrame(phone.state.self, sealed.frame)
    }

    private val CoreDevice.epoch get() = state.household.membershipEpoch

    private fun DevicePair.withThird(epoch: Long = 3): VerifiedMembership {
        val third = strangerKeys().identityOf(THIRD).asMember(DeviceRole.OFFICE)
        return (composition.document.epoch until epoch).fold(composition) { last, _ -> owner().add(last, third, mayReplace = true) }
    }

    @Test
    fun `a connected station learns the new composition at once`() = onPair {
        it.start()
        it.connect()
        it.phone.core.changeGroup(it.withThird(), it.composition.nextTrust)
        runCurrent()

        assertEquals(3, it.station.epoch)
        assertTrue(DeviceId(THIRD) in it.station.state.household.members)
        assertEquals(3, it.station.memory.saved().state.household.membershipEpoch)
        it.saveForBoth()
        assertEquals(1, it.station.state.alarms.size)
    }

    @Test
    fun `a Stop from a station with an old composition is not lost`() = onPair {
        it.start()
        it.connect()
        it.saveForBoth()
        it.disconnect()
        it.phone.core.changeGroup(it.withThird(), it.composition.nextTrust)
        it.advanceBothTo("2027-01-04T07:00")
        it.station.press(PublicAction.STOP)
        assertEquals(setOf(it.ring()), it.phone.playing)
        // The station speaks first, so its Stop meets another epoch.
        it.connect(stationFirst = true)
        advanceTimeBy(2_000)
        runCurrent()

        assertEquals(3, it.station.epoch)
        assertTrue(it.phone.playing.isEmpty())
        assertFalse(it.station.public.otherStationMayRing)
        assertTrue(it.station.outbox.rows.isEmpty())
    }

    @Test
    fun `the node with the older composition gets the newer one when only it speaks`() = onPair {
        it.start()
        it.phone.core.changeGroup(it.withThird(), it.composition.nextTrust)
        it.connect(phoneSpeaks = false)
        assertEquals(3, it.station.epoch)
    }

    @Test
    fun `an older, a foreign and a composition with other keys of this node change nothing`() = onPair {
        it.start()
        it.connect()
        val before = it.station.state.household
        val own = it.phone.identityOf()
        val stranger = strangerKeys()
        val station = it.station.identityOf()

        // Signed with a key that is not the key of the owner, although the document says so.
        val forged = GroupOwner(own.copy(signKey = stranger.signKey), stranger.signer)
        it.sendToStation(forged.found(PAIR_GROUP, 9, station.asMember(DeviceRole.BEDROOM)))
        it.sendToStation(it.owner().found(PAIR_GROUP, 1, station.asMember(DeviceRole.BEDROOM)))
        it.sendToStation(it.owner().found(PAIR_GROUP, 2, station.asMember(DeviceRole.OFFICE)))
        it.sendToStation(forged.found(PAIR_GROUP, 9, strangerKeys().identityOf(THIRD).asMember(DeviceRole.OFFICE)))
        // The place of this station belongs to another device.
        it.sendToStation(it.owner().found(PAIR_GROUP, 9, station.copy(hpkeKey = stranger.hpke.publicKey).asMember(DeviceRole.BEDROOM)))
        runCurrent()
        assertEquals(before, it.station.state.household)

        it.sendToStation(it.owner().found(PAIR_GROUP, 9, station.asMember(DeviceRole.BEDROOM)))
        assertEquals(9, it.station.epoch)
    }

    @Test
    fun `a connected station that is removed falls silent at once, and the phone rings on`() = onPair {
        it.startWithAlarm()
        it.advanceBothTo("2027-01-04T07:00")
        assertEquals(setOf(it.ring()), it.station.playing)
        it.removeStation()

        assertTrue(it.station.playing.isEmpty() && it.station.state.alarms.isEmpty() && it.station.isAlone())
        assertEquals(null, it.station.nextTimer)
        assertEquals(setOf(it.ring()), it.phone.playing)
        assertEquals(setOf(it.phone.state.self), it.phone.state.household.members)
        assertTrue(it.phone.memory.saved().farewells.isEmpty(), "the station has confirmed")
    }

    @Test
    fun `a station that was away learns the removal at its next connection, also after a restart of the phone`() = onPair {
        it.startWithAlarm()
        it.disconnect()
        it.removeStation()
        assertEquals(setOf(it.station.state.self.value), it.phone.memory.saved().farewells.keys)
        assertEquals(1, it.station.state.alarms.size)

        it.phone.restartProcess()
        it.phone.core.refresh()
        it.connect(stationFirst = true)
        assertTrue(it.station.isAlone() && it.station.state.alarms.isEmpty())
        assertTrue(it.phone.memory.saved().farewells.isEmpty())
    }

    @Test
    fun `a removal without a confirmation is not forgotten`() = onPair {
        it.startWithAlarm()
        it.onWay = { null }
        it.removeStation()
        assertEquals(1, it.phone.memory.saved().farewells.size)

        // The hourly check says it again over the same connection.
        it.onWay = { frame -> frame }
        it.phone.core.submit(Input.Reconcile(ReconcileReason.PERIODIC), WakeSource.SYSTEM)
        runCurrent()
        assertTrue(it.station.isAlone())
        assertTrue(it.phone.memory.saved().farewells.isEmpty())
    }

    @Test
    fun `a station with a slow clock confirms the removal too`() = onPair {
        it.startWithAlarm()
        it.phone.clock.advanceTo(it.phone.clock.utcMs + 60 * 60_000L)
        it.removeStation()
        assertTrue(it.station.isAlone())
        assertTrue(it.phone.memory.saved().farewells.isEmpty())
    }

    @Test
    fun `a late answer to a plan does not confirm the removal`() = onPair {
        it.start()
        it.connect()
        val late = mutableListOf<ByteArray>()
        it.onWay = { frame -> late += frame; frame }
        it.saveForBoth()
        it.disconnect()
        it.removeStation()
        late.forEach { frame -> it.phone.core.onFrame(it.station.state.self, frame) }
        assertEquals(1, it.phone.memory.saved().farewells.size)
        assertEquals(1, it.station.state.alarms.size)
    }

    @Test
    fun `a removal that the station could not save is not confirmed`() = onPair {
        it.startWithAlarm()
        it.station.diskFull = true
        it.removeStation()
        assertEquals(1, it.phone.memory.saved().farewells.size)
        assertEquals(1, it.station.state.alarms.size)

        it.station.diskFull = false
        it.disconnect()
        it.connect()
        assertTrue(it.station.isAlone())
        assertTrue(it.phone.memory.saved().farewells.isEmpty())
    }

    @Test
    fun `a removed station tells that until the person has seen it`() = onPair {
        it.startWithAlarm()
        suspend fun isTold() = PrivateUi(it.station).run {
            runCurrent()
            views.last().wasRemoved
        }
        assertFalse(isTold())
        it.removeStation()
        assertFalse(PrivateUi(it.phone).run { runCurrent(); views.last().wasRemoved })
        it.station.restartProcess()
        it.station.core.refresh()
        assertTrue(isTold())

        val ui = PrivateUi(it.station)
        assertEquals(EditResult.SESSION_ENDED, ui.client.dismissRemoval(OWN_UID, "another session"))
        it.station.diskFull = true
        assertEquals(EditResult.FAILED, ui.client.dismissRemoval(OWN_UID, ui.sessionId))
        it.station.diskFull = false
        assertTrue(isTold())
        val again = PrivateUi(it.station)
        assertEquals(EditResult.SAVED, again.client.dismissRemoval(OWN_UID, again.sessionId))
        assertFalse(isTold())
        it.station.restartProcess()
        it.station.core.refresh()
        assertFalse(isTold())
    }

    @Test
    fun `a removed station that is paired again no longer tells that`() = onPair {
        it.startWithAlarm()
        it.removeStation()
        assertTrue(it.station.memory.saved().wasRemoved)

        val alone = checkNotNull(it.phone.memory.saved().group?.verified())
        val again = it.owner().add(alone, it.station.identityOf().asMember(DeviceRole.BEDROOM), mayReplace = false)
        it.phone.core.changeGroup(again, alone.nextTrust)
        it.station.core.changeGroup(again, alone.nextTrust)
        assertFalse(it.station.memory.saved().wasRemoved)
    }

    @Test
    fun `a removal that the phone could not save has not happened`() = onPair {
        it.startWithAlarm()
        it.phone.diskFull = true
        assertThrows<StorageException> { it.phone.core.removeMember(it.station.state.self.value) }
        runCurrent()
        assertEquals(2, it.phone.state.household.members.size)
        assertEquals(1, it.station.state.alarms.size)
        assertFalse(it.station.isAlone())
    }

    @Test
    fun `a removed station cannot stop the phone before it has learned the removal`() = onPair {
        it.startWithAlarm()
        it.disconnect()
        it.removeStation()
        it.advanceBothTo("2027-01-04T07:00")
        it.station.press(PublicAction.STOP)
        it.connect(stationFirst = true)
        assertEquals(setOf(it.ring()), it.phone.playing)
        assertTrue(it.phone.logs.any { line -> "removed device" in line })
        assertTrue(it.station.outbox.rows.isEmpty())
    }

    @Test
    fun `a station that is paired again gets the alarms, and an old farewell cannot remove it`() = onPair {
        it.startWithAlarm()
        it.disconnect()
        it.removeStation()
        val farewells = mutableListOf<ByteArray>()
        it.onWay = { frame -> farewells += frame; null }
        it.connect(phoneSpeaks = true)
        it.disconnect()
        it.onWay = { frame -> frame }

        val alone = checkNotNull(it.phone.memory.saved().group?.verified())
        val again = it.owner().add(alone, it.station.identityOf().asMember(DeviceRole.BEDROOM), mayReplace = false)
        it.phone.core.changeGroup(again, alone.nextTrust)
        it.station.core.changeGroup(again, alone.nextTrust)
        assertTrue(it.phone.memory.saved().farewells.isEmpty())
        it.connect()
        assertTrue(farewells.isNotEmpty())
        farewells.forEach { frame -> it.station.core.onFrame(it.phone.state.self, frame) }
        runCurrent()

        assertEquals(4, it.station.epoch)
        it.saveForBoth("08:00")
        // The first alarm has moved to the phone, and the station has learned that too.
        val times = it.station.state.alarms.values.filter { record -> record.spec?.target(it.station.state.self) != null }
        assertEquals(listOf(LocalTime.of(8, 0)), times.map { record -> record.spec?.localTime })
    }

    @Test
    fun `two compositions with one epoch are shown until the station is removed and paired again`() = onPair {
        it.start()
        it.connect()
        assertEquals(listOf(false, false), conflicts(it))

        it.disconnect()
        val known = checkNotNull(it.phone.memory.saved().group?.verified())
        val station = it.station.identityOf()
        val epoch = known.document.epoch + 1
        it.phone.core.changeGroup(it.owner().found(PAIR_GROUP, epoch, station.asMember(DeviceRole.BEDROOM)), known.nextTrust)
        it.station.core.changeGroup(it.owner().found(PAIR_GROUP, epoch, station.asMember(DeviceRole.OFFICE)), known.nextTrust)
        it.connect()
        assertEquals(listOf(true, true), conflicts(it))

        it.removeStation()
        assertTrue(it.station.isAlone())
        val alone = checkNotNull(it.phone.memory.saved().group?.verified())
        val again = it.owner().add(alone, station.asMember(DeviceRole.BEDROOM), mayReplace = false)
        it.phone.core.changeGroup(again, alone.nextTrust)
        it.station.core.changeGroup(again, alone.nextTrust)
        it.disconnect()
        it.connect()
        assertEquals(listOf(false, false), conflicts(it))
    }

    private suspend fun TestScope.conflicts(pair: DevicePair) = listOf(pair.phone, pair.station).map { device ->
        PrivateUi(device).run {
            runCurrent()
            views.last().devices.any { it.contact?.hasOtherGroup == true }
        }
    }

    @Test
    fun `a newer composition here ends the warning at once, also without a connection`() = onPair {
        it.start()
        it.connect()
        it.disconnect()
        val known = checkNotNull(it.phone.memory.saved().group?.verified())
        val station = it.station.identityOf()
        val epoch = known.document.epoch + 1
        it.phone.core.changeGroup(it.owner().found(PAIR_GROUP, epoch, station.asMember(DeviceRole.BEDROOM)), known.nextTrust)
        it.station.core.changeGroup(it.owner().found(PAIR_GROUP, epoch, station.asMember(DeviceRole.OFFICE)), known.nextTrust)
        it.connect()
        it.disconnect()
        val ui = PrivateUi(it.phone)
        runCurrent()
        fun isShown() = ui.views.last().devices.any { device -> device.contact?.hasOtherGroup == true }
        assertTrue(isShown())
        it.phone.core.changeGroup(it.owner().found(PAIR_GROUP, epoch + 1, station.asMember(DeviceRole.BEDROOM)), known.nextTrust)
        runCurrent()
        assertFalse(isShown())
    }

    @Test
    fun `both sides learn a difference that only one of them has received`() = onPair {
        it.start()
        it.connect()
        val known = checkNotNull(it.phone.memory.saved().group?.verified())
        val station = it.station.identityOf()
        val epoch = known.document.epoch + 1
        // The phone cannot save what the station passes on.
        it.phone.diskFull = true
        it.station.core.changeGroup(it.owner().found(PAIR_GROUP, epoch, station.asMember(DeviceRole.OFFICE)), known.nextTrust)
        runCurrent()
        it.phone.diskFull = false
        it.phone.core.changeGroup(it.owner().found(PAIR_GROUP, epoch, station.asMember(DeviceRole.BEDROOM)), known.nextTrust)
        runCurrent()
        assertEquals(listOf(true, true), conflicts(it))
    }

    @Test
    fun `the same composition from the other device ends the warning`() = onPair {
        it.start()
        it.connect()
        val epoch = checkNotNull(it.phone.memory.saved().group?.verified()).document.epoch
        it.sendToStation(it.owner().found(PAIR_GROUP, epoch, it.station.identityOf().asMember(DeviceRole.OFFICE)))
        runCurrent()
        assertEquals(listOf(false, true), conflicts(it))
        it.disconnect()
        it.connect()
        assertEquals(listOf(false, false), conflicts(it))
    }

    @Test
    fun `only the owner removes, and only a station of its group`() = onPair {
        it.start()
        assertThrows<IllegalArgumentException> { it.station.core.removeMember(it.phone.state.self.value) }
        assertThrows<IllegalArgumentException> { it.phone.core.removeMember(it.phone.state.self.value) }
        assertThrows<IllegalArgumentException> { it.phone.core.removeMember(THIRD) }
        assertEquals(2, it.phone.epoch)
    }

    private suspend fun DevicePair.managing(device: CoreDevice) = PrivateUi(device, manages = true).also { test.runCurrent() }

    @Test
    fun `the phone lists its stations and shows a removed one until it confirms`() = onPair {
        it.phone.core.refresh()
        assertTrue(it.managing(it.phone).views.last().devices.isEmpty())
        it.startWithAlarm()
        it.loseLink()
        val (phone, station) = it.phone.state.self.value to it.station.state.self.value
        val ui = it.managing(it.phone)
        val contact = PeerContact(isConnected = false, it.phone.clock.utcMs, PlanDelivery.CONFIRMED)
        assertEquals(
            listOf(
                DeviceView(phone, "PHONE", isSelf = true, isOwner = true, canControlRing = false, isLeaving = false, contact = null, address = null),
                DeviceView(station, "BEDROOM", isSelf = false, isOwner = false, canControlRing = true, isLeaving = false, contact, address = null),
            ),
            ui.views.last().devices,
        )
        assertEquals(listOf(phone to false, station to true), it.managing(it.station).views.last().devices.map { device -> device.deviceId to device.isSelf })

        assertEquals(GroupResult.DONE, ui.remove(station))
        runCurrent()
        assertEquals(listOf(station to true), ui.views.last().devices.map { device -> device.deviceId to device.isLeaving })

        it.connect()
        assertTrue(ui.views.last().devices.isEmpty())
        assertTrue(it.managing(it.station).views.last().devices.isEmpty())
    }

    private fun PrivateUi.station() = views.last().devices.single { !it.isSelf }

    private fun PrivateUi.onStation() = views.last().alarms.single().targets.single { it.deviceId == station().deviceId }

    @Test
    fun `an alarm is confirmed on the station only by its receipt for the current plan`() = onPair {
        it.start()
        it.connect()
        it.saveForBoth()
        val ui = it.managing(it.phone)
        val (phone, station) = it.phone.state.self.value to it.station.state.self.value
        assertEquals(TargetView(station, ArmedStatus.ARMED, AlarmRisk.NONE), ui.onStation())
        assertEquals(PlanDelivery.CONFIRMED, ui.station().contact?.plans)
        assertEquals(true, ui.station().contact?.isConnected)

        // Without a connection the receipt stays true, but nothing newer is known.
        it.loseLink()
        assertEquals(TargetView(station, ArmedStatus.ARMED, AlarmRisk.UNKNOWN), ui.onStation())
        assertEquals(false, ui.station().contact?.isConnected)

        val alarm = ui.views.last().alarms.single()
        val later = daily(it.phone, "08:00", alarm.spec.alarmId.value, alarm.revision).copy(offsetsSec = mapOf(phone to 0, station to 0))
        assertEquals(EditResult.SAVED, ui.edit(later))
        assertEquals(TargetView(station, ArmedStatus.UNKNOWN, AlarmRisk.MAY_NOT_RING), ui.onStation())
        assertEquals(PlanDelivery.WAITING, ui.station().contact?.plans)

        it.connect()
        assertEquals(TargetView(station, ArmedStatus.ARMED, AlarmRisk.NONE), ui.onStation())
        assertEquals(PlanDelivery.CONFIRMED, ui.station().contact?.plans)
    }

    @Test
    fun `a station that can no longer ring takes back its receipt until it can again`() = onPair {
        it.start()
        it.connect()
        it.saveForBoth()
        val ui = it.managing(it.phone)
        val station = it.station.state.self.value
        val (ready, lost) = TargetView(station, ArmedStatus.ARMED, AlarmRisk.NONE) to TargetView(station, ArmedStatus.UNKNOWN, AlarmRisk.MAY_NOT_RING)
        assertEquals(ready, ui.onStation())

        suspend fun afterFacts(facts: PlatformFacts): TargetView {
            it.station.facts = facts
            it.station.core.refreshIfOpen()
            runCurrent()
            return ui.onStation()
        }
        assertEquals(lost, afterFacts(PlatformFacts(audible = false)))
        assertEquals(ready, afterFacts(PlatformFacts()))
        assertEquals(lost, afterFacts(PlatformFacts(exactAlarms = false)))

        // It stays known without a connection, and the first status after a restart may have a smaller number.
        it.loseLink()
        assertEquals(lost, ui.onStation())
        it.station.restartProcess()
        it.station.facts = PlatformFacts()
        it.station.core.refresh()
        it.connect()
        assertEquals(ready, ui.onStation())
    }

    @Test
    fun `a restarted phone still knows that a station may not ring`() = onPair {
        it.start()
        it.connect()
        it.saveForBoth()
        val station = it.station.state.self.value
        val lost = TargetView(station, ArmedStatus.UNKNOWN, AlarmRisk.MAY_NOT_RING)
        it.station.facts = PlatformFacts(audible = false)
        it.station.core.refreshIfOpen()
        runCurrent()
        it.loseLink()
        it.phone.restartProcess()
        it.phone.core.refresh()
        val ui = it.managing(it.phone)
        assertEquals(lost, ui.onStation())

        it.station.facts = PlatformFacts()
        it.connect()
        assertEquals(TargetView(station, ArmedStatus.ARMED, AlarmRisk.NONE), ui.onStation())
        assertTrue(it.phone.notReady.rows.isEmpty())
        it.loseLink()
        it.phone.restartProcess()
        it.phone.core.refresh()
        assertEquals(TargetView(station, ArmedStatus.ARMED, AlarmRisk.UNKNOWN), it.managing(it.phone).onStation())
    }

    @Test
    fun `the periodic check repeats what the disk has refused about a station`() = onPair {
        it.start()
        it.connect()
        it.saveForBoth()
        // Right after a boot the check does less.
        it.advanceBothTo("2027-01-04T06:30")
        val station = it.station.state.self.value
        it.phone.notReady.isBroken = true
        it.station.facts = PlatformFacts(audible = false)
        it.station.core.refreshIfOpen()
        runCurrent()
        assertTrue(it.phone.notReady.rows.isEmpty())
        it.loseLink()

        it.phone.notReady.isBroken = false
        it.phone.core.reconcilePeriodically()
        assertEquals(setOf(station), it.phone.notReady.rows)

        // The rows are not read at the start but at the next check. PeerReadinessTest covers the time between them.
        it.phone.notReady.isBroken = true
        it.phone.restartProcess()
        it.phone.core.refresh()
        assertEquals(AlarmRisk.UNKNOWN, it.managing(it.phone).onStation().risk)
        it.phone.notReady.isBroken = false
        it.phone.core.reconcilePeriodically()
        assertEquals(AlarmRisk.MAY_NOT_RING, it.managing(it.phone).onStation().risk)
    }

    @Test
    fun `a status with a wrong time leaves the risk open and comes again when the clock is right`() = onPair {
        it.start()
        it.connect()
        it.saveForBoth()
        val ui = it.managing(it.phone)
        val station = it.station.state.self.value
        // The phone goes on by ten minutes and the station does not.
        it.phone.advanceTo("2027-01-04T06:10")
        it.station.facts = PlatformFacts(audible = false)
        it.station.core.refreshIfOpen()
        runCurrent()
        assertEquals(TargetView(station, ArmedStatus.ARMED, AlarmRisk.UNKNOWN), ui.onStation())
        // Two more refusals within the same pause.
        listOf(true, false).forEach { audible ->
            it.station.facts = PlatformFacts(audible = audible)
            it.station.core.refreshIfOpen()
            runCurrent()
        }

        var statuses = 0
        it.onWay = { frame -> frame.also { _ -> statuses++ } }
        advanceTimeBy(DeliveryPolicy.STATUS_TTL_MS + 1_000)
        runCurrent()
        // One status and its refusal: the repeats do not multiply.
        assertEquals(2, statuses)
        // The sessions of the screen end by themselves meanwhile.
        assertEquals(AlarmRisk.UNKNOWN, it.managing(it.phone).onStation().risk)

        it.station.advanceTo("2027-01-04T06:10")
        advanceTimeBy(DeliveryPolicy.STATUS_TTL_MS + 1_000)
        runCurrent()
        assertEquals(TargetView(station, ArmedStatus.UNKNOWN, AlarmRisk.MAY_NOT_RING), it.managing(it.phone).onStation())
    }

    @Test
    fun `a station whose timer the system refuses takes back its receipt`() = onPair {
        it.start()
        it.connect()
        it.saveForBoth()
        val ui = it.managing(it.phone)
        it.station.alarms.allowed = false
        it.station.alarms.timers.clear()
        it.station.restartProcess()
        it.station.core.refresh()
        it.connect()
        assertEquals(AlarmRisk.MAY_NOT_RING, ui.onStation().risk)

        it.station.alarms.allowed = true
        it.station.core.refresh()
        runCurrent()
        assertEquals(TargetView(it.station.state.self.value, ArmedStatus.ARMED, AlarmRisk.NONE), ui.onStation())
    }

    @Test
    fun `a lost status is sent again and only the last one counts`() = onPair {
        it.start()
        it.connect()
        it.saveForBoth()
        val ui = it.managing(it.phone)
        it.onWay = { null }
        listOf(false, true, false).forEach { audible ->
            it.station.facts = PlatformFacts(audible = audible)
            it.station.core.refresh()
            runCurrent()
        }
        assertEquals(AlarmRisk.NONE, ui.onStation().risk)

        it.onWay = { frame -> frame }
        advanceTimeBy(3_000)
        runCurrent()
        assertEquals(AlarmRisk.MAY_NOT_RING, ui.onStation().risk)
    }

    @Test
    fun `a station with a full disk is not reported as ready`() = onPair {
        it.start()
        it.connect()
        it.saveForBoth()
        val ui = it.managing(it.phone)
        it.station.diskFull = true
        it.station.core.submit(Input.Reconcile(ReconcileReason.PERIODIC), WakeSource.SYSTEM)
        runCurrent()
        val isOk = checkNotNull(it.station.core.view.value).storageOk
        assertFalse(isOk)
        assertEquals(AlarmRisk.MAY_NOT_RING, ui.onStation().risk)

        it.station.diskFull = false
        it.station.core.submit(Input.Reconcile(ReconcileReason.PERIODIC), WakeSource.SYSTEM)
        runCurrent()
        assertEquals(AlarmRisk.NONE, ui.onStation().risk)
    }

    @Test
    fun `a deleted alarm is reported as not confirmed until the station knows it`() = onPair {
        it.start()
        it.connect()
        it.saveForBoth()
        it.loseLink()
        val ui = it.managing(it.phone)
        val alarm = ui.views.last().alarms.single()
        assertEquals(EditResult.SAVED, ui.edit(AlarmEdit.Remove(alarm.spec.alarmId.value, alarm.revision)))
        assertTrue(ui.views.last().alarms.isEmpty())
        assertEquals(PlanDelivery.WAITING, ui.station().contact?.plans)

        // After a day the message is given up, but the station may still have the old plan.
        it.phone.clock.advanceTo(at("2027-01-05T06:30"))
        it.phone.core.submit(Input.Reconcile(ReconcileReason.PERIODIC), WakeSource.SYSTEM)
        assertTrue(it.phone.outbox.rows.isEmpty())
        val later = it.managing(it.phone)
        assertEquals(PlanDelivery.WAITING, later.station().contact?.plans)

        it.station.clock.advanceTo(it.phone.clock.utcMs)
        it.connect()
        assertEquals(PlanDelivery.CONFIRMED, later.station().contact?.plans)
        assertTrue(it.station.state.alarms.values.all { record -> record.deleted })
    }

    @Test
    fun `a skip that did not reach the station is reported until a late ring there`() = onPair {
        it.start()
        it.connect()
        val (phone, station) = it.phone.state.self.value to it.station.state.self.value
        val ui = it.managing(it.phone)
        assertEquals(EditResult.SAVED, ui.edit(daily(it.phone).copy(offsetsSec = mapOf(phone to 0, station to 1_800))))
        runCurrent()
        it.loseLink()
        val alarm = ui.views.last().alarms.single()
        assertEquals(EditResult.SAVED, ui.edit(AlarmEdit.Skip(alarm.spec.alarmId.value, checkNotNull(alarm.nextDate), skip = true)))

        it.phone.advanceTo("2027-01-04T07:05")
        it.phone.core.submit(Input.Reconcile(ReconcileReason.PERIODIC), WakeSource.SYSTEM)
        assertEquals(at("2027-01-04T07:30"), it.station.nextTimer)
        assertEquals(PlanDelivery.WAITING, it.managing(it.phone).station().contact?.plans)

        // The station learns the skip after the start of the date, so its late ring stays.
        it.station.clock.advanceTo(at("2027-01-04T07:10"))
        it.phone.clock.advanceTo(at("2027-01-04T07:10"))
        it.connect()
        val late = it.managing(it.phone)
        assertEquals(at("2027-01-04T07:30"), it.station.nextTimer)
        assertEquals(PlanDelivery.WAITING, late.station().contact?.plans)
        // Also for a phone that has forgotten what it lost.
        it.loseLink()
        it.phone.restartProcess()
        it.phone.core.refresh()
        it.connect()
        assertEquals(PlanDelivery.WAITING, it.managing(it.phone).station().contact?.plans)

        it.advanceBothTo("2027-01-04T07:30")
        it.station.press(PublicAction.STOP)
        advanceTimeBy(21 * 60_000L)
        runCurrent()
        assertEquals(PlanDelivery.CONFIRMED, it.managing(it.phone).station().contact?.plans)
    }

    @Test
    fun `a deletion that is late over a living connection leaves the warning until the old ring`() = onPair {
        it.start()
        it.connect()
        val (phone, station) = it.phone.state.self.value to it.station.state.self.value
        val ui = it.managing(it.phone)
        assertEquals(EditResult.SAVED, ui.edit(daily(it.phone).copy(offsetsSec = mapOf(phone to 0, station to 600))))
        runCurrent()
        assertEquals(PlanDelivery.CONFIRMED, ui.station().contact?.plans)

        listOf(it.phone, it.station).forEach { device -> device.clock.advanceTo(at("2027-01-04T06:59")) }
        it.onWay = { null }
        val alarm = ui.views.last().alarms.single()
        assertEquals(EditResult.SAVED, ui.edit(AlarmEdit.Remove(alarm.spec.alarmId.value, alarm.revision)))
        runCurrent()
        listOf(it.phone, it.station).forEach { device -> device.clock.advanceTo(at("2027-01-04T07:01")) }
        it.onWay = { frame -> frame }
        advanceTimeBy(5_000)
        runCurrent()
        assertTrue(it.station.onlyAlarm().deleted)
        assertEquals(at("2027-01-04T07:10"), it.station.nextTimer)
        assertEquals(PlanDelivery.WAITING, it.managing(it.phone).station().contact?.plans)
    }

    @Test
    fun `a change after the start is not confirmed by a copy that comes after a full disk`() = onPair {
        it.start()
        it.connect()
        val (phone, station) = it.phone.state.self.value to it.station.state.self.value
        val ui = it.managing(it.phone)
        val edit = daily(it.phone).copy(offsetsSec = mapOf(phone to 0, station to 1_800))
        assertEquals(EditResult.SAVED, ui.edit(edit))
        runCurrent()
        it.advanceBothTo("2027-01-04T07:10")
        it.station.diskFull = true
        val alarm = ui.views.last().alarms.single()
        val off = edit.copy(alarmId = alarm.spec.alarmId.value, baseRevision = alarm.revision, enabled = false)
        assertEquals(EditResult.SAVED, it.managing(it.phone).edit(off))
        runCurrent()
        assertEquals(PlanDelivery.WAITING, it.managing(it.phone).station().contact?.plans)

        it.station.diskFull = false
        advanceTimeBy(20_000)
        runCurrent()
        assertTrue(it.phone.outbox.rows.isEmpty())
        assertEquals(at("2027-01-04T07:30"), it.station.nextTimer)
        assertEquals(PlanDelivery.WAITING, it.managing(it.phone).station().contact?.plans)

        it.advanceBothTo("2027-01-04T07:30")
        it.station.press(PublicAction.STOP)
        advanceTimeBy(21 * 60_000L)
        runCurrent()
        assertEquals(PlanDelivery.CONFIRMED, it.managing(it.phone).station().contact?.plans)
    }

    @Test
    fun `a deleted alarm that is snoozed on the station is reported until its last ring`() = onPair {
        it.start()
        it.connect()
        val station = it.station.state.self.value
        assertEquals(EditResult.SAVED, it.managing(it.phone).edit(daily(it.phone).copy(offsetsSec = mapOf(station to 0))))
        runCurrent()
        it.loseLink()
        suspend fun plans(): PlanDelivery? {
            advanceTimeBy(21 * 60_000L)
            runCurrent()
            return it.managing(it.phone).station().contact?.plans
        }
        it.advanceBothTo("2027-01-04T07:00")
        it.station.press(PublicAction.SNOOZE)
        it.advanceBothTo("2027-01-04T07:02")
        val ui = it.managing(it.phone)
        val alarm = ui.views.last().alarms.single()
        assertEquals(EditResult.SAVED, ui.edit(AlarmEdit.Remove(alarm.spec.alarmId.value, alarm.revision)))
        it.connect()
        assertEquals(at("2027-01-04T07:10"), it.station.nextTimer)
        assertEquals(PlanDelivery.WAITING, plans())

        it.advanceBothTo("2027-01-04T07:10")
        assertEquals(PlanDelivery.WAITING, plans())
        it.station.press(PublicAction.SNOOZE)
        runCurrent()
        assertEquals(PlanDelivery.WAITING, plans())

        it.advanceBothTo("2027-01-04T07:20")
        it.station.press(PublicAction.STOP)
        assertEquals(PlanDelivery.CONFIRMED, plans())
    }

    @Test
    fun `a ring of the time before a move is reported until it is over`() = onPair {
        it.start()
        it.connect()
        val (phone, station) = it.phone.state.self.value to it.station.state.self.value
        val edit = daily(it.phone).copy(offsetsSec = mapOf(phone to 0, station to 1_800))
        assertEquals(EditResult.SAVED, it.managing(it.phone).edit(edit))
        runCurrent()
        suspend fun plans(): PlanDelivery? {
            advanceTimeBy(21 * 60_000L)
            runCurrent()
            return it.managing(it.phone).station().contact?.plans
        }
        it.advanceBothTo("2027-01-04T07:10")
        val ui = it.managing(it.phone)
        val alarm = ui.views.last().alarms.single()
        val moved = edit.copy(alarmId = alarm.spec.alarmId.value, baseRevision = alarm.revision, time = LocalTime.of(6, 0))
        assertEquals(EditResult.SAVED, ui.edit(moved))
        assertEquals(PlanDelivery.WAITING, plans())
        it.advanceBothTo("2027-01-04T07:30")
        assertEquals(PlanDelivery.WAITING, plans())
        it.station.press(PublicAction.SNOOZE)
        assertEquals(PlanDelivery.WAITING, plans())
        // The button on the station promises ten minutes, whatever delay the station has.
        assertEquals(at("2027-01-04T07:40"), it.station.nextTimer)
        it.advanceBothTo("2027-01-04T07:40")
        it.station.press(PublicAction.STOP)
        assertEquals(PlanDelivery.CONFIRMED, plans())
    }

    @Test
    fun `a ring whose timer is late is reported like one that is ahead`() = onPair {
        it.start()
        it.connect()
        val station = it.station.state.self.value
        val ui = it.managing(it.phone)
        assertEquals(EditResult.SAVED, ui.edit(daily(it.phone).copy(offsetsSec = mapOf(station to 0))))
        runCurrent()
        // The time has come, but the system has not delivered the timer yet.
        listOf(it.phone, it.station).forEach { device -> device.clock.advanceTo(at("2027-01-04T07:00") + 1_000) }
        val alarm = ui.views.last().alarms.single()
        assertEquals(EditResult.SAVED, ui.edit(AlarmEdit.Remove(alarm.spec.alarmId.value, alarm.revision)))
        runCurrent()
        assertTrue(it.station.playing.isEmpty())
        assertEquals(PlanDelivery.WAITING, it.managing(it.phone).station().contact?.plans)

        it.advanceBothTo("2027-01-04T07:01")
        it.station.press(PublicAction.STOP)
        advanceTimeBy(21 * 60_000L)
        runCurrent()
        assertEquals(PlanDelivery.CONFIRMED, it.managing(it.phone).station().contact?.plans)
    }

    @Test
    fun `a snoozed alarm that is still planned does not look like an old plan`() = onPair {
        it.start()
        it.connect()
        it.saveForBoth()
        it.advanceBothTo("2027-01-04T07:00")
        it.station.press(PublicAction.SNOOZE)
        runCurrent()
        it.loseLink()
        it.connect()
        assertEquals(PlanDelivery.CONFIRMED, it.managing(it.phone).station().contact?.plans)
    }

    @Test
    fun `a station that is taken out after the start shows the alarm until its last ring`() = onPair {
        it.start()
        it.connect()
        val (phone, station) = it.phone.state.self.value to it.station.state.self.value
        val ui = it.managing(it.phone)
        assertEquals(EditResult.SAVED, ui.edit(daily(it.phone).copy(offsetsSec = mapOf(phone to 0, station to 1_800))))
        runCurrent()
        it.advanceBothTo("2027-01-04T07:10")
        val alarm = it.managing(it.phone).views.last().alarms.single()
        assertEquals(EditResult.SAVED, it.managing(it.phone).edit(daily(it.phone, "07:00", alarm.spec.alarmId.value, alarm.revision)))
        runCurrent()
        assertEquals(at("2027-01-04T07:30"), it.managing(it.station).views.last().alarms.single().nextUtcMs)

        it.advanceBothTo("2027-01-04T07:30")
        it.station.press(PublicAction.STOP)
        runCurrent()
        assertTrue(it.managing(it.station).views.last().alarms.isEmpty())
    }

    @Test
    fun `a snapshot of several pages is confirmed only when the station has saved all of it`() = onPair {
        it.start()
        // More alarms than one page has records.
        repeat(70) { _ -> it.saveForBoth() }
        // Their own messages expire, so only the snapshot can confirm them.
        listOf(it.phone, it.station).forEach { device -> device.clock.advanceTo(at("2027-01-05T06:30")) }
        it.phone.core.submit(Input.Reconcile(ReconcileReason.PERIODIC), WakeSource.SYSTEM)
        assertTrue(it.phone.outbox.rows.isEmpty())
        it.station.diskFull = true
        it.connect()
        advanceTimeBy(5_000)
        runCurrent()
        assertNotEquals(PlanDelivery.CONFIRMED, it.managing(it.phone).station().contact?.plans)

        // The process forgets the pages that it has received.
        it.station.restartProcess()
        it.station.core.refresh()
        advanceTimeBy(5_000)
        runCurrent()
        assertNotEquals(PlanDelivery.CONFIRMED, it.managing(it.phone).station().contact?.plans)

        it.station.diskFull = false
        advanceTimeBy(120_000)
        runCurrent()
        assertEquals(PlanDelivery.CONFIRMED, it.managing(it.phone).station().contact?.plans)
        assertEquals(70, it.station.memory.saved().state.alarms.size)
    }

    @Test
    fun `a plan that the station refuses is not confirmed until they compare their states`() = onPair {
        it.start()
        it.connect()
        it.saveForBoth()
        val ui = it.managing(it.phone)
        val alarm = ui.views.last().alarms.single()
        // The clock of the station is far ahead, so every message looks expired to it.
        val right = it.station.clock.utcMs
        it.station.clock.advanceTo(right + 30 * 3_600_000L)
        assertEquals(EditResult.SAVED, ui.edit(AlarmEdit.Remove(alarm.spec.alarmId.value, alarm.revision)))
        runCurrent()
        assertTrue(it.phone.outbox.rows.isEmpty())
        assertEquals(PlanDelivery.WAITING, ui.station().contact?.plans)
    }

    @Test
    fun `after a restart nothing is claimed about a station that is away`() = onPair {
        it.start()
        it.connect()
        it.saveForBoth()
        it.disconnect()
        it.phone.restartProcess()
        it.phone.core.refresh()
        val ui = it.managing(it.phone)
        assertEquals(PeerContact(isConnected = false, lastUtcMs = null, PlanDelivery.UNKNOWN), ui.station().contact)
        assertEquals(ArmedStatus.ARMED, ui.onStation().armed)
    }

    @Test
    fun `the phone shows an alarm that rings only on the station`() = onPair {
        it.start()
        it.connect()
        val station = it.station.state.self.value
        val ui = it.managing(it.phone)
        assertEquals(EditResult.SAVED, ui.edit(daily(it.phone).copy(offsetsSec = mapOf(station to 300))))
        runCurrent()
        val alarm = ui.views.last().alarms.single()
        assertEquals(listOf(TargetView(station, ArmedStatus.ARMED, AlarmRisk.NONE)), alarm.targets)
        assertEquals(at("2027-01-04T07:05"), alarm.nextUtcMs)
        assertEquals("2027-01-04", alarm.nextDate.toString())
        assertTrue(it.phone.nextTimer == null)

        // The date has started, so it cannot be skipped, but the station rings five minutes later.
        suspend fun shownAt(local: String): AlarmView {
            it.phone.clock.advanceTo(at(local))
            ui.client.touch(OWN_UID, ui.sessionId)
            advanceTimeBy(10_000)
            runCurrent()
            return ui.views.last().alarms.single()
        }
        val started = shownAt("2027-01-04T07:01")
        assertEquals(at("2027-01-04T07:05"), started.nextUtcMs)
        assertEquals(null, started.nextDate)
        assertEquals(alarm.targets, started.targets)
        // Nothing has changed in the core, only the time.
        assertEquals(at("2027-01-05T07:05"), shownAt("2027-01-04T07:06").nextUtcMs)
    }

    @Test
    fun `a station shows the alarms of the phone but changes only its own`() = onPair {
        it.start()
        it.connect()
        it.saveForBoth()
        val (phone, station) = it.phone.state.self.value to it.station.state.self.value
        val ui = it.managing(it.station)
        val shown = ui.views.last().alarms.single()
        assertFalse(shown.canChange)
        assertEquals(setOf(phone, station), shown.targets.filter { target -> target.armed == ArmedStatus.ARMED }.map { target -> target.deviceId }.toSet())
        val id = shown.spec.alarmId.value
        assertNotEquals(EditResult.SAVED, ui.edit(daily(it.station, "08:00", id, shown.revision)))
        // A station may not plan for others.
        assertNotEquals(EditResult.SAVED, ui.edit(daily(it.station).copy(offsetsSec = mapOf(phone to 0, station to 0))))
        assertEquals(EditResult.SAVED, ui.edit(daily(it.station, "09:00")))
        assertEquals(listOf(false, true), ui.views.last().alarms.map { alarm -> alarm.canChange })

        // Later changes do not come to a station that was taken out, so it does not show the alarm.
        val onPhone = it.managing(it.phone)
        assertTrue(onPhone.views.last().alarms.single().canChange)
        assertEquals(EditResult.SAVED, onPhone.edit(daily(it.phone, "07:00", id, shown.revision)))
        runCurrent()
        assertEquals(listOf(true), ui.views.last().alarms.map { alarm -> alarm.canChange })
    }

    @Test
    fun `alarms set on the station itself stay on it and do not move to the phone`() = onPair {
        it.start()
        it.connect()
        assertEquals(EditResult.SAVED, it.managing(it.station).edit(daily(it.station)))
        assertEquals(GroupResult.DONE, it.managing(it.phone).remove(it.station.state.self.value))
        runCurrent()
        assertTrue(it.station.isAlone())
        assertEquals(1, it.station.state.alarms.size)
        assertNotNull(it.station.nextTimer)
        assertTrue(it.phone.state.alarms.isEmpty())
    }

    @Test
    fun `addresses are shown, and a new one is taken only after a fresh managing confirmation`() = onPair {
        it.start()
        val (phone, station) = it.phone.state.self to it.station.state.self
        val taken = mutableListOf<Pair<DeviceId, String>>()
        val addresses = mapOf(phone to "192.0.2.1", station to "192.0.2.2")
        val inner = it.phone.transport
        it.phone.transport = object : PeerTransport by inner {
            override fun addressOf(device: DeviceId) = addresses[device]

            override fun connectTo(peer: DeviceId, address: String): ConnectResult {
                taken += peer to address
                return ConnectResult.NO_NETWORK
            }
        }
        assertEquals(ConnectResult.REFUSED, PrivateUi(it.phone).run { client.connectDevice(OWN_UID, sessionId, station.value, "192.0.2.3") })
        val ui = it.managing(it.phone)
        assertEquals(addresses.mapKeys { (id, _) -> id.value }, ui.views.last().devices.associate { view -> view.deviceId to view.address })
        assertThrows<ForeignCallerException> { ui.client.connectDevice(OWN_UID + 1, ui.sessionId, station.value, "192.0.2.3") }
        assertEquals(ConnectResult.REFUSED, ui.client.connectDevice(OWN_UID, "another session", station.value, "192.0.2.3"))
        assertTrue(taken.isEmpty())

        assertEquals(ConnectResult.NO_NETWORK, ui.client.connectDevice(OWN_UID, ui.sessionId, station.value, "192.0.2.3"))
        assertEquals(listOf(station to "192.0.2.3"), taken)
    }

    @Test
    fun `a station is removed only after a fresh managing confirmation on the phone`() = onPair {
        it.startWithAlarm()
        val (phone, station) = it.phone.state.self.value to it.station.state.self.value
        assertEquals(GroupResult.REFUSED, PrivateUi(it.phone).remove(station))
        assertEquals(GroupResult.FAILED, it.managing(it.station).remove(phone))

        val ui = it.managing(it.phone)
        assertEquals(GroupResult.FAILED, ui.remove(phone))
        assertEquals(GroupResult.FAILED, ui.remove(THIRD))
        assertThrows<ForeignCallerException> { ui.client.removeDevice(OWN_UID + 1, ui.sessionId, station) }
        assertEquals(GroupResult.REFUSED, ui.client.removeDevice(OWN_UID, "another session", station))
        // The session itself is kept alive; only its confirmation gets old.
        repeat(20) { _ ->
            advanceTimeBy(SessionManager.FRESH_AUTH_MS / 20)
            ui.client.touch(OWN_UID, ui.sessionId)
        }
        assertTrue(ui.ended.isEmpty())
        assertEquals(GroupResult.REFUSED, ui.remove(station))
        assertEquals(2, it.phone.state.household.members.size)
    }

    @Test
    fun `a removal that the disk refuses leaves the station in the list`() = onPair {
        it.startWithAlarm()
        val station = it.station.state.self.value
        val ui = it.managing(it.phone)
        it.phone.diskFull = true
        assertEquals(GroupResult.FAILED, ui.remove(station))
        runCurrent()
        assertEquals(listOf(false, false), ui.views.last().devices.map { device -> device.isLeaving })
        assertTrue(ReadinessIssue.STORAGE_FAILED in ui.views.last().issues)

        it.phone.diskFull = false
        assertEquals(GroupResult.DONE, ui.remove(station))
    }

    @Test
    fun `a composition that the disk refuses is not in force and comes again`() = onPair {
        it.start()
        it.connect()
        it.station.diskFull = true
        it.phone.core.changeGroup(it.withThird(), it.composition.nextTrust)
        runCurrent()
        assertEquals(2, it.station.epoch)

        it.station.diskFull = false
        it.saveForBoth()
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(3, it.station.epoch)
        assertEquals(1, it.station.state.alarms.size)
    }

    @Test
    fun `a pairing that saves what the station already got from the phone succeeds`() = onPair {
        it.start()
        it.connect()
        val next = it.withThird()
        it.phone.core.changeGroup(next, it.composition.nextTrust)
        runCurrent()
        assertEquals(3, it.station.epoch)

        it.station.core.changeGroup(next, it.composition.nextTrust)
        assertEquals(3, it.station.epoch)
        assertThrows<IllegalArgumentException> { it.station.core.changeGroup(it.composition, it.composition.nextTrust) }
    }

    @Test
    fun `the composition is the first message of a connection`() = onPair {
        it.start()
        val frames = mutableListOf<ByteArray>()
        it.onWay = { frame -> frames += frame; null }
        it.connect()

        val opener = FrameOpener(it.station.state.self.value, it.station.keys.hpke, WireCodec())
        val opened = frames.map { frame -> opener.open(frame, it.composition, it.station.clock.utcMs) }
        val fromPhone = opened.filterIsInstance<OpenResult.Accepted>().map { result -> result.message.payload.kind }
        assertEquals(Kind.MEMBERSHIP, fromPhone.first())
        assertTrue(fromPhone.size > 1)
    }
}
