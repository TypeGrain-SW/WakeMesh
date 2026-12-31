package dev.wakemesh.runtime.scheduling

import dev.wakemesh.domain.model.ArmFailure
import dev.wakemesh.domain.model.Input
import dev.wakemesh.domain.model.Notice
import dev.wakemesh.domain.model.Outbound
import dev.wakemesh.domain.model.Phase
import dev.wakemesh.domain.model.ReconcileReason
import dev.wakemesh.domain.model.ResultCode
import dev.wakemesh.domain.model.TriggerKey
import dev.wakemesh.domain.model.TriggerPurpose
import dev.wakemesh.runtime.receiver.WakeSource
import dev.wakemesh.runtime.storage.B
import dev.wakemesh.runtime.storage.FakeClock
import dev.wakemesh.runtime.storage.FileContent
import dev.wakemesh.runtime.storage.alarm
import dev.wakemesh.runtime.storage.at
import dev.wakemesh.runtime.storage.occ
import dev.wakemesh.runtime.storage.tap
import dev.wakemesh.runtime.storage.upsert
import java.io.File
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir

class EffectExecutorTest {
    @TempDir
    lateinit var directory: File
    private lateinit var core: TestCore
    private val today = occ("2027-01-04")
    private val tomorrow = occ("2027-01-05")
    private val evening = at("2027-01-03T22:00")
    private val base = at("2027-01-04T07:00")
    private val key = TriggerKey(B, today, 42, 0)

    @BeforeEach
    fun prepare() {
        core = TestCore(directory, FakeClock(evening))
    }

    private suspend fun plan() {
        core.setUp()
        core.submit(upsert(alarm(), evening))
    }

    private suspend fun ringNow() {
        core.clock.advanceTo(base)
        core.fireDue()
    }

    @Test
    fun `a new plan becomes armed after the plan copy and the timer`() = runTest {
        plan()
        assertEquals(Phase.ARMED, core.phase(today))
        assertEquals(mapOf(key to base), core.alarms.ringTimers())
        val saved = core.directBoot.readPlan() as FileContent.Valid
        assertTrue(saved.value.occurrences.any { it.id == today })
        assertTrue(core.outbox.entries().any { it.message is Outbound.Armed })
    }

    /** T10: the state is committed, but the process dies before the timer is set. */
    @Test
    fun `a crash between commit and arm is finished by a replay`() = runTest {
        core.setUp()
        core.killBeforeEffect = 0
        assertThrows<ProcessKilled> { core.submit(upsert(alarm(), evening)) }
        assertTrue(core.alarms.timers.isEmpty())

        core.submit(Input.Reconcile(ReconcileReason.PROCESS_RESTART))

        assertEquals(Phase.ARMED, core.phase(today))
        assertEquals(mapOf(key to base), core.alarms.ringTimers())
        assertTrue(core.state.pendingEffects.isEmpty())
    }

    @Test
    fun `a crash at any effect of a snooze ends in one timer and one message`() = runTest {
        for (index in 0..3) {
            core = TestCore(File(directory, "$index"), FakeClock(evening))
            plan()
            ringNow()
            core.clock.advanceTo(base + 60_000)
            core.killBeforeEffect = index
            runCatching { core.submit(Input.LocalSnooze(tap("s"), today)) }
            core.submit(Input.Reconcile(ReconcileReason.PROCESS_RESTART))

            val timers = core.alarms.ringTimers().filterKeys { it.occurrenceId == today }
            assertEquals(mapOf(key.copy(round = 1) to base + 660_000), timers, "crash before effect $index")
            val snoozes = core.outbox.entries().filter { it.message is Outbound.Snooze }
            assertEquals(2, snoozes.size, "crash before effect $index")
            assertTrue(core.audio.playing.isEmpty())
        }
    }

    @Test
    fun `a superseded effect does not run`() = runTest {
        core.setUp()
        core.killBeforeEffect = 0
        assertThrows<ProcessKilled> { core.submit(upsert(alarm(), evening)) }
        core.submit(upsert(alarm(time = "08:00", revision = 43), evening))
        assertEquals(
            mapOf(TriggerKey(B, today, 43, 0) to at("2027-01-04T08:00")),
            core.alarms.ringTimers(),
        )
    }

    /** T19 */
    @Test
    fun `refusals never look like an armed timer`() = runTest {
        val cases = mapOf<ArmFailure, (TestCore) -> Unit>(
            ArmFailure.EXACT_ALARM_DENIED to { it.alarms.allowed = false },
            ArmFailure.SCHEDULER_ERROR to { it.alarms.failure = IllegalStateException("limit") },
            ArmFailure.STORAGE_ERROR to { it.failProjection = true },
        )
        cases.entries.forEachIndexed { index, (failure, breakIt) ->
            core = TestCore(File(directory, "$index"), FakeClock(evening))
            core.setUp()
            breakIt(core)
            core.submit(upsert(alarm(), evening))
            assertEquals(Phase.DEGRADED, core.phase(today))
            assertEquals(failure, core.state.occurrences.getValue(today).armFailure)
            assertTrue(Notice.ARM_FAILED in core.notices.values)
            assertTrue(core.outbox.entries().none { it.message is Outbound.Armed })
        }
        // Without the plan copy the timer still exists: a ring without a reboot must not be lost.
        assertEquals(1, core.alarms.timers.size)
    }

    @Test
    fun `a revoked permission is reported as such even when the check passed`() = runTest {
        core.setUp()
        core.alarms.failure = SecurityException("revoked")
        core.submit(upsert(alarm(), evening))
        assertEquals(ArmFailure.EXACT_ALARM_DENIED, core.state.occurrences.getValue(today).armFailure)
        core.alarms.failure = null
        core.submit(Input.Reconcile(ReconcileReason.PERMISSION_CHANGED))
        assertEquals(Phase.ARMED, core.phase(today))
    }

    @Test
    fun `the next day is armed before the sound starts`() = runTest {
        plan()
        ringNow()
        assertEquals(listOf(today), core.audio.starts)
        assertEquals(setOf(tomorrow), core.alarms.ringTimers().keys.map { it.occurrenceId }.toSet())
    }

    @Test
    fun `an outdated callback makes no sound`() = runTest {
        plan()
        core.submit(upsert(alarm(time = "08:00", revision = 43), evening))
        core.clock.advanceTo(base)
        assertEquals(ResultCode.STALE, core.submit(Input.TimerFired(key), WakeSource.EXACT_ALARM))
        assertTrue(core.audio.starts.isEmpty())
        assertEquals(1, core.alarms.ringTimers().count { it.key.occurrenceId == today })
    }

    /** T08, first half: ring, Snooze and Stop before the first unlock, then no repetition. */
    @Test
    fun `the locked period rings by the plan copy and is merged after unlock`() = runTest {
        plan()
        core.clock.advanceTo(at("2027-01-04T06:00"))
        core.reboot()
        assertTrue(core.locked)
        assertEquals(base, core.alarms.ringTimers()[key])

        ringNow()
        assertEquals(listOf(today), core.audio.starts)
        core.clock.advanceTo(base + 60_000)
        assertEquals(ResultCode.APPLIED, core.submit(Input.LocalSnooze(tap("s"), today)))
        core.killProcess()
        core.clock.advanceTo(base + 660_000)
        core.fireDue()
        assertEquals(listOf(today), core.audio.starts, "rings again after a process loss")
        assertEquals(ResultCode.APPLIED, core.submit(Input.LocalStop(tap("x"), today)))

        core.unlock()
        assertEquals(Phase.DISMISSED, core.phase(today))
        assertTrue(core.audio.playing.isEmpty())
        assertEquals(1, core.audio.starts.size)
        assertEquals(setOf(tomorrow), core.alarms.ringTimers().keys.map { it.occurrenceId }.toSet())
        assertEquals(2, core.outbox.entries().count { it.message is Outbound.Stop })
        assertEquals(FileContent.Missing, core.directBoot.readJournal())
    }

    @Test
    fun `an unlock during the ring keeps one sound`() = runTest {
        plan()
        core.reboot()
        ringNow()
        core.unlock()
        assertEquals(Phase.RINGING, core.phase(today))
        assertEquals(listOf(today), core.audio.starts)
        assertEquals(setOf(today), core.audio.playing)
    }

    @Test
    fun `a stop before a reboot is known while locked`() = runTest {
        plan()
        ringNow()
        core.submit(Input.LocalStop(tap("x"), today))
        core.reboot()
        assertEquals(Phase.DISMISSED, core.phase(today))
        assertTrue(core.audio.starts.isEmpty())
    }

    /** Android 15+: the playback service must not be started from a boot broadcast. */
    @Test
    fun `an overdue ring after boot goes through a new exact alarm`() = runTest {
        plan()
        core.clock.advanceTo(base + 120_000)
        core.reboot()
        assertTrue(core.audio.starts.isEmpty())
        val check = core.alarms.ringTimers().keys.single { it.purpose == TriggerPurpose.CHECK }
        assertEquals(today, check.occurrenceId)

        core.clock.advanceTo(core.clock.utcMs + EffectExecutor.RELAUNCH_DELAY_MS)
        core.fireDue()
        assertEquals(listOf(today), core.audio.starts)
    }

    @Test
    fun `an unreadable plan copy does not cost the ring`() = runTest {
        plan()
        core.reboot()
        core.killProcess()
        directory.listFiles()!!.forEach { it.writeBytes(byteArrayOf(7)) }
        ringNow()
        assertEquals(listOf(today), core.audio.starts)
        core.unlock()
        assertEquals(Phase.RINGING, core.phase(today))
    }

    @Test
    fun `a failed player stays visible and pending`() = runTest {
        plan()
        core.audio.fails = true
        ringNow()
        assertTrue(Notice.AUDIO_FAILED in core.notices.values)
        assertFalse(core.state.pendingEffects.isEmpty())
        core.audio.fails = false
        core.submit(Input.Reconcile(ReconcileReason.PERIODIC), WakeSource.EXACT_ALARM)
        assertEquals(listOf(today), core.audio.starts)
    }

    /** T18 */
    @Test
    fun `stop of one of two simultaneous alarms leaves the other`() = runTest {
        plan()
        core.submit(upsert(alarm(id = "gym", revision = 1), evening))
        ringNow()
        val other = occ("2027-01-04", "gym")
        assertEquals(setOf(today, other), core.audio.playing)
        core.submit(Input.LocalStop(tap("x"), today))
        assertEquals(setOf(other), core.audio.playing)
        assertEquals(Phase.RINGING, core.phase(other))
    }
}
