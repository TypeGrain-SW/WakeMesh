package dev.wakemesh.domain.engine

import dev.wakemesh.domain.model.Authority
import dev.wakemesh.domain.model.DeviceId
import dev.wakemesh.domain.model.Household
import dev.wakemesh.domain.model.Input
import dev.wakemesh.domain.model.Notice
import dev.wakemesh.domain.model.Outbound
import dev.wakemesh.domain.model.Phase
import dev.wakemesh.domain.model.Reason
import dev.wakemesh.domain.model.Reply
import dev.wakemesh.domain.model.ResultCode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Stop, Snooze, their conflicts (T05) and rights. */
class ActionTest {
    private val today = occ("2026-12-31")
    private val node = TestNode(O, FakeClock(at("2026-12-30T22:00:00")))

    private fun plan(target: TestNode = node, vararg ids: String = arrayOf("morning-work")) = ids.forEach {
        target.apply(Input.UpsertAlarm(remote(P, "plan-$it", target.clock.utcMs), workAlarm(id = it)))
    }

    private fun stop(sender: DeviceId, message: String, id: String = "2026-12-31", epoch: Long = 1) =
        node.apply(Input.RemoteStop(remote(sender, message, node.clock.utcMs, epoch), occ(id), 42, 0)).reply

    private fun snooze(sender: DeviceId, message: String, round: Int, resume: String): Reply {
        val origin = remote(sender, message, node.clock.utcMs)
        return node.apply(Input.RemoteSnooze(origin, today, 42, round, at("2026-12-31T$resume"))).reply
    }

    @Test
    fun `stop wins over a snooze in both delivery orders`() {
        for (stopFirst in listOf(true, false)) {
            val station = TestNode(O, FakeClock(at("2026-12-30T22:00:00")))
            plan(station)
            station.runTo(at("2026-12-31T07:01:00"))
            val stop = Input.RemoteStop(remote(B, "stop", station.clock.utcMs), today, 42, 0)
            val snooze = Input.RemoteSnooze(
                remote(P, "snooze", station.clock.utcMs), today, 42, 3, at("2026-12-31T07:11:00"),
            )
            (if (stopFirst) listOf(stop, snooze) else listOf(snooze, stop)).forEach(station::apply)
            assertEquals(Phase.DISMISSED, station.phase(today))
            assertTrue(station.timersOf(today).isEmpty())
            station.runTo(at("2026-12-31T12:00:00"))
            assertTrue(station.rings.isEmpty())
        }
    }

    @Test
    fun `stop reaches O before its own ring and spares other dates and alarms`() {
        plan(node, "morning-work", "second")
        node.runTo(at("2026-12-31T07:06:00"))
        assertEquals(2, node.playing.size)
        assertEquals(ResultCode.APPLIED, stop(B, "s1").code)
        assertEquals(setOf(occ("2026-12-31", "second")), node.playing)
        assertEquals(Phase.ARMED, node.phase(occ("2027-01-03")))
        assertEquals(Phase.ARMED, node.phase(occ("2027-01-03", "second")))
    }

    @Test
    fun `stop for a future date is refused and changes nothing`() {
        plan()
        node.runTo(at("2026-12-31T07:01:00"))
        assertEquals(Reply(ResultCode.REJECTED, Reason.INVALID_STATE), stop(B, "s1", "2027-01-03"))
        assertEquals(Phase.ARMED, node.phase(occ("2027-01-03")))
        assertEquals(Reply(ResultCode.REJECTED, Reason.INVALID_STATE), stop(B, "s2", "2028-01-03"))
    }

    @Test
    fun `a slightly early stop is temporary and is applied on retry`() {
        plan()
        node.runTo(at("2026-12-31T06:59:30"))
        assertEquals(Reply(ResultCode.FAILED, Reason.CLOCK_SKEW), stop(B, "s1"))
        node.runTo(at("2026-12-31T06:59:56"))
        assertEquals(ResultCode.APPLIED, stop(B, "s1").code)
        assertEquals(Phase.DISMISSED, node.phase(today))
    }

    @Test
    fun `concurrent snoozes take the lexicographic maximum and do not add up`() {
        plan()
        node.runTo(at("2026-12-31T07:01:00"))
        assertEquals(ResultCode.APPLIED, snooze(P, "m2", 1, "07:12:00").code)
        assertEquals(ResultCode.STALE, snooze(B, "m1", 1, "07:11:00").code)
        assertEquals(at("2026-12-31T07:17:00"), node.trigger(today))
        assertEquals(1, node.occurrence(today).round)
        assertEquals(ResultCode.APPLIED, snooze(B, "m3", 3, "07:10:00").code)
        assertEquals(listOf(at("2026-12-31T07:15:00")), node.timersOf(today))
    }

    @Test
    fun `invalid snoozes are refused`() {
        plan()
        node.runTo(at("2026-12-31T07:01:00"))
        assertEquals(Reason.SNOOZE_LIMIT, snooze(B, "m1", 4, "07:11:00").reason)
        assertEquals(Reason.SNOOZE_LIMIT, snooze(B, "m2", 0, "07:11:00").reason)
        assertEquals(Reason.INVALID_PLAN, snooze(B, "m3", 1, "07:17:00").reason)
        assertEquals(Reason.OUT_OF_WINDOW, snooze(B, "m4", 1, "08:55:01").reason)
        assertEquals(Reason.OUT_OF_WINDOW, snooze(B, "m5", 1, "06:59:00").reason)
        assertEquals(at("2026-12-31T07:05:00"), node.trigger(today))
        assertEquals(Phase.ARMED, node.phase(today))
    }

    @Test
    fun `local limits are three snoozes of fifteen minutes`() {
        plan()
        node.runTo(at("2026-12-31T07:05:00"))
        val tooLong = Input.LocalSnooze(local("long"), today, 901)
        assertEquals(Reason.INVALID_PLAN, node.apply(tooLong).reply.reason)
        repeat(3) {
            assertEquals(setOf(today), node.playing)
            assertEquals(ResultCode.APPLIED, node.apply(Input.LocalSnooze(local("z$it"), today, 60)).reply.code)
            node.runTo(node.trigger(today))
        }
        assertEquals(Reason.SNOOZE_LIMIT, node.apply(Input.LocalSnooze(local("z3"), today, 60)).reply.reason)
        assertEquals(setOf(today), node.playing)
    }

    @Test
    fun `public buttons work only while this occurrence rings`() {
        plan()
        val public = Authority.PUBLIC
        assertEquals(Reason.FORBIDDEN, node.apply(Input.LocalStop(local("a", public), today)).reply.reason)
        node.runTo(at("2026-12-31T07:01:00"))
        assertEquals(Reason.FORBIDDEN, node.apply(Input.LocalStop(local("b", public), today)).reply.reason)
        val future = Input.LocalStop(local("c"), occ("2027-01-03"))
        assertEquals(Reason.INVALID_STATE, node.apply(future).reply.reason)
        node.runTo(at("2026-12-31T07:05:00"))
        assertEquals(ResultCode.APPLIED, node.apply(Input.LocalStop(local("d", public), today)).reply.code)
        assertEquals(ResultCode.STALE, node.apply(Input.LocalStop(local("e", public), today)).reply.code)
        assertEquals(ResultCode.DUPLICATE, node.apply(Input.LocalStop(local("d", public), today)).reply.code)
    }

    @Test
    fun `an authorized controller stops an active occurrence before its own ring`() {
        plan()
        node.runTo(at("2026-12-31T07:01:00"))
        assertEquals(ResultCode.APPLIED, node.apply(Input.LocalStop(local("a"), today)).reply.code)
        assertEquals(Phase.DISMISSED, node.phase(today))
    }

    @Test
    fun `strangers, wrong epochs and non targets have no rights`() {
        val stranger = DeviceId("X")
        val guest = DeviceId("G")
        val household = Household(P, 2, setOf(P, B, O, guest))
        val station = TestNode(O, FakeClock(at("2026-12-30T22:00:00")), household)
        station.apply(Input.UpsertAlarm(remote(P, "plan", station.clock.utcMs, 2), workAlarm()))
        station.runTo(at("2026-12-31T07:06:00"))
        fun stopBy(sender: DeviceId, message: String, epoch: Long) = station.apply(
            Input.RemoteStop(remote(sender, message, station.clock.utcMs, epoch), today, 42, 0),
        ).reply
        assertEquals(Reply(ResultCode.REJECTED, Reason.FORBIDDEN), stopBy(stranger, "1", 2))
        assertEquals(Reply(ResultCode.REJECTED, Reason.FORBIDDEN), stopBy(guest, "2", 2))
        assertEquals(Reply(ResultCode.REJECTED, Reason.WRONG_EPOCH), stopBy(B, "3", 1))
        assertEquals(Reply(ResultCode.FAILED, Reason.WRONG_EPOCH), stopBy(B, "4", 3))
        assertEquals(setOf(today), station.playing)
        val granted = household.copy(membershipEpoch = 3, controllers = setOf(guest))
        station.apply(Input.UpdateHousehold(granted))
        assertEquals(ResultCode.APPLIED, stopBy(guest, "5", 3).code)
    }

    @Test
    fun `every owner counts its own epochs`() {
        val station = TestNode(B, FakeClock(at("2026-12-30T22:00:00")), HOUSEHOLD.copy(membershipEpoch = 7))
        station.apply(Input.UpsertAlarm(remote(P, "plan", station.clock.utcMs, 7), workAlarm()))
        val older = HOUSEHOLD.copy(membershipEpoch = 7, members = setOf(P, B))
        assertEquals(Reply(ResultCode.STALE, Reason.OUTDATED), station.apply(Input.UpdateHousehold(older)).reply)
        val newPhone = DeviceId("P2")
        val paired = Household(newPhone, 2, setOf(newPhone, B))
        assertEquals(ResultCode.APPLIED, station.apply(Input.UpdateHousehold(paired)).reply.code)
        assertEquals(paired, station.state.household)
        // The plan of the lost phone rings until the new owner replaces it.
        station.runTo(at("2026-12-31T07:05:00"))
        assertEquals(setOf(today), station.playing)
        val stranger = Input.RemoteStop(remote(P, "stop", station.clock.utcMs, 7), today, 42, 0)
        assertEquals(Reply(ResultCode.REJECTED, Reason.FORBIDDEN), station.apply(stranger).reply)
    }

    @Test
    fun `a station removes the plan of a lost phone but not the plan of its owner`() {
        val station = TestNode(B, FakeClock(at("2026-12-30T22:00:00")))
        station.apply(Input.UpsertAlarm(remote(P, "plan", station.clock.utcMs), workAlarm()))
        fun delete(message: String, authority: Authority = Authority.AUTHORIZED) =
            station.apply(Input.DeleteAlarm(local(message, authority), workAlarm().alarmId, 43)).reply
        assertEquals(Reply(ResultCode.REJECTED, Reason.FORBIDDEN), delete("a"))
        val newPhone = DeviceId("P2")
        station.apply(Input.UpdateHousehold(Household(newPhone, 2, setOf(newPhone, B))))
        assertEquals(Reply(ResultCode.REJECTED, Reason.FORBIDDEN), delete("b", Authority.PUBLIC))
        assertEquals(ResultCode.APPLIED, delete("c").code)
        station.runTo(at("2026-12-31T07:05:00"))
        assertTrue(station.playing.isEmpty())
    }

    @Test
    fun `ring limit is local and a later snooze re-opens the timed out target`() {
        plan()
        node.runTo(at("2026-12-31T07:14:59"))
        assertEquals(Reason.NOT_DUE, node.apply(Input.RingTimeout(today)).reply.reason)
        node.runTo(at("2026-12-31T07:15:00"))
        node.apply(Input.RingTimeout(today))
        assertEquals(Phase.TIMED_OUT, node.phase(today))
        assertTrue(node.playing.isEmpty() && Notice.TIMED_OUT in node.notices)
        assertTrue(node.sent.none { it.message is Outbound.Stop })
        assertEquals(ResultCode.APPLIED, snooze(B, "m", 1, "07:20:00").code)
        assertEquals(listOf(at("2026-12-31T07:25:00")), node.timersOf(today))
    }

    @Test
    fun `unknown plan is temporary and is not remembered as a result`() {
        node.clock.advanceTo(at("2026-12-31T07:01:00"))
        assertEquals(Reply(ResultCode.FAILED, Reason.UNKNOWN_PLAN), stop(B, "s1"))
        val sent = at("2026-12-30T22:00:00")
        node.apply(Input.UpsertAlarm(remote(P, "plan", sent), workAlarm()))
        assertEquals(listOf(at("2026-12-31T07:05:00")), node.timersOf(today))
        assertEquals(ResultCode.APPLIED, stop(B, "s1").code)
        assertTrue(node.timersOf(today).isEmpty())
    }
}
