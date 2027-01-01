package dev.wakemesh.domain.engine

import dev.wakemesh.domain.model.AlarmSpec
import dev.wakemesh.domain.model.AlarmTarget
import dev.wakemesh.domain.model.DeviceId
import dev.wakemesh.domain.model.Effect
import dev.wakemesh.domain.model.Household
import dev.wakemesh.domain.model.Input
import dev.wakemesh.domain.model.Outbound
import dev.wakemesh.domain.model.Phase
import dev.wakemesh.domain.model.PresenceRule
import dev.wakemesh.domain.model.Reason
import dev.wakemesh.domain.model.Reply
import dev.wakemesh.domain.model.ResultCode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class GroupChangeTest {
    private val today = occ("2026-12-31")
    private val evening = at("2026-12-30T22:00:00")
    private val withoutO = HOUSEHOLD.copy(membershipEpoch = 2, members = setOf(P, B))

    private fun station(): TestNode = TestNode(B, FakeClock(evening)).also {
        it.apply(Input.UpsertAlarm(remote(P, "plan", evening), workAlarm()))
    }

    private fun own() = workAlarm(revision = 1, id = "own", time = "07:30").copy(writerId = B, targets = listOf(AlarmTarget(B)))

    @Test
    fun `the owner takes a removed station out of its alarms and tells the others`() {
        val phone = TestNode(P, FakeClock(evening))
        phone.apply(Input.UpsertAlarm(local("a"), workAlarm()))
        phone.sent.clear()
        assertEquals(ResultCode.APPLIED, phone.apply(Input.UpdateHousehold(withoutO)).reply.code)

        val spec = checkNotNull(phone.state.alarms.getValue(workAlarm().alarmId).spec)
        assertEquals(listOf(P, B), spec.targets.map { it.deviceId })
        assertEquals(43, spec.revision)
        val plan = phone.sent.single { it.message is Outbound.Upsert }
        assertTrue(B in plan.recipients)
        phone.runTo(at("2026-12-31T07:00:00"))
        assertEquals(setOf(today), phone.playing)
    }

    @Test
    fun `an alarm that only the removed station would ring for rings on the phone at the same time`() {
        val phone = TestNode(P, FakeClock(evening))
        phone.apply(Input.UpsertAlarm(local("a"), workAlarm().copy(targets = listOf(AlarmTarget(O, 300)))))
        phone.apply(Input.UpdateHousehold(withoutO))
        phone.runTo(at("2026-12-31T07:04:59"))
        assertTrue(phone.playing.isEmpty())
        phone.runTo(at("2026-12-31T07:05:00"))
        assertEquals(setOf(today), phone.playing)
    }

    /** The phone at [time] of the day of the ring, with an alarm for [targets] only. */
    private fun phoneAt(time: String, vararg targets: AlarmTarget, spec: AlarmSpec = workAlarm()): TestNode =
        TestNode(P, FakeClock(evening)).also {
            it.apply(Input.UpsertAlarm(local("a"), spec.copy(targets = targets.toList())))
            it.runTo(at("2026-12-31T$time"))
        }

    @Test
    fun `a ring still ahead of a date that has started passes to the phone`() {
        val oneShot = workAlarm().copy(weekdays = emptySet(), oneShotDate = today.date)
        for (spec in listOf(workAlarm(), oneShot)) {
            val phone = phoneAt("07:02:00", AlarmTarget(O, 300), spec = spec)
            assertEquals(Phase.OBSERVED, phone.phase(today))
            phone.apply(Input.UpdateHousehold(withoutO))
            phone.runTo(at("2026-12-31T07:04:59"))
            assertTrue(phone.playing.isEmpty())
            phone.runTo(at("2026-12-31T07:05:00"))
            assertEquals(setOf(today), phone.playing)
        }
    }

    @Test
    fun `a station that is already removed does not stand in for the next one`() {
        for (first in listOf(O, B)) {
            val phone = phoneAt("07:02:00", AlarmTarget(B, 300), AlarmTarget(O, 300))
            phone.apply(Input.UpdateHousehold(HOUSEHOLD.copy(membershipEpoch = 2, members = HOUSEHOLD.members - first)))
            assertEquals(Phase.OBSERVED, phone.phase(today))
            phone.apply(Input.UpdateHousehold(HOUSEHOLD.copy(membershipEpoch = 3, members = setOf(P))))
            phone.runTo(at("2026-12-31T07:05:00"))
            assertEquals(listOf(today to at("2026-12-31T07:05:00")), phone.rings)
        }
    }

    @Test
    fun `a station that is removed and paired again does not stand in for the next one`() {
        val phone = phoneAt("07:02:00", AlarmTarget(B, 300), AlarmTarget(O, 300))
        phone.apply(Input.UpdateHousehold(withoutO))
        phone.apply(Input.UpdateHousehold(HOUSEHOLD.copy(membershipEpoch = 3)))
        phone.apply(Input.UpdateHousehold(HOUSEHOLD.copy(membershipEpoch = 4, members = setOf(P, O))))
        phone.runTo(at("2026-12-31T07:05:00"))
        assertEquals(setOf(today), phone.playing)
    }

    @Test
    fun `a snoozed ring of the removed station passes to the phone`() {
        val phone = phoneAt("07:01:00", AlarmTarget(O))
        val snooze = Input.RemoteSnooze(remote(O, "snooze", phone.clock.utcMs), today, 42, 1, at("2026-12-31T07:11:00"))
        assertEquals(ResultCode.APPLIED, phone.apply(snooze).reply.code)
        phone.runTo(at("2026-12-31T07:03:00"))
        phone.apply(Input.UpdateHousehold(withoutO))
        assertEquals(Phase.SNOOZED, phone.phase(today))
        phone.runTo(at("2026-12-31T07:10:59"))
        assertTrue(phone.playing.isEmpty())
        phone.runTo(at("2026-12-31T07:11:00"))
        assertEquals(setOf(today), phone.playing)
    }

    @Test
    fun `a ring snoozed on a delayed station keeps its time when it passes to the phone`() {
        val phone = phoneAt("07:05:00", AlarmTarget(O, 300))
        val snooze = Input.RemoteSnooze(remote(O, "snooze", phone.clock.utcMs), today, 42, 1, at("2026-12-31T07:15:00"), 300)
        assertEquals(ResultCode.APPLIED, phone.apply(snooze).reply.code)
        phone.apply(Input.UpdateHousehold(withoutO))
        assertEquals(listOf(at("2026-12-31T07:15:00")), phone.timersOf(today))
    }

    @Test
    fun `a removal long after the ring neither rings nor reports a missed alarm`() {
        val phone = phoneAt("07:10:01", AlarmTarget(O))
        phone.apply(Input.UpdateHousehold(withoutO))
        assertEquals(Phase.OBSERVED, phone.phase(today))
        assertTrue(phone.notices.isEmpty() && phone.playing.isEmpty())
    }

    @Test
    fun `a stopped alarm does not come back with the removal`() {
        val phone = phoneAt("07:01:00", AlarmTarget(O))
        phone.apply(Input.LocalStop(local("stop"), today))
        phone.apply(Input.UpdateHousehold(withoutO))
        phone.runTo(at("2026-12-31T09:00:00"))
        assertTrue(phone.rings.isEmpty())
    }

    @Test
    fun `a target silent by presence does not stand in for the removed one`() {
        val away = AlarmTarget(P, presence = PresenceRule.AWAY_ONLY)
        fun specAfter(vararg targets: AlarmTarget) =
            phoneAt("06:00:00", *targets).also { it.apply(Input.UpdateHousehold(withoutO)) }
                .state.alarms.getValue(workAlarm().alarmId).spec?.targets
        assertEquals(listOf(AlarmTarget(P)), specAfter(away, AlarmTarget(O, 300)))
        assertEquals(listOf(away), specAfter(away, AlarmTarget(O, presence = PresenceRule.AWAY_ONLY)))
        assertEquals(listOf(away, AlarmTarget(B)), specAfter(away, AlarmTarget(B), AlarmTarget(O)))
    }

    @Test
    fun `a phone already silenced by presence rings instead of the removed station`() {
        val phone = TestNode(P, FakeClock(evening))
        val targets = listOf(AlarmTarget(P, presence = PresenceRule.AWAY_ONLY), AlarmTarget(O, 300))
        phone.apply(Input.UpsertAlarm(local("a"), workAlarm().copy(targets = targets)))
        phone.runTo(at("2026-12-31T06:59:00"))
        phone.apply(Input.LocalHomeContact(phone.clock.utcMs, at("2026-12-31T08:00:00")))
        phone.runTo(at("2026-12-31T07:02:00"))
        assertEquals(Phase.SUPPRESSED, phone.phase(today))
        phone.apply(Input.UpdateHousehold(withoutO))
        phone.runTo(at("2026-12-31T07:05:00"))
        assertEquals(listOf(today to at("2026-12-31T07:05:00")), phone.rings)
    }

    @Test
    fun `the revision after a skip is newer than the skip and keeps it`() {
        val phone = phoneAt("06:00:00", AlarmTarget(O))
        phone.apply(Input.SkipOccurrence(local("skip"), today, 43, true))
        phone.apply(Input.UpdateHousehold(withoutO))
        val spec = checkNotNull(phone.state.alarms.getValue(workAlarm().alarmId).spec)
        assertEquals(44, spec.revision)
        assertEquals(listOf(AlarmTarget(P)), spec.targets)
        phone.runTo(at("2027-01-03T07:00:00"))
        assertEquals(listOf(occ("2027-01-03")), phone.rings.map { it.first })
    }

    @Test
    fun `a removal during the ring neither stops nor repeats it`() {
        val phone = TestNode(P, FakeClock(evening))
        phone.apply(Input.UpsertAlarm(local("a"), workAlarm()))
        phone.runTo(at("2026-12-31T07:01:00"))
        phone.apply(Input.UpdateHousehold(withoutO))
        assertEquals(setOf(today), phone.playing)
        assertEquals(1, phone.rings.size)
        phone.apply(Input.LocalStop(local("stop"), today))
        phone.runTo(at("2026-12-31T09:00:00"))
        assertEquals(1, phone.rings.size)
    }

    @Test
    fun `other nodes do not edit the plan of the owner`() {
        val station = station()
        station.apply(Input.UpdateHousehold(withoutO))
        assertEquals(workAlarm(), station.state.alarms.getValue(workAlarm().alarmId).spec)
    }

    @Test
    fun `a removed station falls silent, forgets the plans of the phone and keeps its own`() {
        val station = station()
        station.apply(Input.UpsertAlarm(local("own"), own()))
        station.runTo(at("2026-12-31T07:01:00"))
        assertEquals(setOf(today), station.playing)
        assertEquals(ResultCode.APPLIED, station.apply(Input.LeaveGroup).reply.code)

        assertTrue(station.playing.isEmpty())
        assertEquals(setOf(own().alarmId), station.state.alarms.keys)
        assertTrue(station.timers.keys.all { it.occurrenceId.alarmId == own().alarmId })
        assertEquals(Household(B, 1, setOf(B)), station.state.household)
        station.runTo(at("2027-01-03T08:00:00"))
        assertEquals(own().alarmId, station.rings.last().first.alarmId)
        assertEquals(1, station.rings.count { it.first.alarmId == workAlarm().alarmId })
    }

    @Test
    fun `a station that is paired again accepts the very same plan and rings`() {
        val station = station()
        station.apply(Input.LeaveGroup)
        assertNull(station.state.alarms[workAlarm().alarmId])

        station.apply(Input.UpdateHousehold(HOUSEHOLD.copy(membershipEpoch = 3)))
        // Even the same message is not a copy now.
        val again = Input.UpsertAlarm(remote(P, "plan", station.clock.utcMs, epoch = 3), workAlarm())
        assertEquals(Reply(ResultCode.APPLIED), station.apply(again).reply)
        station.runTo(at("2026-12-31T07:00:00"))
        assertEquals(setOf(today), station.playing)
        assertEquals(Phase.RINGING, station.phase(today))
    }

    @Test
    fun `messages to the former group do not survive, and the owner cannot leave`() {
        val station = TestNode(B, FakeClock(evening)).also { it.executes = false }
        station.apply(Input.UpsertAlarm(remote(P, "plan", evening), workAlarm()))
        station.clock.advanceTo(at("2026-12-31T07:00:00"))
        station.apply(Input.LocalStop(local("stop"), today))
        station.apply(Input.LeaveGroup)
        assertTrue(station.state.pendingEffects.values.none { it is Effect.Broadcast })

        val phone = TestNode(P, FakeClock(evening), Household(P, 1, setOf(P, DeviceId("X"))))
        assertEquals(Reply(ResultCode.REJECTED, Reason.INVALID_STATE), phone.apply(Input.LeaveGroup).reply)
    }
}
