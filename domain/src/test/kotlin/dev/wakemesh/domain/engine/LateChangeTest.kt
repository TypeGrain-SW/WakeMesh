package dev.wakemesh.domain.engine

import dev.wakemesh.domain.model.AlarmSpec
import dev.wakemesh.domain.model.Input
import dev.wakemesh.domain.model.Outbound
import dev.wakemesh.domain.model.Phase
import dev.wakemesh.domain.model.Reply
import dev.wakemesh.domain.model.ResultCode
import java.time.DayOfWeek
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Changes of the plan that reach a node around or after the start of today's date (issue 12). */
class LateChangeTest {
    private val eve = at("2026-12-30T22:00:00")
    private val today = occ("2026-12-31")

    private fun clock(time: String) = at("2026-12-31T$time")

    private fun TestNode.edit(spec: AlarmSpec): Reply = apply(Input.UpsertAlarm(local("plan-${spec.revision}"), spec)).reply

    private fun TestNode.stop(message: String): Reply = apply(Input.LocalStop(local(message), today)).reply

    private fun TestNode.skip(revision: Long, skip: Boolean): Reply =
        apply(Input.SkipOccurrence(local("skip-$revision"), today, revision, skip)).reply

    private fun TestNode.ringsToday(): List<Long> = rings.filter { it.first == today }.map { it.second }

    /** Hands the last plan of [author] over as a message or, with another [message], as a part of a snapshot. */
    private fun TestNode.take(author: TestNode, sentUtcMs: Long = author.clock.utcMs, message: String? = null): Reply {
        val effect = author.sent.last { it.message is Outbound.Upsert }
        val plan = effect.message as Outbound.Upsert
        val origin = remote(author.id, message ?: effect.messageId.value, sentUtcMs)
        return apply(Input.UpsertAlarm(origin, plan.spec, plan.stamps)).reply
    }

    // The move and a Skip of the new time come late, in any order.

    @Test
    fun `a moved and skipped date silences an old Snooze whatever comes first`() {
        val phone = TestNode(P, FakeClock(eve)).apply { edit(workAlarm()) }
        val station = TestNode(B, FakeClock(eve)).apply { take(phone) }
        phone.runTo(clock("07:09:00"))
        phone.edit(workAlarm(43, time = "07:20"))
        val moved = phone.sent.last().message as Outbound.Upsert
        val skipped = moved.stamps.map { if (it.date == today.date) it.copy(skipped = true, skipRevision = 44) else it }
        station.runTo(clock("07:19:00"))
        station.apply(Input.LocalSnooze(local("snooze"), today, 840))
        station.runTo(clock("07:31:00"))
        val now = station.clock.utcMs
        // The snapshot is written now, the message is as old as the edit.
        val snapshot = Input.UpsertAlarm(remote(P, "snapshot", now), moved.spec, skipped)
        val message = Input.UpsertAlarm(remote(P, "message", clock("07:09:00")), moved.spec, moved.stamps)
        for (order in listOf(listOf(snapshot), listOf(snapshot, message), listOf(message, snapshot))) {
            val node = station.fork()
            order.forEach { assertEquals(ResultCode.APPLIED, node.apply(it).reply.code) }
            node.runTo(clock("07:40:00"))
            assertTrue(node.ringsToday().isEmpty(), "${order.map { it.origin.messageId }} ${node.occurrence(today)}")
        }
    }
}
