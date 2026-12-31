package dev.wakemesh.domain.engine

import dev.wakemesh.domain.model.ArmFailure
import dev.wakemesh.domain.model.ArmResult
import dev.wakemesh.domain.model.ArmState
import dev.wakemesh.domain.model.Effect
import dev.wakemesh.domain.model.EffectResult
import dev.wakemesh.domain.model.Input
import dev.wakemesh.domain.model.Notice
import dev.wakemesh.domain.model.Phase
import dev.wakemesh.domain.model.Reason
import dev.wakemesh.domain.model.ReconcileReason
import dev.wakemesh.domain.model.ResultCode
import java.time.DayOfWeek
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Effects, lateness, reboot, clock changes and DST (T09, T10, T19 in the pure part). */
class RecoveryTest {
    private val today = occ("2026-12-31")
    private val sunday = occ("2027-01-03")
    private val node = TestNode(B, FakeClock(at("2026-12-30T22:00:00")))

    private fun plan() = node.apply(Input.UpsertAlarm(remote(P, "plan", node.clock.utcMs), workAlarm()))

    private fun reconcile(reason: ReconcileReason) = node.apply(Input.Reconcile(reason))

    @Test
    fun `ARMED needs a successful result with the expected time`() {
        node.executes = false
        val effect = plan().effects.filterIsInstance<Effect.ArmTimer>().single()
        assertEquals(Phase.PENDING_ARM, node.phase(today))
        val done = Input.EffectCompleted(effect.id, effect.version, EffectResult.Done)
        assertEquals(ResultCode.REJECTED, node.apply(done).reply.code)
        val foreign = effect.version.copy(generation = effect.version.generation + 1)
        val armed = EffectResult.Arm(ArmResult.Armed(effect.plan.triggerUtcMs))
        assertEquals(ResultCode.STALE, node.apply(Input.EffectCompleted(effect.id, foreign, armed)).reply.code)
        assertEquals(Phase.PENDING_ARM, node.phase(today))
        assertEquals(ResultCode.APPLIED, node.apply(Input.EffectCompleted(effect.id, effect.version, armed)).reply.code)
        assertEquals(Phase.ARMED, node.phase(today))
        val before = node.state
        assertEquals(ResultCode.STALE, node.apply(Input.EffectCompleted(effect.id, effect.version, armed)).reply.code)
        assertEquals(before, node.state)
    }

    @Test
    fun `a wrong armed time is not readiness`() {
        node.executes = false
        val effect = plan().effects.filterIsInstance<Effect.ArmTimer>().single()
        val wrong = EffectResult.Arm(ArmResult.Armed(effect.plan.triggerUtcMs + 1))
        node.apply(Input.EffectCompleted(effect.id, effect.version, wrong))
        assertEquals(Phase.DEGRADED, node.phase(today))
    }

    @Test
    fun `a denied scheduler degrades and recovers after the permission returns`() {
        node.armFailure = ArmFailure.EXACT_ALARM_DENIED
        plan()
        assertEquals(Phase.DEGRADED, node.phase(today))
        assertEquals(ArmFailure.EXACT_ALARM_DENIED, node.occurrence(today).armFailure)
        assertTrue(Notice.ARM_FAILED in node.notices && node.sent.isEmpty())
        node.armFailure = null
        reconcile(ReconcileReason.PERMISSION_CHANGED)
        assertEquals(Phase.ARMED, node.phase(today))
    }

    @Test
    fun `a crash between commit and arm is finished by reconciliation`() {
        node.executes = false
        plan()
        assertTrue(node.timers.isEmpty())
        node.executes = true
        reconcile(ReconcileReason.PROCESS_RESTART)
        assertEquals(listOf(at("2026-12-31T07:00:00")), node.timers.values.toList())
        assertEquals(Phase.ARMED, node.phase(today))
    }

    @Test
    fun `a crash after stop never replays the sound`() {
        plan()
        node.executes = false
        node.clock.advanceTo(at("2026-12-31T07:00:00"))
        val start = node.apply(Input.TimerFired(node.timers.keys.single())).effects.single { it is Effect.StartAudio }
        node.apply(Input.LocalStop(local("stop"), today))
        assertTrue(!node.state.isCurrent(start))
        node.executes = true
        reconcile(ReconcileReason.PROCESS_RESTART)
        assertTrue(node.rings.isEmpty())
        assertEquals(Phase.ARMED, node.phase(sunday))
    }

    @Test
    fun `reboot restores timers even without an explicit reconcile`() {
        plan()
        node.reboot()
        node.clock.advanceTo(at("2026-12-31T06:00:00"))
        node.apply(Input.LocalHomeContact(node.clock.utcMs, node.clock.utcMs))
        assertEquals(listOf(at("2026-12-31T07:00:00")), node.timers.values.toList())
    }

    @Test
    fun `lateness of ten minutes rings once and later is missed`() {
        for ((time, phase) in listOf("07:10:00" to Phase.RINGING, "07:10:00.001" to Phase.MISSED)) {
            val station = TestNode(B, FakeClock(at("2026-12-30T22:00:00")))
            station.apply(Input.UpsertAlarm(remote(P, "plan", station.clock.utcMs), workAlarm()))
            station.reboot()
            station.clock.advanceTo(at("2026-12-31T$time"))
            repeat(2) { station.apply(Input.Reconcile(ReconcileReason.BOOT)) }
            assertEquals(phase, station.phase(today))
            assertEquals(if (phase == Phase.RINGING) 1 else 0, station.rings.size)
            assertEquals(phase == Phase.MISSED, Notice.MISSED in station.notices)
            assertEquals(Phase.ARMED, station.phase(sunday))
        }
    }

    @Test
    fun `history is not replayed after a long absence`() {
        plan()
        node.reboot()
        node.clock.advanceTo(at("2027-01-20T07:03:00"))
        reconcile(ReconcileReason.BOOT)
        assertEquals(listOf(occ("2027-01-20")), node.rings.map { it.first })
        assertEquals(Phase.MISSED, node.phase(today))
    }

    @Test
    fun `process loss resumes the ring with the original limit`() {
        plan()
        node.runTo(at("2026-12-31T07:04:00"))
        node.loseProcess()
        val play = reconcile(ReconcileReason.PROCESS_RESTART).effects.filterIsInstance<Effect.StartAudio>().single()
        assertEquals(6 * 60_000L, play.maxDurationMs)
        assertEquals(setOf(today), node.playing)
        node.reboot()
        node.clock.advanceTo(at("2026-12-31T07:10:00"))
        reconcile(ReconcileReason.BOOT)
        assertEquals(Phase.TIMED_OUT, node.phase(today))
        assertTrue(node.playing.isEmpty())
    }

    @Test
    fun `an outdated callback is silent and keeps the current plan`() {
        plan()
        val old = node.timers.keys.single()
        node.runTo(at("2026-12-31T07:00:00"))
        node.apply(Input.LocalSnooze(local("z"), today))
        val rings = node.rings.size
        assertEquals(Reason.OUTDATED, node.apply(Input.TimerFired(old)).reply.reason)
        assertEquals(rings, node.rings.size)
        assertEquals(listOf(at("2026-12-31T07:10:00")), node.timersOf(today))
        val early = node.apply(Input.TimerFired(old.copy(round = 1)))
        assertEquals(Reason.NOT_DUE, early.reply.reason)
        assertEquals(listOf(at("2026-12-31T07:10:00")), node.timersOf(today))
    }

    @Test
    fun `an outdated callback just before the new time does not start the sound early`() {
        plan()
        val old = node.timers.keys.single()
        node.runTo(at("2026-12-31T07:00:00"))
        node.apply(Input.LocalSnooze(local("z"), today))
        node.runTo(at("2026-12-31T07:09:58"))
        assertEquals(Reason.OUTDATED, node.apply(Input.TimerFired(old)).reply.reason)
        assertTrue(node.playing.isEmpty())
        node.runTo(at("2026-12-31T07:10:00"))
        assertEquals(setOf(today), node.playing)
    }

    @Test
    fun `moving the clock back after stop does not ring again`() {
        plan()
        node.runTo(at("2026-12-31T07:00:00"))
        node.apply(Input.LocalStop(local("stop"), today))
        node.clock.setWallTime(at("2026-12-31T06:30:00"))
        reconcile(ReconcileReason.TIME_SET)
        node.runTo(at("2026-12-31T12:00:00"))
        assertEquals(1, node.rings.size)
    }

    @Test
    fun `ring limit does not depend on the wall clock`() {
        plan()
        node.runTo(at("2026-12-31T07:00:00"))
        node.clock.setWallTime(at("2026-12-31T09:00:00"))
        reconcile(ReconcileReason.TIME_SET)
        assertEquals(setOf(today), node.playing)
    }

    @Test
    fun `device zone change does not move the plan`() {
        plan()
        reconcile(ReconcileReason.TIMEZONE_CHANGED)
        assertEquals(listOf(at("2026-12-31T07:00:00")), node.timers.values.toList())
    }

    @Test
    fun `snooze over midnight keeps the source date`() {
        val late = workAlarm(1, "late", "23:55")
        node.apply(Input.UpsertAlarm(remote(P, "late", node.clock.utcMs), late))
        val source = occ("2026-12-30", "late")
        node.runTo(at("2026-12-30T23:55:00"))
        node.apply(Input.LocalSnooze(local("z"), source, 600))
        node.runTo(at("2026-12-31T00:05:00"))
        assertEquals(setOf(source), node.playing)
        node.apply(Input.LocalStop(local("s"), source))
        assertEquals(Phase.ARMED, node.phase(occ("2026-12-31", "late")))
    }

    @Test
    fun `DST gap and overlap ring once per source date`() {
        val everyDay = DayOfWeek.entries.toSet()
        val cases = listOf(
            Triple("2026-03-26T12:00:00", "02:30", occ("2026-03-27", "dst")),
            Triple("2026-10-24T12:00:00", "01:30", occ("2026-10-25", "dst")),
        )
        for ((start, time, id) in cases) {
            val station = TestNode(B, FakeClock(at(start)))
            val spec = workAlarm(1, "dst", time).copy(weekdays = everyDay)
            station.apply(Input.UpsertAlarm(remote(P, "dst", station.clock.utcMs), spec))
            station.runTo(at(start) + 24 * 3_600_000L)
            assertEquals(listOf(id), station.rings.map { it.first })
        }
    }

    @Test
    fun `terminal results live thirty days`() {
        plan()
        node.runTo(at("2026-12-31T07:00:00"))
        node.apply(Input.LocalStop(local("stop"), today))
        node.runTo(at("2027-01-30T06:00:00"))
        reconcile(ReconcileReason.PERIODIC)
        assertEquals(Phase.DISMISSED, node.phase(today))
        node.runTo(at("2027-01-31T06:00:00"))
        reconcile(ReconcileReason.PERIODIC)
        assertTrue(today !in node.state.occurrences && node.state.inbox.isEmpty())
        val old = Input.RemoteStop(remote(O, "old", node.clock.utcMs), today, 42, 0)
        assertEquals(ResultCode.STALE, node.apply(old).reply.code)
        assertTrue(today !in node.state.occurrences)
    }
}
