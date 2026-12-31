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

    private fun mesh() = TestMesh(eve).also {
        it.p.edit(workAlarm())
        it.deliver()
    }

    // One edit takes today's date out of the plan, the next one brings it back.

    /** O misses the first edit, rings by revision 42 and is stopped; P and B have no ring today at that moment. */
    private fun removedAndStopped(removal: AlarmSpec): TestMesh = mesh().apply {
        runTo(clock("06:55:00"))
        offline += O
        assertEquals(ResultCode.APPLIED, p.edit(removal).code)
        runTo(clock("07:05:30"))
        offline.clear()
        assertEquals(ResultCode.APPLIED, o.stop("stop").code)
        deliver()
    }

    private val removals = listOf(
        workAlarm(43, time = "06:30"),
        workAlarm(43).copy(enabled = false),
        workAlarm(43).copy(weekdays = setOf(DayOfWeek.MONDAY)),
        workAlarm(43).let { spec -> spec.copy(targets = spec.targets.filter { it.deviceId != B }) },
    )

    @Test
    fun `a removed date that comes back at a later time than the stopped one rings on every node`() {
        for (removal in removals) {
            val mesh = removedAndStopped(removal)
            mesh.runTo(clock("07:10:00"))
            assertEquals(ResultCode.APPLIED, mesh.p.edit(workAlarm(44, time = "07:20")).code)
            mesh.deliver()
            mesh.runTo(clock("07:26:00"))
            assertEquals(clock("07:20:00"), mesh.p.ringsToday().last(), "$removal")
            assertEquals(clock("07:20:00"), mesh.b.ringsToday().last(), "$removal")
            assertEquals(listOf(clock("07:05:00"), clock("07:25:00")), mesh.o.ringsToday(), "$removal")

            // The Stop of the earlier ring comes once more, for example with a snapshot.
            val old = Input.RemoteStop(remote(O, "again", mesh.b.clock.utcMs), today, 42, 0)
            assertEquals(ResultCode.STALE, mesh.b.apply(old).reply.code)
            assertEquals(setOf(today), mesh.b.playing)
            mesh.b.stop("second")
            mesh.deliver()
            mesh.nodes.values.forEach { assertTrue(it.playing.isEmpty()) }
        }
    }

    @Test
    fun `a removed date that comes back at the same time is ended by the Stop of the first plan`() {
        for (removal in removals.drop(1)) {
            val mesh = mesh()
            mesh.runTo(clock("06:55:00"))
            mesh.offline += O
            mesh.p.edit(removal)
            mesh.p.edit(workAlarm(44))
            mesh.runTo(clock("07:05:30"))
            mesh.offline.clear()
            mesh.o.stop("stop")
            mesh.deliver()
            mesh.runTo(clock("12:00:00"))
            mesh.nodes.values.forEach { assertEquals(Phase.DISMISSED, it.phase(today), "$removal ${it.id}") }
        }
    }

    // A change made after T by the author's clock reaches a node with a slower clock.

    @Test
    fun `a change after the start does not cancel the date under a slower clock`() {
        val changes = listOf<(TestNode) -> Reply>(
            { it.edit(workAlarm(43).copy(privateLabel = "x")) },
            { it.edit(workAlarm(43, time = "06:00")) },
            { it.edit(workAlarm(43).copy(enabled = false)) },
            { it.apply(Input.DeleteAlarm(local("delete"), today.alarmId, 43)).reply },
        )
        changes.forEachIndexed { index, change ->
            val phone = TestNode(P, FakeClock(eve)).apply { edit(workAlarm()) }
            val backup = TestNode(O, FakeClock(eve)).apply { take(phone) }
            phone.runTo(clock("07:00:05"))
            backup.runTo(clock("06:59:45"))
            assertEquals(ResultCode.APPLIED, change(phone).code)
            when (val message = phone.sent.last().message) {
                is Outbound.Delete -> {
                    val origin = remote(P, "delete", phone.clock.utcMs)
                    backup.apply(Input.DeleteAlarm(origin, message.alarmId, message.revision))
                }
                else -> backup.take(phone)
            }
            backup.apply(Input.Reconcile(dev.wakemesh.domain.model.ReconcileReason.PERIODIC))
            backup.runTo(clock("07:05:10"))
            assertEquals(listOf(clock("07:05:00")), backup.ringsToday(), "change $index")
        }
    }

    @Test
    fun `a change before the start still cancels the date, also when the author's clock is fast`() {
        val phone = TestNode(P, FakeClock(eve)).apply { edit(workAlarm()) }
        val station = TestNode(B, FakeClock(eve)).apply { take(phone) }
        val behindFastAuthor = station.fork()
        phone.runTo(clock("06:30:00"))
        phone.edit(workAlarm(43).copy(enabled = false))
        listOf(station, behindFastAuthor).forEach { it.runTo(clock("06:30:00")) }
        station.take(phone)
        behindFastAuthor.take(phone, sentUtcMs = clock("07:30:00"))
        listOf(station, behindFastAuthor).forEach {
            it.runTo(clock("08:00:00"))
            assertTrue(it.ringsToday().isEmpty())
        }
    }

    // A cancelled Skip becomes known after T.

    private fun skippedPair(node: TestNode): TestNode {
        val phone = TestNode(P, FakeClock(eve)).apply { edit(workAlarm()) }
        node.take(phone)
        phone.skip(43, true)
        node.apply(Input.SkipOccurrence(remote(P, "skip-43", eve), today, 43, true))
        assertEquals(Phase.SKIPPED, node.phase(today))
        phone.runTo(clock("06:55:00"))
        return phone
    }

    @Test
    fun `a cancelled Skip that comes after the start brings back a ring that is still ahead`() {
        val byPlan = TestNode(O, FakeClock(eve))
        val phone = skippedPair(byPlan)
        val byMessage = byPlan.fork()
        phone.skip(44, false)
        phone.edit(workAlarm(45).copy(privateLabel = "x"))
        listOf(byPlan, byMessage).forEach { it.runTo(clock("07:02:00")) }
        assertEquals(ResultCode.APPLIED, byPlan.take(phone).code)
        val message = Input.SkipOccurrence(remote(P, "skip-44", clock("06:55:00")), today, 44, false)
        assertEquals(ResultCode.APPLIED, byMessage.apply(message).reply.code)
        listOf(byPlan, byMessage).forEach {
            it.runTo(clock("07:05:10"))
            assertEquals(listOf(clock("07:05:00")), it.ringsToday())
        }
    }

    @Test
    fun `a Snooze learned while the date was skipped holds after the cancellation`() {
        val station = TestNode(B, FakeClock(eve))
        val phone = skippedPair(station)
        phone.skip(44, false)
        phone.edit(workAlarm(45).copy(privateLabel = "x"))
        station.runTo(clock("07:01:00"))
        station.apply(Input.RemoteSnooze(remote(O, "snooze", clock("07:01:00")), today, 42, 1, clock("07:11:00")))
        assertEquals(Phase.SKIPPED, station.phase(today))
        station.runTo(clock("07:02:00"))
        station.take(phone)
        station.runTo(clock("07:11:10"))
        assertEquals(listOf(clock("07:11:00")), station.ringsToday())
    }

    @Test
    fun `a Stop learned while the date was skipped holds after the cancellation`() {
        val station = TestNode(B, FakeClock(eve))
        val phone = skippedPair(station)
        phone.skip(44, false)
        phone.edit(workAlarm(45).copy(privateLabel = "x"))
        station.runTo(clock("07:01:00"))
        assertEquals(ResultCode.APPLIED, station.apply(Input.RemoteStop(remote(O, "stop", clock("07:01:00")), today, 42, 0)).reply.code)
        station.take(phone)
        station.runTo(clock("08:00:00"))
        assertTrue(station.ringsToday().isEmpty())
        assertEquals(Phase.DISMISSED, station.phase(today))
    }

    @Test
    fun `a late Skip still does not silence a started date`() {
        val backup = TestNode(O, FakeClock(eve))
        val phone = TestNode(P, FakeClock(eve)).apply { edit(workAlarm()) }
        backup.take(phone)
        backup.runTo(clock("07:02:00"))
        val skip = Input.SkipOccurrence(remote(P, "skip", clock("06:59:00")), today, 43, true)
        assertEquals(ResultCode.FAILED, backup.apply(skip).reply.code)
        backup.runTo(clock("07:05:10"))
        assertEquals(1, backup.ringsToday().size)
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

    // A Snooze is known from a snapshot under the name of its writer and then comes itself.

    @Test
    fun `the same Snooze under another author does not ring a finished round again`() {
        val phone = TestNode(P, FakeClock(eve)).apply { edit(workAlarm()) }
        phone.runTo(clock("07:05:00"))
        val resume = clock("07:06:00")
        phone.apply(Input.RemoteSnooze(remote(B, "snapshot", clock("07:05:00")), today, 42, 1, resume))
        phone.runTo(clock("07:16:00"))
        phone.apply(Input.RingTimeout(today))
        assertEquals(Phase.TIMED_OUT, phone.phase(today))
        val before = phone.ringsToday()
        val own = Input.RemoteSnooze(remote(O, "snooze", clock("07:05:00")), today, 42, 1, resume)
        assertEquals(ResultCode.APPLIED, phone.apply(own).reply.code)
        assertEquals(O, phone.occurrence(today).snooze?.senderId, "the register still converges")
        assertEquals(before, phone.ringsToday())
        assertEquals(Phase.TIMED_OUT, phone.phase(today))
    }
}
