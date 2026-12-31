package dev.wakemesh.domain.engine

import dev.wakemesh.domain.model.AlarmSpec
import dev.wakemesh.domain.model.AlarmTarget
import dev.wakemesh.domain.model.Authority
import dev.wakemesh.domain.model.DeviceId
import dev.wakemesh.domain.model.Effect
import dev.wakemesh.domain.model.Input
import dev.wakemesh.domain.model.Notice
import dev.wakemesh.domain.model.OccurrenceStamp
import dev.wakemesh.domain.model.Outbound
import dev.wakemesh.domain.model.Phase
import dev.wakemesh.domain.model.Reason
import dev.wakemesh.domain.model.Reply
import dev.wakemesh.domain.model.ResultCode
import java.time.LocalDate
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Revisions, tombstones, skips, author labels and schedule rights (T10, T15 in the pure part). */
class PlanTest {
    private val today = occ("2026-12-31")
    private val sunday = occ("2027-01-03")
    private val node = TestNode(B, FakeClock(at("2026-12-30T22:00:00")))
    private var counter = 0

    private fun origin(sender: DeviceId = P) =
        remote(sender, "m${counter++}", node.clock.utcMs)

    private fun upsert(spec: AlarmSpec, vararg stamps: OccurrenceStamp) =
        node.apply(Input.UpsertAlarm(origin(), spec, stamps.toList()))

    @Test
    fun `only the nearest signal is armed and the next one is armed before the sound`() {
        upsert(workAlarm())
        assertEquals(listOf(at("2026-12-31T07:00:00")), node.timers.values.toList())
        val key = node.timers.keys.single()
        node.executes = false
        node.clock.advanceTo(at("2026-12-31T07:00:00"))
        val effects = node.apply(Input.TimerFired(key)).effects
        val arm = effects.indexOfFirst { it is Effect.ArmTimer && it.plan.key.occurrenceId == sunday }
        val play = effects.indexOfFirst { it is Effect.StartAudio }
        assertTrue(arm in 0 until play)
    }

    @Test
    fun `a newer revision replaces the future plan and an older one is stale`() {
        upsert(workAlarm(42))
        assertEquals(ResultCode.APPLIED, upsert(workAlarm(43, time = "06:30")).reply.code)
        assertEquals(listOf(at("2026-12-31T06:30:00")), node.timers.values.toList())
        assertEquals(Reply(ResultCode.STALE, Reason.OUTDATED), upsert(workAlarm(42)).reply)
        assertEquals(43, node.occurrence(today).planRevision)
    }

    @Test
    fun `equal revision with other content is a conflict that keeps the plan`() {
        upsert(workAlarm(42))
        assertEquals(ResultCode.APPLIED, upsert(workAlarm(42)).reply.code)
        val conflict = upsert(workAlarm(42, time = "09:00"))
        assertEquals(Reply(ResultCode.REJECTED, Reason.REVISION_CONFLICT), conflict.reply)
        assertTrue(conflict.effects.any { it is Effect.RequestSnapshot && it.peer == P })
        assertEquals(at("2026-12-31T07:00:00"), node.trigger(today))
    }

    @Test
    fun `an edit to an earlier time during the ring starts from the next date`() {
        upsert(workAlarm(42))
        node.runTo(at("2026-12-31T07:00:30"))
        upsert(workAlarm(43, time = "06:00"))
        assertEquals(setOf(today), node.playing)
        assertEquals(42, node.occurrence(today).planRevision)
        assertEquals(at("2027-01-03T06:00:00"), node.trigger(sunday))
        node.apply(Input.LocalStop(local("stop"), today))
        assertEquals(listOf(at("2027-01-03T06:00:00")), node.timers.values.toList())
    }

    @Test
    fun `disabling and deleting keep the active occurrence and drop the future`() {
        upsert(workAlarm(42))
        node.runTo(at("2026-12-31T07:00:30"))
        upsert(workAlarm(43).copy(enabled = false))
        assertEquals(setOf(today), node.playing)
        assertTrue(node.timers.isEmpty())
        node.apply(Input.DeleteAlarm(origin(), today.alarmId, 44))
        assertEquals(setOf(today), node.playing)
    }

    @Test
    fun `tombstone blocks old and new plans, also when it arrives first`() {
        assertEquals(ResultCode.APPLIED, node.apply(Input.DeleteAlarm(origin(), today.alarmId, 43)).reply.code)
        assertEquals(ResultCode.STALE, upsert(workAlarm(42)).reply.code)
        assertEquals(ResultCode.STALE, upsert(workAlarm(43)).reply.code)
        assertEquals(Reply(ResultCode.REJECTED, Reason.INVALID_STATE), upsert(workAlarm(44)).reply)
        assertTrue(node.state.occurrences.isEmpty() && node.timers.isEmpty())
    }

    @Test
    fun `skip cancels one date and a newer revision restores it`() {
        upsert(workAlarm(42))
        val skip = Input.SkipOccurrence(origin(), today, 43, true)
        assertEquals(ResultCode.APPLIED, node.apply(skip).reply.code)
        assertEquals(Phase.SKIPPED, node.phase(today))
        assertEquals(listOf(at("2027-01-03T07:00:00")), node.timers.values.toList())
        assertEquals(ResultCode.STALE, node.apply(Input.SkipOccurrence(origin(), today, 42, false)).reply.code)
        node.apply(Input.SkipOccurrence(origin(), today, 44, false))
        assertEquals(Phase.ARMED, node.phase(today))
        node.runTo(at("2026-12-31T07:00:00"))
        assertEquals(setOf(today), node.playing)
    }

    @Test
    fun `skip never silences a started occurrence`() {
        upsert(workAlarm(42))
        node.runTo(at("2026-12-31T07:00:10"))
        val late = node.apply(Input.SkipOccurrence(origin(), today, 43, true)).reply
        assertEquals(Reply(ResultCode.REJECTED, Reason.INVALID_STATE), late)
        assertEquals(setOf(today), node.playing)
    }

    @Test
    fun `skip and a newer plan converge in any order`() {
        val skip = { Input.SkipOccurrence(origin(), today, 43, true) }
        val plan = { Input.UpsertAlarm(origin(), workAlarm(44)) }
        val results = listOf(listOf(skip, plan), listOf(plan, skip)).map { order ->
            val station = TestNode(B, FakeClock(at("2026-12-30T22:00:00")))
            station.apply(Input.UpsertAlarm(origin(), workAlarm(42)))
            order.forEach { station.apply(it()) }
            station.phase(today) to station.timers.values.toList()
        }
        assertEquals(results[0], results[1])
        assertEquals(Phase.ARMED, results[0].first)
    }

    @Test
    fun `the author keeps an existing skip in a full plan`() {
        val phone = TestNode(P, FakeClock(at("2026-12-30T22:00:00")))
        phone.apply(Input.UpsertAlarm(local("1"), workAlarm(42)))
        phone.apply(Input.SkipOccurrence(local("2"), today, 43, true))
        assertEquals(Reason.OUTDATED, phone.apply(Input.UpsertAlarm(local("3"), workAlarm(43))).reply.reason)
        phone.apply(Input.UpsertAlarm(local("4"), workAlarm(44)))
        assertEquals(Phase.SKIPPED, phone.phase(today))
        val message = phone.sent.last { it.message is Outbound.Upsert }.message as Outbound.Upsert
        node.apply(Input.UpsertAlarm(origin(), message.spec, message.stamps))
        assertEquals(Phase.SKIPPED, node.phase(today))
        assertEquals(listOf(at("2027-01-03T07:00:00")), node.timers.values.toList())
    }

    @Test
    fun `author labels win over local tzdata and the difference is reported`() {
        val label = at("2026-12-31T08:00:00")
        upsert(workAlarm(), OccurrenceStamp(LocalDate.parse("2026-12-31"), label))
        assertEquals(label, node.trigger(today))
        assertTrue(node.occurrence(today).tzMismatch)
        assertEquals(at("2027-01-03T07:00:00"), node.occurrence(sunday).baseUtcMs)
        assertEquals(listOf(Notice.TZDATA_MISMATCH), node.notices)
    }

    @Test
    fun `labels that do not belong to the schedule are refused`() {
        val friday = OccurrenceStamp(LocalDate.parse("2027-01-01"), at("2027-01-01T07:00:00"))
        assertEquals(Reason.INVALID_PLAN, upsert(workAlarm(), friday).reply.reason)
        val shifted = OccurrenceStamp(LocalDate.parse("2026-12-31"), at("2027-01-03T07:00:00"))
        assertEquals(Reason.INVALID_PLAN, upsert(workAlarm(), shifted).reply.reason)
        assertTrue(node.timers.isEmpty())
    }

    @Test
    fun `a station extends the horizon itself`() {
        upsert(workAlarm())
        node.runTo(at("2027-02-10T12:00:00"))
        assertEquals(30, node.rings.size)
        assertEquals(listOf(at("2027-02-11T07:00:00")), node.timers.values.toList())
    }

    @Test
    fun `a distant one shot is armed at once and a past one is refused`() {
        val phone = TestNode(P, FakeClock(at("2026-12-30T22:00:00")))
        val oneShot = workAlarm(1, "trip").copy(weekdays = emptySet(), oneShotDate = LocalDate.parse("2027-03-01"))
        phone.apply(Input.UpsertAlarm(local("1"), oneShot))
        assertEquals(listOf(at("2027-03-01T07:00:00")), phone.timers.values.toList())
        val past = workAlarm(1, "past").copy(weekdays = emptySet(), oneShotDate = LocalDate.parse("2026-12-30"))
        assertEquals(Reason.INVALID_PLAN, phone.apply(Input.UpsertAlarm(local("2"), past)).reply.reason)
    }

    @Test
    fun `only the owner writes the shared schedule`() {
        val foreign = Input.UpsertAlarm(origin(O), workAlarm().copy(writerId = O))
        assertEquals(Reason.FORBIDDEN, node.apply(foreign).reply.reason)
        assertEquals(Reason.FORBIDDEN, node.apply(Input.UpsertAlarm(origin(O), workAlarm())).reply.reason)
        val own = Input.UpsertAlarm(local("x"), workAlarm().copy(writerId = B))
        assertEquals(Reason.FORBIDDEN, node.apply(own).reply.reason)
        upsert(workAlarm())
        assertEquals(Reason.FORBIDDEN, node.apply(Input.DeleteAlarm(origin(O), today.alarmId, 50)).reply.reason)
        assertEquals(Reason.FORBIDDEN, node.apply(Input.SkipOccurrence(local("y"), today, 50, true)).reply.reason)
        assertEquals(Phase.ARMED, node.phase(today))
    }

    @Test
    fun `an independent alarm is local and needs an authorized session`() {
        val spec = workAlarm(1, "own").copy(writerId = B, targets = listOf(AlarmTarget(B)))
        val public = Input.UpsertAlarm(local("a", Authority.PUBLIC), spec)
        assertEquals(Reason.FORBIDDEN, node.apply(public).reply.reason)
        assertEquals(ResultCode.APPLIED, node.apply(Input.UpsertAlarm(local("b"), spec)).reply.code)
        assertEquals(1, node.timers.size)
        assertTrue(node.sent.none { it.message is Outbound.Upsert })
        val takeover = Input.DeleteAlarm(origin(P), spec.alarmId, 9)
        assertEquals(Reason.FORBIDDEN, node.apply(takeover).reply.reason)
    }

    @Test
    fun `a removed target cancels its timers`() {
        upsert(workAlarm(42))
        upsert(workAlarm(43).copy(targets = listOf(AlarmTarget(P))))
        assertTrue(node.timers.isEmpty())
        assertNull(node.state.occurrences[today])
    }

    @Test
    fun `an action of the old revision does not touch a date that was moved later before its ring`() {
        upsert(workAlarm(42))
        node.runTo(at("2026-12-31T06:50:00"))
        upsert(workAlarm(43, time = "07:30").copy(movedRevision = 43))
        node.runTo(at("2026-12-31T07:01:00"))
        val snooze = Input.RemoteSnooze(origin(O), today, 42, 1, at("2026-12-31T07:11:00"))
        assertEquals(ResultCode.STALE, node.apply(snooze).reply.code)
        assertEquals(ResultCode.STALE, node.apply(Input.RemoteStop(origin(O), today, 42, 0)).reply.code)
        assertEquals(at("2026-12-31T07:30:00"), node.trigger(today))
        assertEquals(Phase.ARMED, node.phase(today))
    }

    @Test
    fun `stop of the old revision ends a date that was moved earlier`() {
        upsert(workAlarm(42))
        upsert(workAlarm(43, time = "06:50"))
        node.runTo(at("2026-12-31T07:01:00"))
        assertEquals(ResultCode.APPLIED, node.apply(Input.RemoteStop(origin(O), today, 42, 0)).reply.code)
        assertEquals(Phase.DISMISSED, node.phase(today))
    }

    @Test
    fun `only the author decides that a plan was moved`() {
        val phone = TestNode(P, FakeClock(at("2026-12-30T22:00:00")))
        fun moved(message: String, spec: AlarmSpec): Long? {
            phone.apply(Input.UpsertAlarm(local(message), spec))
            return phone.state.alarms.getValue(today.alarmId).spec?.movedRevision
        }
        assertEquals(0L, moved("1", workAlarm(42).copy(movedRevision = 42)))
        assertEquals(43L, moved("2", workAlarm(43, time = "08:00")))
        assertEquals(43L, moved("3", workAlarm(44, time = "07:30")))
        assertEquals(43L, moved("4", workAlarm(44, time = "07:30")), "a repeated plan stays the same")
        assertEquals(45L, moved("5", workAlarm(45, time = "07:30").copy(zoneId = java.time.ZoneId.of("Europe/London"))))
        assertEquals(45L, moved("6", workAlarm(46, time = "07:30")))
    }
}
