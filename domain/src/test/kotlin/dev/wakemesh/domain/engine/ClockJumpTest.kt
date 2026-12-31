package dev.wakemesh.domain.engine

import dev.wakemesh.domain.model.Input
import dev.wakemesh.domain.model.Phase
import dev.wakemesh.domain.model.ReconcileReason
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** A wrong wall clock that is corrected later must not cost a wake-up (R1, RFC section 6). */
class ClockJumpTest {
    private val today = occ("2026-12-31")
    private val node = TestNode(B, FakeClock(at("2026-12-30T22:00:00")))

    private fun setTime(local: String) {
        node.clock.setWallTime(at(local))
        node.apply(Input.Reconcile(ReconcileReason.TIME_SET))
    }

    @Test
    fun `an alarm missed by a wrong clock rings after the clock is corrected`() {
        node.apply(Input.UpsertAlarm(remote(P, "plan", node.clock.utcMs), workAlarm()))
        setTime("2026-12-31T12:00:00")
        assertEquals(Phase.MISSED, node.phase(today))
        setTime("2026-12-30T22:01:00")
        node.runTo(at("2026-12-31T07:00:00"))
        assertEquals(listOf(today to at("2026-12-31T07:00:00")), node.rings)
    }

    @Test
    fun `a jump beyond retention and back keeps the alarm`() {
        node.apply(Input.UpsertAlarm(remote(P, "plan", node.clock.utcMs), workAlarm()))
        setTime("2027-06-01T12:00:00")
        setTime("2026-12-30T22:01:00")
        node.runTo(at("2026-12-31T07:00:00"))
        assertEquals(listOf(today to at("2026-12-31T07:00:00")), node.rings)
    }

    @Test
    fun `a stopped alarm stays stopped when the clock goes back`() {
        node.apply(Input.UpsertAlarm(remote(P, "plan", node.clock.utcMs), workAlarm()))
        node.runTo(at("2026-12-31T07:00:00"))
        node.apply(Input.LocalStop(local("stop"), today))
        setTime("2026-12-31T06:00:00")
        node.runTo(at("2026-12-31T08:00:00"))
        assertEquals(1, node.rings.size)
        assertEquals(Phase.DISMISSED, node.phase(today))
    }

    @Test
    fun `a ring caused by a wrong clock does not use up the real one`() {
        node.apply(Input.UpsertAlarm(remote(P, "plan", node.clock.utcMs), workAlarm()))
        setTime("2026-12-31T07:01:00")
        node.clock.advanceTo(at("2026-12-31T07:12:00"))
        node.apply(Input.RingTimeout(today))
        assertEquals(Phase.TIMED_OUT, node.phase(today))
        setTime("2026-12-30T22:12:00")
        node.runTo(at("2026-12-31T07:00:00"))
        assertEquals(at("2026-12-31T07:00:00"), node.rings.last().second)
        assertEquals(2, node.rings.size)
    }

    @Test
    fun `an edit received under a wrong clock applies to the reopened alarm`() {
        node.apply(Input.UpsertAlarm(remote(P, "plan", node.clock.utcMs), workAlarm()))
        setTime("2026-12-31T12:00:00")
        node.apply(Input.UpsertAlarm(remote(P, "edit", at("2026-12-30T22:00:30")), workAlarm(revision = 43, time = "06:30")))
        setTime("2026-12-30T22:01:00")
        node.runTo(at("2026-12-31T08:00:00"))
        assertEquals(listOf(today to at("2026-12-31T06:30:00")), node.rings)
    }
}
