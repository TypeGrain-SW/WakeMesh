package dev.wakemesh.domain.engine

import dev.wakemesh.domain.model.AlarmSpec
import dev.wakemesh.domain.model.AlarmTarget
import dev.wakemesh.domain.model.ArmFailure
import dev.wakemesh.domain.model.ArmResult
import dev.wakemesh.domain.model.DeviceId
import dev.wakemesh.domain.model.Effect
import dev.wakemesh.domain.model.EffectResult
import dev.wakemesh.domain.model.Household
import dev.wakemesh.domain.model.Input
import dev.wakemesh.domain.model.MessageId
import dev.wakemesh.domain.model.OccurrenceId
import dev.wakemesh.domain.model.OccurrenceStamp
import dev.wakemesh.domain.model.Outbound
import dev.wakemesh.domain.model.Phase
import dev.wakemesh.domain.model.PresenceReport
import dev.wakemesh.domain.model.PresenceSource
import dev.wakemesh.domain.model.PresenceStatus
import dev.wakemesh.domain.model.Reason
import dev.wakemesh.domain.model.ReconcileReason
import dev.wakemesh.domain.model.Reply
import dev.wakemesh.domain.model.ResultCode
import dev.wakemesh.domain.model.TimeSample
import java.time.DayOfWeek
import java.time.LocalDate
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Defects found by the independent review of A03, and the rules that guard their fixes. */
class ReviewRegressionTest {
    private val eve = "2026-12-30T22:00:00"
    private val today = occ("2026-12-31")
    private val sevenToday = at("2026-12-31T07:00:00")

    private fun node(id: DeviceId, time: String = eve, household: Household = HOUSEHOLD) =
        TestNode(id, FakeClock(at(time)), household)

    private fun TestNode.plan(
        spec: AlarmSpec = workAlarm(),
        stamps: List<OccurrenceStamp> = emptyList(),
        message: String = "plan-${spec.revision}",
        sentUtcMs: Long = clock.utcMs,
    ): Reply {
        val origin = if (id == P) local(message) else remote(P, message, sentUtcMs)
        return apply(Input.UpsertAlarm(origin, spec, stamps)).reply
    }

    private fun TestNode.setTime(time: String) {
        clock.setWallTime(at(time))
        apply(Input.Reconcile(ReconcileReason.TIME_SET))
    }

    private fun TestNode.lastUpsert() = sent.map { it.message }.filterIsInstance<Outbound.Upsert>().last()

    private fun oneShot(revision: Long, date: String, time: String) =
        workAlarm(revision, time = time).copy(weekdays = emptySet(), oneShotDate = LocalDate.parse(date))

    @Test
    fun `an alarm created under a fast clock covers the real next date`() {
        val phone = node(P, "2027-01-03T22:00:00")
        phone.plan()
        val upsert = phone.lastUpsert()
        val station = node(B)
        station.plan(upsert.spec, upsert.stamps, sentUtcMs = phone.clock.utcMs)
        phone.setTime(eve)
        listOf(phone, station).forEach {
            it.runTo(at("2026-12-31T12:00:00"))
            assertEquals(listOf(today to sevenToday), it.rings)
        }
    }

    @Test
    fun `a one-shot alarm that has rung cannot be moved later the same day`() {
        val phone = node(P)
        phone.plan(oneShot(42, "2026-12-31", "07:00"))
        phone.runTo(sevenToday)
        phone.apply(Input.LocalStop(local("stop"), today))
        phone.runTo(at("2026-12-31T07:30:00"))
        assertEquals(ResultCode.REJECTED, phone.plan(oneShot(43, "2026-12-31", "09:00")).code)
    }

    @Test
    fun `an edit after Stop does not ring today on a new target`() {
        val kitchen = DeviceId("C")
        val household = HOUSEHOLD.copy(members = HOUSEHOLD.members + kitchen)
        val phone = node(P, household = household)
        phone.plan()
        phone.runTo(sevenToday)
        phone.apply(Input.LocalStop(local("stop"), today))
        phone.plan(workAlarm(43, time = "09:00").let { it.copy(targets = it.targets + AlarmTarget(kitchen)) })
        val upsert = phone.lastUpsert()
        val added = node(kitchen, "2026-12-31T07:01:00", household)
        added.plan(upsert.spec, upsert.stamps)
        added.runTo(at("2027-01-03T10:00:00"))
        assertEquals(listOf(occ("2027-01-03") to at("2027-01-03T09:00:00")), added.rings)
    }

    @Test
    fun `a false ring ends with the clock correction and the real one stays`() {
        val station = node(B)
        station.plan()
        station.setTime("2026-12-31T07:01:00")
        assertTrue(today in station.playing)
        station.setTime("2026-12-30T22:01:00")
        assertFalse(today in station.playing)
        station.apply(Input.LocalStop(local("stop"), today))
        station.runTo(at("2026-12-31T08:00:00"))
        assertEquals(sevenToday, station.rings.last().second)
        assertTrue(today in station.playing)
    }

    @Test
    fun `a Stop that overtook the new plan is applied on retry`() {
        val station = node(B)
        station.plan()
        station.runTo(at("2026-12-31T06:01:00"))
        val stop = Input.RemoteStop(remote(P, "stop", station.clock.utcMs), today, 43, 0)
        assertEquals(Reply(ResultCode.FAILED, Reason.UNKNOWN_PLAN), station.apply(stop).reply)
        station.plan(workAlarm(43, time = "06:00"), sentUtcMs = at(eve))
        assertEquals(ResultCode.APPLIED, station.apply(stop).reply.code)
        assertFalse(today in station.playing)
    }

    @Test
    fun `a target added by an edit may stop the ringing occurrence`() {
        val station = node(B)
        station.plan(workAlarm().copy(targets = listOf(AlarmTarget(P), AlarmTarget(B))))
        station.runTo(at("2026-12-31T07:01:00"))
        val stop = Input.RemoteStop(remote(O, "stop", station.clock.utcMs), today, 43, 0)
        assertEquals(ResultCode.FAILED, station.apply(stop).reply.code)
        station.plan(workAlarm(43), sentUtcMs = at(eve))
        assertEquals(ResultCode.APPLIED, station.apply(stop).reply.code)
        assertFalse(today in station.playing)
    }

    @Test
    fun `an action of a newer known revision reaches an occurrence that kept the old one`() {
        val station = node(B)
        station.plan()
        station.runTo(sevenToday)
        station.plan(workAlarm(43, time = "08:00"), sentUtcMs = at("2026-12-31T06:59:00"))
        val stop = Input.RemoteStop(remote(P, "stop", station.clock.utcMs), today, 43, 0)
        assertEquals(ResultCode.APPLIED, station.apply(stop).reply.code)
        assertFalse(today in station.playing)
    }

    @Test
    fun `a Skip that overtook the plan with its date is applied on retry`() {
        val station = node(B)
        station.plan()
        val friday = occ("2027-01-01")
        val skip = Input.SkipOccurrence(remote(P, "skip", station.clock.utcMs), friday, 44, true)
        assertEquals(Reply(ResultCode.FAILED, Reason.UNKNOWN_PLAN), station.apply(skip).reply)
        station.plan(workAlarm(43).copy(weekdays = WORKDAYS + DayOfWeek.FRIDAY))
        assertEquals(ResultCode.APPLIED, station.apply(skip).reply.code)
        station.runTo(at("2027-01-01T08:00:00"))
        assertTrue(station.rings.none { it.first == friday })
    }

    @Test
    fun `a skip beyond the horizon survives an edit on every node`() {
        val phone = node(P)
        phone.plan()
        val far = occ("2027-01-20")
        phone.apply(Input.SkipOccurrence(local("skip"), far, 43, true))
        phone.plan(workAlarm(44).copy(privateLabel = "x"))
        val upsert = phone.lastUpsert()
        val station = node(B)
        station.plan(upsert.spec, upsert.stamps)
        listOf(phone, station).forEach { node ->
            node.runTo(at("2027-01-21T12:00:00"))
            assertTrue(node.rings.none { it.first == far })
            assertTrue(node.rings.any { it.first == occ("2027-01-21") })
        }
    }

    @Test
    fun `a skip survives switching the alarm or its weekday off and on`() {
        val steps = listOf(
            workAlarm(44).copy(enabled = false),
            workAlarm(44).copy(weekdays = setOf(DayOfWeek.SUNDAY)),
        )
        for (step in steps) {
            val phone = node(P)
            phone.plan()
            phone.apply(Input.SkipOccurrence(local("skip"), today, 43, true))
            phone.plan(step)
            phone.plan(workAlarm(45))
            assertTrue(phone.lastUpsert().stamps.single { it.date == today.date }.skipped)
            phone.runTo(at("2026-12-31T12:00:00"))
            assertEquals(0, phone.rings.size)
        }
    }

    @Test
    fun `a duplicate of a refusal is not a confirmation`() {
        val confirmed = mapOf(null to false, ResultCode.REJECTED to false, ResultCode.APPLIED to true)
        for ((original, expected) in confirmed) {
            val phone = node(P)
            phone.plan()
            phone.runTo(sevenToday)
            phone.apply(Input.LocalStop(local("stop"), today))
            val origin = remote(B, "ack", phone.clock.utcMs)
            phone.apply(Input.PeerAck(origin, MessageId("stop"), ResultCode.DUPLICATE, original))
            assertEquals(expected, B !in phone.occurrence(today).delivery!!.unconfirmed, "original $original")
        }
    }

    @Test
    fun `a late scheduler answer cannot confirm a recreated occurrence`() {
        val phone = node(P)
        val id = occ("2027-01-28")
        val first = phone.apply(Input.UpsertAlarm(local("plan"), oneShot(42, "2027-01-28", "07:00")))
        val arm = first.effects.filterIsInstance<Effect.ArmTimer>().single()
        phone.apply(Input.SkipOccurrence(local("skip"), id, 43, true))
        phone.executes = false
        phone.apply(Input.SkipOccurrence(local("unskip"), id, 44, false))
        val armed = EffectResult.Arm(ArmResult.Armed(arm.plan.triggerUtcMs))
        val reply = phone.apply(Input.EffectCompleted(arm.id, arm.version, armed)).reply
        assertEquals(ResultCode.STALE, reply.code)
        assertEquals(Phase.PENDING_ARM, phone.phase(id))
    }

    @Test
    fun `a repeated plan applies a skip whose message was lost`() {
        val station = node(B)
        station.plan()
        station.plan(workAlarm(), listOf(OccurrenceStamp(today.date, sevenToday, skipped = true)), "resync")
        station.runTo(at("2026-12-31T08:00:00"))
        assertEquals(0, station.rings.size)
    }

    @Test
    fun `a repeated plan does not restore a cancelled skip`() {
        val station = node(B)
        station.plan()
        station.apply(Input.SkipOccurrence(remote(P, "unskip", station.clock.utcMs), today, 44, false))
        station.plan(workAlarm(), listOf(OccurrenceStamp(today.date, sevenToday, skipped = true)), "resync")
        station.runTo(sevenToday)
        assertEquals(1, station.rings.size)
    }

    private fun mark(id: OccurrenceId, skipped: Boolean, revision: Long?) =
        listOf(OccurrenceStamp(id.date, at("${id.date}T07:00:00"), skipped, revision))

    private fun TestNode.skipToday(revision: Long, skip: Boolean): Reply =
        apply(Input.SkipOccurrence(remote(P, "skip-$revision", clock.utcMs), today, revision, skip)).reply

    @Test
    fun `a repeated plan cancels a skip whose cancellation was lost`() {
        val station = node(B)
        station.plan()
        assertEquals(ResultCode.APPLIED, station.skipToday(43, true).code)
        assertEquals(ResultCode.APPLIED, station.plan(workAlarm(), mark(today, false, 44), "resync").code)
        station.runTo(sevenToday)
        assertEquals(listOf(today to sevenToday), station.rings)
    }

    @Test
    fun `a late Skip older than the mark of the plan is stale`() {
        val station = node(B)
        station.plan(workAlarm(), mark(today, false, 44))
        assertEquals(ResultCode.STALE, station.skipToday(43, true).code)
        station.runTo(sevenToday)
        assertEquals(1, station.rings.size)
    }

    @Test
    fun `a label without a skip revision does not cancel a skip`() {
        val station = node(B)
        station.plan()
        station.skipToday(43, true)
        station.plan(workAlarm(), mark(today, false, null), "resync")
        station.runTo(sevenToday)
        assertEquals(0, station.rings.size)
    }

    @Test
    fun `the larger skip revision wins in any order of repeated plans`() {
        for (order in listOf(listOf(43L, 44L), listOf(44L, 43L))) {
            val station = node(B)
            station.plan()
            order.forEach { station.plan(workAlarm(), mark(today, it == 43L, it), "resync-$it") }
            station.runTo(sevenToday)
            assertEquals(1, station.rings.size, "$order")
        }
    }

    @Test
    fun `one skip revision with two values is a conflict`() {
        val station = node(B)
        station.plan()
        station.skipToday(43, true)
        val reply = station.plan(workAlarm(), mark(today, false, 43), "resync")
        assertEquals(Reply(ResultCode.REJECTED, Reason.REVISION_CONFLICT), reply)
    }

    @Test
    fun `the author repeats a plan with the revisions of cancelled skips`() {
        val far = occ("2027-01-20")
        val phone = node(P)
        phone.plan()
        val station = node(B)
        phone.lastUpsert().let { station.plan(it.spec, it.stamps) }
        listOf(today to 43L, far to 44L).forEach { (id, revision) ->
            phone.apply(Input.SkipOccurrence(local("skip-$revision"), id, revision, true))
            station.apply(Input.SkipOccurrence(remote(P, "skip-$revision", station.clock.utcMs), id, revision, true))
        }
        // Both cancellations are lost on the way to the station.
        listOf(today to 45L, far to 46L).forEach { (id, revision) ->
            phone.apply(Input.SkipOccurrence(local("unskip-$revision"), id, revision, false))
        }
        phone.plan(message = "resync")
        phone.lastUpsert().let { station.plan(it.spec, it.stamps, "resync") }
        station.runTo(at("2027-01-20T08:00:00"))
        assertTrue(station.rings.map { it.first }.containsAll(listOf(today, far)))
    }

    @Test
    fun `a Skip received under a fast clock is applied after the correction`() {
        val station = node(B)
        station.plan()
        station.setTime("2026-12-31T12:00:00")
        val skip = Input.SkipOccurrence(remote(P, "skip", at("2026-12-30T22:00:30")), today, 43, true)
        assertEquals(Reply(ResultCode.FAILED, Reason.CLOCK_SKEW), station.apply(skip).reply)
        station.setTime("2026-12-30T22:01:00")
        assertEquals(ResultCode.APPLIED, station.apply(skip).reply.code)
        station.runTo(at("2026-12-31T12:00:00"))
        assertEquals(0, station.rings.size)
    }

    @Test
    fun `a Stop of a false ring on another node never silences the real one`() {
        val phone = node(P)
        phone.plan()
        phone.setTime("2026-12-31T07:01:00")
        phone.apply(Input.LocalStop(local("stop"), today))
        val station = node(B)
        station.plan()
        val stop = Input.RemoteStop(remote(P, "stop", phone.clock.utcMs), today, 42, 0)
        assertEquals(Reply(ResultCode.REJECTED, Reason.INVALID_STATE), station.apply(stop).reply)
        station.runTo(at("2026-12-31T06:59:56"))
        assertEquals(ResultCode.DUPLICATE, station.apply(stop).reply.code)
        station.runTo(sevenToday)
        assertEquals(1, station.rings.size)
    }

    @Test
    fun `an edit after a false ring keeps today on the stations`() {
        val phone = node(P)
        phone.plan()
        val station = node(B)
        phone.lastUpsert().let { station.plan(it.spec, it.stamps) }
        phone.setTime("2026-12-31T07:01:00")
        phone.apply(Input.LocalStop(local("stop"), today))
        phone.setTime("2026-12-30T22:02:00")
        phone.plan(workAlarm(43).copy(privateLabel = "x"))
        station.clock.advanceTo(phone.clock.utcMs)
        phone.lastUpsert().let { station.plan(it.spec, it.stamps) }
        station.runTo(sevenToday)
        assertEquals(1, station.rings.size)
    }

    @Test
    fun `an edit that arrives before the clock change event keeps today`() {
        val phone = node(P)
        phone.plan()
        phone.setTime("2026-12-31T12:00:00")
        phone.clock.setWallTime(at("2026-12-30T22:02:00"))
        phone.plan(workAlarm(43).copy(privateLabel = "x"))
        phone.apply(Input.Reconcile(ReconcileReason.TIME_SET))
        phone.runTo(sevenToday)
        assertEquals(1, phone.rings.size)
    }

    @Test
    fun `a ring goes on after a reboot that lost the time`() {
        val station = node(B)
        station.plan()
        station.runTo(at("2026-12-31T07:01:00"))
        station.reboot()
        station.setTime("2020-01-01T00:00:00")
        assertTrue(today in station.playing)
        station.setTime("2026-12-31T07:09:00")
        assertTrue(today in station.playing)
    }

    @Test
    fun `a known target stops the ring even if its newer plan has not arrived`() {
        val station = node(B)
        station.plan()
        station.runTo(at("2026-12-31T07:01:00"))
        val stop = Input.RemoteStop(remote(O, "stop", station.clock.utcMs), today, 43, 0)
        assertEquals(ResultCode.APPLIED, station.apply(stop).reply.code)
        assertFalse(today in station.playing)
    }

    @Test
    fun `an edit under a fast clock still carries the skip of a real future date`() {
        val phone = node(P)
        phone.plan()
        phone.apply(Input.SkipOccurrence(local("skip"), today, 43, true))
        phone.setTime("2027-01-02T12:00:00")
        phone.plan(workAlarm(44).copy(privateLabel = "x"))
        val upsert = phone.lastUpsert()
        val station = node(B)
        station.plan(upsert.spec, upsert.stamps, sentUtcMs = phone.clock.utcMs)
        phone.setTime("2026-12-30T22:05:00")
        listOf(phone, station).forEach {
            it.runTo(at("2027-01-03T08:00:00"))
            assertEquals(listOf(occ("2027-01-03")), it.rings.map { ring -> ring.first })
        }
    }

    @Test
    fun `a small clock difference does not return a stopped date to a new target`() {
        val kitchen = DeviceId("C")
        val household = HOUSEHOLD.copy(members = HOUSEHOLD.members + kitchen)
        val phone = node(P, household = household)
        phone.plan()
        phone.runTo(at("2026-12-31T07:01:00"))
        phone.apply(Input.LocalStop(local("stop"), today))
        phone.plan(workAlarm(43, time = "09:00").let { it.copy(targets = it.targets + AlarmTarget(kitchen)) })
        val upsert = phone.lastUpsert()
        val added = node(kitchen, "2026-12-31T07:00:50", household)
        added.plan(upsert.spec, upsert.stamps, sentUtcMs = phone.clock.utcMs)
        added.runTo(at("2026-12-31T10:00:00"))
        assertEquals(0, added.rings.size)
    }

    @Test
    fun `a periodic check under a fast clock does not forget a skip`() {
        val station = node(B)
        station.plan()
        station.apply(Input.SkipOccurrence(remote(P, "skip", station.clock.utcMs), today, 43, true))
        station.setTime("2027-02-15T12:00:00")
        station.apply(Input.Reconcile(ReconcileReason.PERIODIC))
        station.setTime(eve)
        station.runTo(at("2026-12-31T12:00:00"))
        assertEquals(0, station.rings.size)
    }

    @Test
    fun `skips beyond the limit are refused and the accepted ones survive an edit`() {
        val daily = workAlarm().copy(weekdays = DayOfWeek.entries.toSet())
        val phone = node(P)
        phone.plan(daily)
        val dates = (20L..40L).map { today.date.plusDays(it) }
        var revision = 42L
        val accepted = dates.filter { date ->
            val skip = Input.SkipOccurrence(local("skip-$date"), today.copy(date = date), ++revision, true)
            phone.apply(skip).reply.also { if (it.code != ResultCode.APPLIED) assertEquals(Reason.SKIP_LIMIT, it.reason) }
                .code == ResultCode.APPLIED
        }
        assertEquals(Limits.MAX_FUTURE_SKIPS, accepted.size)
        phone.plan(daily.copy(revision = ++revision, privateLabel = "x"))
        val stamps = phone.lastUpsert().stamps
        assertTrue(stamps.size <= Limits.MAX_STAMPS)
        assertEquals(accepted, stamps.filter { it.skipped }.map { it.date })
    }

    @Test
    fun `the order of restored maps does not change the effects`() {
        val station = node(B)
        station.plan(workAlarm(id = "a"))
        station.plan(workAlarm(id = "b"), message = "second")
        fun <K, V> Map<K, V>.reversed() = entries.reversed().associate { it.key to it.value }
        val state = station.state
        val restored = state.copy(alarms = state.alarms.reversed(), occurrences = state.occurrences.reversed())
        val now = TimeSample(sevenToday, 0, "other")
        val input = Input.Reconcile(ReconcileReason.BOOT)
        val expected = WakeEngine().reduce(state, input, now)
        val actual = WakeEngine().reduce(restored, input, now)
        assertEquals(expected.state, actual.state)
        assertEquals(expected.effects, actual.effects)
    }

    @Test
    fun `a clock jump over a running snooze rings instead of missing it`() {
        val station = node(B)
        station.plan()
        station.runTo(sevenToday)
        station.apply(Input.LocalSnooze(local("snooze"), today))
        station.clock.advanceTo(at("2026-12-31T07:01:00"))
        station.setTime("2026-12-31T07:25:00")
        assertTrue(today in station.playing)
        assertEquals(2, station.rings.size)
    }

    @Test
    fun `a jump of a month and back does not forget a Stop`() {
        val station = node(B)
        station.plan()
        station.runTo(sevenToday)
        station.apply(Input.LocalStop(local("stop"), today))
        station.setTime("2027-02-15T12:00:00")
        station.setTime("2026-12-31T07:02:00")
        assertEquals(Phase.DISMISSED, station.phase(today))
        assertEquals(1, station.rings.size)
    }

    @Test
    fun `a signal refused by the scheduler starts on any input after its time`() {
        val station = node(B)
        station.plan()
        station.armFailure = ArmFailure.SCHEDULER_ERROR
        station.apply(Input.Reconcile(ReconcileReason.PERIODIC))
        assertEquals(Phase.DEGRADED, station.phase(today))
        station.clock.advanceTo(at("2026-12-31T07:01:00"))
        station.apply(Input.LocalHomeContact(station.clock.utcMs, station.clock.utcMs + 1000))
        assertEquals(1, station.rings.size)
    }

    @Test
    fun `an automatic Away from a fast clock does not outlive the correction`() {
        val phone = node(P, "2027-01-03T22:00:00")
        val sent = phone.clock.utcMs
        val away = PresenceReport(PresenceStatus.AWAY_CONFIRMED, sent, sent + Limits.AUTO_PRESENCE_MS)
        phone.apply(Input.PresenceUpdate(local("away"), 1, PresenceSource.AUTOMATIC, away))
        phone.setTime(eve)
        assertEquals(PresenceStatus.UNKNOWN, PresenceEvaluator.evaluate(phone.state.presence, sevenToday))
    }
}
