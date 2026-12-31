package dev.wakemesh.domain.engine

import dev.wakemesh.domain.model.Input
import dev.wakemesh.domain.model.Phase
import dev.wakemesh.domain.model.PresenceReport
import dev.wakemesh.domain.model.PresenceRule
import dev.wakemesh.domain.model.PresenceSource
import dev.wakemesh.domain.model.PresenceStatus
import dev.wakemesh.domain.model.PresenceStatus.AWAY_CONFIRMED
import dev.wakemesh.domain.model.PresenceStatus.HOME_CONFIRMED
import dev.wakemesh.domain.model.PresenceStatus.HOME_PROBABLE
import dev.wakemesh.domain.model.PresenceStatus.UNKNOWN
import dev.wakemesh.domain.model.Reason
import dev.wakemesh.domain.model.ResultCode
import dev.wakemesh.domain.model.UnknownPolicy
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class PresenceTest {
    private val today = occ("2026-12-31")
    private val node = TestNode(B, FakeClock(at("2026-12-30T22:00:00")))

    private fun plan(rule: PresenceRule, policy: UnknownPolicy = UnknownPolicy.RING) = node.apply(
        Input.UpsertAlarm(remote(P, "plan", node.clock.utcMs), workAlarm(presence = rule).copy(unknownPolicy = policy)),
    )

    private fun report(
        status: PresenceStatus,
        seq: Long,
        source: PresenceSource = PresenceSource.AUTOMATIC,
        until: Long = Long.MAX_VALUE,
    ) = node.apply(
        Input.PresenceUpdate(
            remote(P, "presence-$source-$seq", node.clock.utcMs), seq, source,
            PresenceReport(status, node.clock.utcMs, until),
        ),
    ).reply

    private fun status() = PresenceEvaluator.evaluate(node.state.presence, node.clock.utcMs)

    @Test
    fun `decision table`() {
        fun row(rule: PresenceRule, policy: UnknownPolicy) =
            listOf(HOME_CONFIRMED, HOME_PROBABLE, AWAY_CONFIRMED, UNKNOWN)
                .map { PresenceEvaluator.shouldRing(rule, policy, it) }
        assertEquals(listOf(true, true, true, true), row(PresenceRule.ALWAYS, UnknownPolicy.SILENT))
        assertEquals(listOf(true, true, false, true), row(PresenceRule.HOME_ONLY, UnknownPolicy.RING))
        assertEquals(listOf(true, true, false, false), row(PresenceRule.HOME_ONLY, UnknownPolicy.SILENT))
        assertEquals(listOf(false, true, true, true), row(PresenceRule.AWAY_ONLY, UnknownPolicy.RING))
        assertEquals(listOf(false, false, true, false), row(PresenceRule.AWAY_ONLY, UnknownPolicy.SILENT))
    }

    @Test
    fun `confirmed exit suppresses a home target for the whole occurrence`() {
        plan(PresenceRule.HOME_ONLY)
        node.runTo(at("2026-12-31T06:30:00"))
        report(AWAY_CONFIRMED, 1)
        node.runTo(at("2026-12-31T07:00:00"))
        assertEquals(Phase.SUPPRESSED, node.phase(today))
        report(HOME_CONFIRMED, 2)
        val snooze = Input.RemoteSnooze(remote(P, "z", node.clock.utcMs), today, 42, 1, at("2026-12-31T07:10:00"))
        assertEquals(ResultCode.APPLIED, node.apply(snooze).reply.code)
        node.runTo(at("2026-12-31T09:00:00"))
        assertTrue(node.rings.isEmpty())
        assertEquals(Phase.ARMED, node.phase(occ("2027-01-03")))
    }

    @Test
    fun `lost contact is not a departure and automatic exit expires`() {
        report(HOME_CONFIRMED, 1)
        node.clock.advanceTo(node.clock.utcMs + 13 * 3_600_000L)
        assertEquals(HOME_PROBABLE, status())
        report(AWAY_CONFIRMED, 2)
        assertEquals(AWAY_CONFIRMED, status())
        node.clock.advanceTo(node.clock.utcMs + 12 * 3_600_000L)
        assertEquals(UNKNOWN, status())
    }

    @Test
    fun `presence is checked again at the snoozed time and does not stop a ring`() {
        plan(PresenceRule.HOME_ONLY)
        node.runTo(at("2026-12-31T07:00:00"))
        report(AWAY_CONFIRMED, 1)
        assertEquals(setOf(today), node.playing)
        node.apply(Input.LocalSnooze(local("z"), today))
        node.runTo(at("2026-12-31T07:10:00"))
        assertEquals(Phase.SUPPRESSED, node.phase(today))
    }

    @Test
    fun `manual mode wins until its end and is ordered on its own`() {
        report(HOME_CONFIRMED, 5)
        val end = node.clock.utcMs + 72 * 3_600_000L
        assertEquals(ResultCode.APPLIED, report(AWAY_CONFIRMED, 1, PresenceSource.MANUAL, end).code)
        node.apply(Input.LocalHomeContact(node.clock.utcMs, Long.MAX_VALUE))
        node.clock.advanceTo(end - 1)
        assertEquals(AWAY_CONFIRMED, status())
        node.clock.advanceTo(end)
        assertEquals(HOME_PROBABLE, status())
    }

    @Test
    fun `a home contact after the exit makes presence unknown`() {
        node.apply(Input.LocalHomeContact(node.clock.utcMs, Long.MAX_VALUE))
        node.clock.advanceTo(node.clock.utcMs + 60_000)
        report(AWAY_CONFIRMED, 1)
        assertEquals(AWAY_CONFIRMED, status())
        node.clock.advanceTo(node.clock.utcMs + 60_000)
        node.apply(Input.LocalHomeContact(node.clock.utcMs, Long.MAX_VALUE))
        assertEquals(UNKNOWN, status())
    }

    @Test
    fun `old sequence numbers and other authors are refused`() {
        report(AWAY_CONFIRMED, 3)
        assertEquals(ResultCode.STALE, report(HOME_CONFIRMED, 2).code)
        val forged = Input.PresenceUpdate(
            remote(O, "f", node.clock.utcMs), 9, PresenceSource.AUTOMATIC,
            PresenceReport(HOME_CONFIRMED, node.clock.utcMs, Long.MAX_VALUE),
        )
        assertEquals(Reason.FORBIDDEN, node.apply(forged).reply.reason)
        assertEquals(AWAY_CONFIRMED, status())
    }
}
