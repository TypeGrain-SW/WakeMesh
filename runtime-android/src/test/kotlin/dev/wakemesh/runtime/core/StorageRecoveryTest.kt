package dev.wakemesh.runtime.core

import dev.wakemesh.domain.model.Input
import dev.wakemesh.domain.model.Phase
import dev.wakemesh.domain.model.ReconcileReason
import dev.wakemesh.domain.publicapi.PublicAction
import dev.wakemesh.domain.publicapi.PublicActionResult
import dev.wakemesh.domain.publicapi.PublicMode
import dev.wakemesh.domain.publicapi.PublicReadiness
import dev.wakemesh.runtime.receiver.WakeSource
import dev.wakemesh.runtime.scheduling.FakeAudio
import dev.wakemesh.runtime.security.OWN_UID
import dev.wakemesh.runtime.storage.FileContent
import dev.wakemesh.runtime.storage.at
import java.io.File
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

private const val DAY = "2027-01-04"

/** Outcomes of the locked period and of a damaged storage must survive every way back (T08, T19). */
class StorageRecoveryTest {
    @TempDir
    lateinit var directory: File

    /** A daily alarm at 07:00 that rings before the first unlock. */
    private fun ringingLocked(test: suspend TestScope.(CoreDevice) -> Unit) = runTest {
        val device = CoreDevice(this, directory)
        device.core.refresh()
        assertEquals(EditResult.SAVED, device.save(daily(device)))
        device.boot()
        device.advanceTo("${DAY}T07:00")
        test(device)
    }

    private suspend fun CoreDevice.press(action: PublicAction) = assertEquals(
        PublicActionResult.APPLIED,
        hub.openPublic(OWN_UID) {}.act(OWN_UID, checkNotNull(public.station.ringing).token, action),
    )

    private suspend fun CoreDevice.unlock() {
        unlocked = true
        core.onUserUnlocked()
    }

    private fun CoreDevice.today() = phase(occurrence(DAY))

    /** Without the plan copy the phase is honestly DEGRADED, but the timer is there. */
    private fun CoreDevice.assertPostponedTo(time: String) {
        assertTrue(today() == Phase.SNOOZED || today() == Phase.DEGRADED, "${today()}")
        assertEquals(1, state.occurrences.getValue(occurrence(DAY)).round)
        assertEquals(at("${DAY}T$time"), nextTimer)
    }

    private suspend fun CoreDevice.assertRingsOnceMoreAt(time: String) {
        assertPostponedTo(time)
        assertTrue(playing.isEmpty())
        advanceTo("${DAY}T$time")
        assertEquals(setOf(occurrence(DAY)), playing)
    }

    /** Everything is on disk, and one more start changes nothing. */
    private suspend fun CoreDevice.assertSettled(phase: Phase) {
        assertEquals(phase, memory.saved().state.occurrences.getValue(occurrence(DAY)).phase)
        assertEquals(FileContent.Missing, directBoot.readJournal())
        assertEquals(PublicReadiness.READY, public.station.readiness)
        restartProcess()
        core.refresh()
        assertEquals(phase, today())
    }

    @ParameterizedTest
    @ValueSource(strings = ["07:01", "07:11"])
    fun `a snooze before the unlock survives a full disk`(unlockAt: String) = ringingLocked {
        it.clock.advanceTo(at("${DAY}T07:02".takeIf { unlockAt > "07:02" } ?: "${DAY}T07:00"))
        it.press(PublicAction.SNOOZE)
        it.diskFull = true
        it.clock.advanceTo(at("${DAY}T$unlockAt"))
        it.unlock()

        assertEquals(PublicReadiness.NOT_READY, it.public.station.readiness)
        assertTrue(it.directBoot.readJournal() is FileContent.Valid, "the journal is the only durable copy")
        it.assertRingsOnceMoreAt(if (unlockAt > "07:02") "07:12" else "07:10")

        it.diskFull = false
        it.press(PublicAction.STOP)
        // Tomorrow was planned without a plan copy; the next check arms it properly.
        it.core.reconcilePeriodically()
        it.assertSettled(Phase.DISMISSED)
    }

    @ParameterizedTest
    @ValueSource(strings = ["07:01", "07:15"])
    fun `a stop before the unlock survives a full disk`(unlockAt: String) = ringingLocked {
        it.press(PublicAction.STOP)
        it.diskFull = true
        it.advanceTo("${DAY}T$unlockAt")
        it.unlock()

        assertEquals(Phase.DISMISSED, it.today())
        assertTrue(it.playing.isEmpty())
        it.advanceTo("${DAY}T07:30")
        assertTrue(it.playing.isEmpty())

        it.diskFull = false
        it.core.reconcilePeriodically()
        it.assertSettled(Phase.DISMISSED)
    }

    @Test
    fun `a process that dies before the disk is free merges the journal again`() = ringingLocked {
        it.press(PublicAction.SNOOZE)
        it.diskFull = true
        it.unlock()
        it.restartProcess()
        it.core.refresh()
        it.assertPostponedTo("07:10")

        it.diskFull = false
        it.restartProcess()
        it.core.refresh()
        it.assertSettled(Phase.SNOOZED)
        it.assertRingsOnceMoreAt("07:10")
    }

    @ParameterizedTest
    @ValueSource(strings = ["07:01", "07:15"])
    fun `a stop that never reached the journal is carried over the unlock`(unlockAt: String) = ringingLocked {
        it.diskFull = true
        it.press(PublicAction.STOP)
        it.advanceTo("${DAY}T$unlockAt")
        it.unlock()

        assertEquals(Phase.DISMISSED, it.today())
        assertTrue(it.playing.isEmpty())
        it.diskFull = false
        it.core.reconcilePeriodically()
        it.assertSettled(Phase.DISMISSED)
    }

    @Test
    fun `a snooze that never reached the journal is carried over the unlock`() = ringingLocked {
        it.diskFull = true
        it.press(PublicAction.SNOOZE)
        it.unlock()

        it.diskFull = false
        it.assertRingsOnceMoreAt("07:10")
        it.press(PublicAction.STOP)
        // Tomorrow was planned without a plan copy; the next check arms it properly.
        it.core.reconcilePeriodically()
        it.assertSettled(Phase.DISMISSED)
    }

    /** The database is written, but the file is not deleted, so the journal stays for a while. */
    @Test
    fun `a journal that could not be cleared does not undo later outcomes`() = runTest {
        val device = CoreDevice(this, directory)
        device.core.refresh()
        device.save(daily(device))
        device.boot()
        // A wrong clock starts the ring and is corrected: the journal ends with a reopened round.
        val real = device.clock.utcMs
        device.clock.utcMs = at("${DAY}T07:00")
        device.core.submit(Input.Reconcile(ReconcileReason.TIME_SET), WakeSource.SYSTEM)
        device.clock.utcMs = real
        device.core.submit(Input.Reconcile(ReconcileReason.TIME_SET), WakeSource.SYSTEM)

        val obstacle = File(directory, "journal.tmp/file").also { file -> file.mkdirs() }
        device.unlock()
        device.advanceTo("${DAY}T07:00")
        device.clock.advanceTo(at("${DAY}T07:10"))
        device.core.submit(Input.RingTimeout(device.occurrence(DAY)), WakeSource.PLAYBACK_SERVICE)
        assertEquals(Phase.TIMED_OUT, device.today())
        assertTrue(device.directBoot.readJournal() is FileContent.Valid)

        device.restartProcess()
        device.core.refresh()
        assertEquals(Phase.TIMED_OUT, device.today())
        obstacle.delete()
        device.core.reconcilePeriodically()
        device.assertSettled(Phase.TIMED_OUT)
    }

    /** The plan copy is older than the database, so the locked node rings for a date that is already stopped. */
    @Test
    fun `the unlock ends a sound that the main storage knows as stopped`() = runTest {
        val device = CoreDevice(this, directory)
        device.core.refresh()
        device.save(daily(device))
        val obstacle = File(directory, "plan.tmp").also { it.mkdirs() }
        device.advanceTo("${DAY}T07:00")
        device.press(PublicAction.STOP)
        obstacle.delete()
        device.boot()
        device.advanceTo("${DAY}T07:01")
        assertEquals(setOf(device.occurrence(DAY)), device.playing)

        device.diary.clear()
        device.unlock()
        assertEquals(Phase.DISMISSED, device.today())
        assertTrue(device.playing.isEmpty())
        assertEquals(1, device.diary.count { it.startsWith("silent ") })
    }

    /** A database error that goes away while the process lives. */
    private fun damaged(test: suspend TestScope.(CoreDevice) -> Unit) = runTest {
        val device = CoreDevice(this, directory)
        device.core.refresh()
        device.save(daily(device))
        device.store.unreadable = true
        device.restartProcess()
        device.core.refresh()
        assertEquals(PublicReadiness.NOT_READY, device.public.station.readiness)
        test(device)
    }

    @Test
    fun `the periodic check returns a repaired database with the outcomes of the damaged time`() = damaged {
        it.advanceTo("${DAY}T07:00")
        it.press(PublicAction.STOP)
        it.store.unreadable = false
        val opened = it.mainOpened
        it.core.reconcilePeriodically()

        assertEquals(PublicReadiness.READY, it.public.station.readiness)
        assertEquals(1, it.state.alarms.size)
        assertEquals(EditResult.SAVED, it.save(daily(it, "06:30", it.onlyAlarm().alarmId.value, base = 1)))
        assertEquals(opened, it.mainOpened, "one process opens one database")
        it.assertSettled(Phase.DISMISSED)
    }

    @Test
    fun `an opened screen returns a repaired database without a second sound`() = damaged {
        it.advanceTo("${DAY}T07:00")
        it.store.unreadable = false
        it.hub.openPublic(OWN_UID) {}.recheck(OWN_UID)

        assertEquals(1, it.state.alarms.size)
        assertEquals(PublicMode.RINGING, it.public.station.mode)
        assertEquals(1, (it.audio as FakeAudio).starts.size)
        it.press(PublicAction.STOP)
        assertTrue(it.playing.isEmpty())
    }

    @Test
    fun `an outcome that only the memory knew survives the repair`() = damaged {
        it.advanceTo("${DAY}T07:00")
        it.diskFull = true
        it.press(PublicAction.STOP)
        it.core.reconcilePeriodically()
        assertEquals(Phase.DISMISSED, it.today(), "a failed attempt must not reset the node")

        it.diskFull = false
        it.store.unreadable = false
        it.core.reconcilePeriodically()
        it.assertSettled(Phase.DISMISSED)
    }

    @Test
    fun `an unlock with an unreadable database keeps what the memory knew`() = ringingLocked {
        it.diskFull = true
        it.press(PublicAction.STOP)
        it.store.unreadable = true
        it.unlock()
        assertEquals(Phase.DISMISSED, it.today())
        assertTrue(it.playing.isEmpty())
        assertEquals(EditResult.FAILED, it.save(daily(it, "09:00")))
    }

    @Test
    fun `the user is told once about a damaged storage and once about its return`() = damaged {
        it.core.reconcilePeriodically()
        it.core.refresh()
        assertEquals(listOf(true), it.storageNotices.dropWhile { shown -> !shown })

        it.store.unreadable = false
        it.core.reconcilePeriodically()
        it.core.reconcilePeriodically()
        assertEquals(listOf(true, false), it.storageNotices.dropWhile { shown -> !shown })
    }
}
