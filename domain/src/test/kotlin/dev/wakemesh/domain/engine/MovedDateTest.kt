package dev.wakemesh.domain.engine

import dev.wakemesh.domain.model.AlarmSpec
import dev.wakemesh.domain.model.ArmResult
import dev.wakemesh.domain.model.DeviceId
import dev.wakemesh.domain.model.Effect
import dev.wakemesh.domain.model.EffectResult
import dev.wakemesh.domain.model.Input
import dev.wakemesh.domain.model.Notice
import dev.wakemesh.domain.model.Occurrence
import dev.wakemesh.domain.model.Outbound
import dev.wakemesh.domain.model.Phase
import dev.wakemesh.domain.model.Reason
import dev.wakemesh.domain.model.ReconcileReason
import dev.wakemesh.domain.model.Reply
import dev.wakemesh.domain.model.ResultCode
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.random.Random
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** A date that has already rung is moved to a later time of the same day (issue 10). */
class MovedDateTest {
    private val eve = at("2026-12-30T22:00:00")
    private val today = occ("2026-12-31")
    private val sunday = occ("2027-01-03")

    private fun clock(time: String) = at("2026-12-31T$time")

    private fun oneShot(revision: Long, time: String) =
        workAlarm(revision, time = time).copy(weekdays = emptySet(), oneShotDate = LocalDate.parse("2026-12-31"))

    private fun TestNode.edit(spec: AlarmSpec): Reply =
        apply(Input.UpsertAlarm(local("plan-${spec.revision}"), spec)).reply

    private fun TestNode.plans() = sent.filter { it.message is Outbound.Upsert }

    private fun TestNode.receive(plan: Effect.Broadcast, sentUtcMs: Long = clock.utcMs, message: String? = null): Reply {
        val upsert = plan.message as Outbound.Upsert
        val origin = remote(P, message ?: plan.messageId.value, sentUtcMs)
        return apply(Input.UpsertAlarm(origin, upsert.spec, upsert.stamps)).reply
    }

    private fun TestNode.stop(message: String): Reply = apply(Input.LocalStop(local(message), today)).reply

    private fun TestNode.snooze(message: String): Reply = apply(Input.LocalSnooze(local(message), today)).reply

    private fun TestNode.remoteStop(revision: Long, message: String = "stop-$revision", sender: DeviceId = peer): Reply =
        apply(Input.RemoteStop(remote(sender, message, clock.utcMs), today, revision, 0)).reply

    private fun TestNode.remoteSnooze(revision: Long, resumeUtcMs: Long, message: String = "snooze-$revision"): Reply =
        apply(Input.RemoteSnooze(remote(peer, message, clock.utcMs), today, revision, 1, resumeUtcMs)).reply

    /** The other station: the sender of remote actions. */
    private val TestNode.peer get() = if (id == B) O else B

    private fun TestNode.ringsToday(): List<Long> = rings.filter { it.first == today }.map { it.second }

    /** Plans 42 (07:00) and 43 ([later], written at 07:01 after a Stop) as the author sends them. */
    private fun authored(later: AlarmSpec = workAlarm(43, time = "09:00")): List<Effect.Broadcast> {
        val phone = TestNode(P, FakeClock(eve))
        phone.edit(workAlarm())
        phone.runTo(clock("07:01:00"))
        phone.stop("own-stop")
        assertEquals(ResultCode.APPLIED, phone.edit(later).code)
        return phone.plans()
    }

    private fun mesh(first: AlarmSpec = workAlarm()): TestMesh = TestMesh(eve).also {
        it.p.edit(first)
        it.deliver()
    }

    private fun assertFresh(occurrence: Occurrence, time: String) {
        assertEquals(clock(time), occurrence.baseUtcMs)
        assertEquals(Phase.ARMED, occurrence.phase)
        assertEquals(0, occurrence.round)
        assertNull(occurrence.dismissal)
        assertNull(occurrence.snooze)
        assertNull(occurrence.closedUtcMs)
    }

    @Test
    fun `a stopped one-shot moved to a later time rings again on every node`() {
        val mesh = mesh(oneShot(42, "07:00"))
        mesh.runTo(clock("07:01:00"))
        mesh.b.stop("stop")
        mesh.deliver()
        mesh.runTo(clock("07:30:00"))
        assertEquals(ResultCode.APPLIED, mesh.p.edit(oneShot(43, "09:00")).code)
        mesh.deliver()
        mesh.nodes.values.forEach { assertFresh(it.occurrence(today), "09:00:00") }
        mesh.runTo(clock("09:06:00"))
        assertEquals(clock("09:00:00"), mesh.p.ringsToday().last())
        assertEquals(clock("09:00:00"), mesh.b.ringsToday().last())
        assertEquals(listOf(clock("09:05:00")), mesh.o.ringsToday())

        mesh.b.stop("second")
        mesh.deliver()
        mesh.runTo(clock("12:00:00"))
        mesh.nodes.values.forEach { assertEquals(Phase.DISMISSED, it.phase(today)) }
        assertEquals(2, mesh.b.ringsToday().size)
    }

    @Test
    fun `a weekly alarm rings again today and the next date rings once`() {
        val mesh = mesh()
        mesh.runTo(clock("07:01:00"))
        mesh.p.stop("stop")
        mesh.deliver()
        mesh.p.edit(workAlarm(43, time = "09:00"))
        mesh.deliver()
        mesh.runTo(clock("09:01:00"))
        mesh.p.stop("second")
        mesh.deliver()
        mesh.runTo(at("2027-01-03T09:01:00"))
        val expected = listOf(today to clock("07:00:00"), today to clock("09:00:00"), sunday to at("2027-01-03T09:00:00"))
        assertEquals(expected, mesh.p.rings)
        assertEquals(expected, mesh.b.rings)
    }

    @Test
    fun `a timed out ring and a missed ring are planned again too`() {
        val plans = authored()
        val timedOut = TestNode(B, FakeClock(eve)).apply {
            receive(plans[0])
            runTo(clock("07:10:00"))
            apply(Input.RingTimeout(today))
        }
        assertEquals(Phase.TIMED_OUT, timedOut.phase(today))
        val missed = TestNode(B, FakeClock(eve)).apply {
            receive(plans[0])
            clock.advanceTo(clock("07:20:00"))
            apply(Input.Reconcile(ReconcileReason.PERIODIC))
        }
        assertEquals(Phase.MISSED, missed.phase(today))
        listOf(timedOut, missed).forEach {
            it.receive(plans[1])
            assertFresh(it.occurrence(today), "09:00:00")
        }
    }

    @Test
    fun `an edit that does not move the time later never revives a stopped ring`() {
        val edits = listOf(
            workAlarm(43).copy(privateLabel = "x"),
            workAlarm(43).copy(snoozeSec = 300),
            workAlarm(43).let { spec -> spec.copy(targets = spec.targets.map { it.copy(soundProfile = "soft") }) },
            workAlarm(43, time = "06:30"),
            workAlarm(43, time = "07:01"),
        )
        for (edit in edits) {
            val mesh = mesh()
            mesh.runTo(clock("07:01:30"))
            mesh.p.stop("stop")
            mesh.deliver()
            assertEquals(ResultCode.APPLIED, mesh.p.edit(edit).code)
            mesh.deliver()
            mesh.runTo(clock("12:00:00"))
            mesh.nodes.values.forEach { assertEquals(Phase.DISMISSED, it.phase(today), "$edit") }
            assertEquals(1, mesh.b.ringsToday().size)
            assertEquals(0, mesh.o.ringsToday().size)
        }
    }

    @Test
    fun `a repeated plan neither doubles the new ring nor revives it after its own Stop`() {
        val plans = authored()
        val station = TestNode(B, FakeClock(eve))
        station.receive(plans[0])
        station.runTo(clock("07:01:00"))
        station.stop("stop")
        station.receive(plans[1])
        val planned = station.occurrence(today)
        station.receive(plans[1])
        station.receive(plans[1], message = "resync")
        assertEquals(planned, station.occurrence(today))
        station.runTo(clock("09:01:00"))
        station.stop("second")
        station.receive(plans[1], message = "resync-2")
        assertEquals(ResultCode.STALE, station.remoteStop(42).code)
        station.runTo(clock("12:00:00"))
        assertEquals(listOf(clock("07:00:00"), clock("09:00:00")), station.ringsToday())
        assertEquals(Phase.DISMISSED, station.phase(today))
    }

    @Test
    fun `a label edit after the new Stop is silent and keeps old actions out`() {
        val mesh = mesh()
        mesh.runTo(clock("07:01:00"))
        mesh.p.stop("stop")
        mesh.p.edit(workAlarm(43, time = "09:00"))
        mesh.p.edit(workAlarm(44, time = "09:00").copy(privateLabel = "x"))
        mesh.deliver()
        mesh.nodes.values.forEach { assertFresh(it.occurrence(today), "09:00:00") }
        assertEquals(Reply(ResultCode.STALE, Reason.OUTDATED), mesh.b.remoteStop(42))
        mesh.runTo(clock("09:01:00"))
        mesh.p.stop("second")
        mesh.p.edit(workAlarm(45, time = "09:00").copy(privateLabel = "y"))
        mesh.deliver()
        mesh.runTo(clock("12:00:00"))
        mesh.nodes.values.forEach { assertEquals(Phase.DISMISSED, it.phase(today)) }
    }

    @Test
    fun `an action of the old revision does not touch the new ring`() {
        val plans = authored()
        val station = TestNode(B, FakeClock(eve))
        station.receive(plans[0])
        station.runTo(clock("07:01:00"))
        station.stop("own")
        station.receive(plans[1])
        val outdated = Reply(ResultCode.STALE, Reason.OUTDATED)
        assertEquals(outdated, station.remoteStop(42))
        assertEquals(outdated, station.remoteSnooze(42, clock("07:11:00")))
        assertFresh(station.occurrence(today), "09:00:00")
        station.runTo(clock("09:01:00"))
        assertEquals(outdated, station.remoteStop(42, "stop-late"))
        assertEquals(outdated, station.remoteSnooze(42, clock("09:11:00"), "snooze-late"))
        assertEquals(setOf(today), station.playing)
        assertEquals(ResultCode.APPLIED, station.remoteStop(43).code)
        assertTrue(station.playing.isEmpty())
    }

    @Test
    fun `an old Stop ends the old ring that is still on and the new time stays`() {
        val plans = authored()
        val station = TestNode(B, FakeClock(eve))
        station.receive(plans[0])
        station.runTo(clock("07:01:00"))
        station.receive(plans[1])
        assertEquals(setOf(today), station.playing, "an audible ring goes on after the edit")
        assertEquals(42, station.occurrence(today).planRevision)
        assertEquals(ResultCode.APPLIED, station.remoteStop(42).code)
        assertTrue(station.playing.isEmpty())
        assertFresh(station.occurrence(today), "09:00:00")
        assertEquals(listOf(clock("09:00:00")), station.timersOf(today))
    }

    @Test
    fun `an edit during the ring keeps the sound until its limit and then arms the new time`() {
        val phone = TestNode(P, FakeClock(eve))
        phone.edit(oneShot(42, "07:00"))
        phone.runTo(clock("07:01:00"))
        assertEquals(ResultCode.APPLIED, phone.edit(oneShot(43, "09:00")).code)
        assertEquals(setOf(today), phone.playing)
        phone.runTo(clock("07:10:00"))
        phone.apply(Input.RingTimeout(today))
        assertTrue(phone.playing.isEmpty())
        assertFresh(phone.occurrence(today), "09:00:00")
        phone.runTo(clock("09:00:00"))
        assertEquals(listOf(clock("07:00:00"), clock("09:00:00")), phone.ringsToday())
    }

    @Test
    fun `a later time replaces a snooze whichever comes first`() {
        val mesh = mesh()
        mesh.runTo(clock("07:01:00"))
        mesh.p.snooze("before")
        mesh.deliver()
        mesh.p.edit(workAlarm(43, time = "09:00"))
        mesh.deliver()
        mesh.nodes.values.forEach { assertFresh(it.occurrence(today), "09:00:00") }

        val other = mesh()
        other.runTo(clock("07:01:00"))
        other.p.edit(workAlarm(43, time = "09:00"))
        other.deliver()
        assertEquals(ResultCode.APPLIED, other.b.snooze("after").code)
        assertTrue(other.b.playing.isEmpty())
        other.deliver()
        other.nodes.values.forEach { assertFresh(it.occurrence(today), "09:00:00") }
    }

    @Test
    fun `an armed backup follows the new time`() {
        val mesh = mesh()
        mesh.runTo(clock("07:02:00"))
        assertEquals(listOf(clock("07:05:00")), mesh.o.timersOf(today))
        mesh.p.stop("stop")
        mesh.p.edit(workAlarm(43, time = "09:00"))
        mesh.deliver()
        assertEquals(listOf(clock("09:05:00")), mesh.o.timersOf(today))
    }

    @Test
    fun `a Stop pressed after the new time has come ends that ring everywhere`() {
        val mesh = mesh()
        mesh.runTo(clock("07:01:00"))
        mesh.b.stop("silence-b")
        mesh.p.edit(workAlarm(43, time = "07:05"))
        // The Stop of the station is lost, so the phone still plays the old ring.
        mesh.collect()
        mesh.inFlight.removeAll { it.from == B }
        mesh.deliver()
        mesh.runTo(clock("07:07:00"))
        assertEquals(setOf(today), mesh.p.playing)
        assertEquals(setOf(today), mesh.b.playing)
        mesh.p.stop("stop")
        mesh.deliver()
        mesh.runTo(clock("12:00:00"))
        mesh.nodes.values.forEach {
            assertEquals(Phase.DISMISSED, it.phase(today))
            assertTrue(it.playing.isEmpty())
        }
        assertEquals(listOf(clock("07:00:00")), mesh.p.ringsToday())
    }

    @Test
    fun `a Stop or a Snooze also reaches a sounding node that the move has left out`() {
        val offsets = workAlarm().targets.map { it.copy(offsetSec = 0) }
        val actions = listOf<TestNode.() -> Reply>({ stop("stop") }, { snooze("snooze") })
        for (action in actions) {
            val mesh = mesh(workAlarm().copy(targets = offsets))
            mesh.runTo(clock("07:01:00"))
            mesh.p.edit(workAlarm(43, time = "07:05").copy(targets = offsets.filter { it.deviceId != O }))
            mesh.deliver()
            mesh.runTo(clock("07:06:00"))
            assertEquals(setOf(today), mesh.o.playing, "the old ring goes on")
            assertEquals(ResultCode.APPLIED, action(mesh.p).code)
            assertTrue(O in mesh.p.occurrence(today).delivery!!.unconfirmed)
            mesh.deliver()
            mesh.nodes.values.forEach { assertTrue(it.playing.isEmpty(), "${it.id}") }
            assertTrue(mesh.p.occurrence(today).delivery!!.unconfirmed.isEmpty())
            // A postponed ring there could not be stopped from the phone any more.
            mesh.runTo(clock("07:30:00"))
            assertTrue(mesh.o.playing.isEmpty())
            assertEquals(listOf(clock("07:00:00")), mesh.o.ringsToday())
        }
    }

    @Test
    fun `an old Stop that comes after the new time does not end the sound`() {
        val plans = authored(workAlarm(43, time = "07:05"))
        val station = TestNode(B, FakeClock(eve))
        station.receive(plans[0])
        station.runTo(clock("07:02:00"))
        station.receive(plans[1])
        station.runTo(clock("07:06:00"))
        assertEquals(ResultCode.STALE, station.remoteStop(42).code)
        assertEquals(ResultCode.STALE, station.remoteSnooze(42, clock("07:11:00")).code)
        assertEquals(setOf(today), station.playing)
        assertEquals(ResultCode.APPLIED, station.remoteStop(43).code)
        station.runTo(clock("12:00:00"))
        assertEquals(listOf(clock("07:00:00")), station.ringsToday())
    }

    @Test
    fun `an old ring that outlives the new time gives a full new ring after its limit`() {
        val phone = TestNode(P, FakeClock(eve))
        phone.edit(workAlarm())
        phone.runTo(clock("07:01:00"))
        phone.edit(workAlarm(43, time = "07:09"))
        phone.runTo(clock("07:10:00"))
        phone.apply(Input.RingTimeout(today))
        assertEquals(setOf(today), phone.playing)
        assertEquals(43, phone.occurrence(today).planRevision)
        assertEquals(2, phone.ringsToday().size)
    }

    @Test
    fun `a snooze of the new ring reaches a backup that still plays the old one`() {
        val plans = authored(workAlarm(43, time = "07:08"))
        val backup = TestNode(O, FakeClock(eve))
        backup.receive(plans[0])
        backup.runTo(clock("07:06:00"))
        backup.receive(plans[1])
        backup.runTo(clock("07:09:00"))
        assertEquals(setOf(today), backup.playing)
        assertEquals(ResultCode.APPLIED, backup.remoteSnooze(43, clock("07:19:00")).code)
        assertTrue(backup.playing.isEmpty())
        assertEquals(listOf(clock("07:24:00")), backup.timersOf(today))
    }

    @Test
    fun `a refused action does not start the new ring early`() {
        val guest = DeviceId("G")
        val household = HOUSEHOLD.copy(members = HOUSEHOLD.members + guest)
        val plans = authored()
        val station = TestNode(B, FakeClock(eve), household)
        station.receive(plans[0])
        station.runTo(clock("07:01:00"))
        station.receive(plans[1])
        val before = station.occurrence(today)
        assertEquals(Reason.FORBIDDEN, station.remoteStop(43, sender = guest).reason)
        assertEquals(Reason.INVALID_STATE, station.remoteStop(43).reason)
        assertEquals(before, station.occurrence(today))
    }

    @Test
    fun `a Stop of the new ring that overtook its plan is final`() {
        val plans = authored()
        for (stoppedBefore in listOf(true, false)) {
            val station = TestNode(B, FakeClock(eve))
            station.receive(plans[0])
            station.runTo(clock("07:01:00"))
            if (stoppedBefore) station.stop("own")
            station.runTo(clock("08:59:57"))
            assertEquals(ResultCode.APPLIED, station.remoteStop(43).code)
            station.receive(plans[1], sentUtcMs = clock("07:01:00"))
            station.runTo(clock("12:00:00"))
            assertEquals(Phase.DISMISSED, station.phase(today))
            assertEquals(1, station.ringsToday().size)
        }
    }

    @Test
    fun `revisions after the move are judged by the last move only`() {
        val mesh = mesh()
        mesh.runTo(clock("07:01:00"))
        mesh.p.stop("stop")
        mesh.p.edit(workAlarm(43, time = "09:00"))
        mesh.p.edit(workAlarm(44, time = "08:30"))
        mesh.deliver()
        mesh.nodes.values.forEach { assertFresh(it.occurrence(today), "08:30:00") }
        mesh.runTo(clock("08:31:00"))
        assertEquals(ResultCode.STALE, mesh.b.remoteStop(42).code)
        assertEquals(ResultCode.APPLIED, mesh.b.remoteStop(43).code)
    }

    @Test
    fun `a move in an unseen revision is known from the next plan`() {
        val phone = TestNode(P, FakeClock(eve))
        phone.edit(oneShot(42, "07:00"))
        val station = TestNode(B, FakeClock(eve))
        station.receive(phone.plans().last())
        listOf(phone, station).forEach { it.runTo(clock("07:01:00")) }
        phone.stop("stop")
        station.stop("own")
        phone.edit(oneShot(43, "09:00").copy(enabled = false))
        phone.edit(oneShot(44, "09:00"))
        station.receive(phone.plans().last())
        listOf(phone, station).forEach { assertFresh(it.occurrence(today), "09:00:00") }
    }

    @Test
    fun `a skipped date stays skipped after a move`() {
        val mesh = mesh()
        mesh.p.apply(Input.SkipOccurrence(local("skip"), today, 43, true))
        mesh.deliver()
        mesh.runTo(clock("07:30:00"))
        mesh.p.edit(workAlarm(44, time = "09:00"))
        mesh.deliver()
        mesh.runTo(clock("12:00:00"))
        mesh.nodes.values.forEach { assertEquals(0, it.ringsToday().size) }
    }

    @Test
    fun `a moved plan that arrives late follows the usual lateness rule`() {
        val plans = authored()
        fun stationAt(time: String) = TestNode(B, FakeClock(eve)).apply {
            receive(plans[0])
            runTo(clock("07:01:00"))
            stop("own")
            runTo(clock(time))
            receive(plans[1], sentUtcMs = clock("07:01:00"))
        }
        assertEquals(setOf(today), stationAt("09:03:00").playing)
        val late = stationAt("09:30:00")
        assertTrue(late.playing.isEmpty() && Notice.MISSED in late.notices)
    }

    @Test
    fun `old timers and results cannot act on the new ring`() {
        val phone = TestNode(P, FakeClock(eve))
        val first = phone.apply(Input.UpsertAlarm(local("plan-42"), workAlarm()))
        val arm = first.effects.filterIsInstance<Effect.ArmTimer>().single()
        phone.runTo(clock("07:01:00"))
        val old = phone.occurrence(today)
        phone.stop("stop")
        phone.edit(workAlarm(43, time = "09:00"))
        val planned = phone.occurrence(today)
        assertTrue(planned.generation > old.generation)
        assertEquals(ResultCode.STALE, phone.apply(Input.TimerFired(arm.plan.key)).reply.code)
        val armed = EffectResult.Arm(ArmResult.Armed(arm.plan.triggerUtcMs))
        assertEquals(ResultCode.STALE, phone.apply(Input.EffectCompleted(arm.id, arm.version, armed)).reply.code)
        assertEquals(ResultCode.STALE, phone.apply(Input.RingTimeout(today)).reply.code)
        assertTrue(phone.playing.isEmpty())
        assertEquals(listOf(clock("09:00:00")), phone.timersOf(today))
    }

    @Test
    fun `the new ring survives a reboot`() {
        val phone = TestNode(P, FakeClock(eve))
        phone.edit(oneShot(42, "07:00"))
        phone.runTo(clock("07:01:00"))
        phone.stop("stop")
        phone.edit(oneShot(43, "09:00"))
        phone.reboot()
        phone.apply(Input.Reconcile(ReconcileReason.BOOT))
        phone.runTo(clock("09:00:00"))
        assertEquals(setOf(today), phone.playing)
    }

    @Test
    fun `plans, Stop and Snooze converge in every delivery order`() {
        val plans = authored()
        val sentAt = clock("07:01:00")
        val messages = listOf<(TestNode) -> Reply>(
            { it.receive(plans[0], sentUtcMs = eve) },
            { it.receive(plans[1], sentUtcMs = sentAt) },
            { it.apply(Input.RemoteStop(remote(it.peer, "stop", sentAt), today, 42, 0)).reply },
            { it.apply(Input.RemoteSnooze(remote(it.peer, "snooze", sentAt), today, 42, 1, clock("07:11:00"))).reply },
        )
        repeat(ORDERS) { seed ->
            val random = Random(seed)
            val station = TestNode(if (seed % 2 == 0) B else O, FakeClock(eve))
            val copies = messages.indices + List(random.nextInt(5)) { random.nextInt(messages.size) }
            // A plan may come in the evening; an action exists only after the ring.
            val queue = copies.shuffled(random).toMutableList()
            if (queue.first() == 0 && random.nextBoolean()) {
                val _ = messages[queue.removeAt(0)](station)
            }
            station.runTo(clock("07:01:30"))
            val retries = mutableListOf<Int>()
            queue.forEach { index ->
                if (messages[index](station).code == ResultCode.FAILED) retries += index
                station.runTo(station.clock.utcMs + random.nextLong(60_000))
            }
            // FAILED is repeated by its sender.
            retries.forEach { assertTrue(messages[it](station).code != ResultCode.FAILED, "seed $seed") }

            val offset = if (station.id == O) 300_000L else 0L
            assertFresh(station.occurrence(today), "09:00:00")
            assertEquals(43, station.occurrence(today).planRevision, "seed $seed")
            assertEquals(listOf(clock("09:00:00") + offset), station.timersOf(today), "seed $seed")
            assertTrue(station.playing.isEmpty(), "seed $seed")
            station.runTo(clock("09:06:00"))
            assertEquals(clock("09:00:00") + offset, station.ringsToday().last(), "seed $seed")
            assertEquals(ResultCode.APPLIED, station.remoteStop(43).code, "seed $seed")
            messages.forEach { val _ = it(station) }
            assertEquals(Phase.DISMISSED, station.phase(today), "seed $seed")
        }
    }

    /** Seeded mornings of three nodes: edits of the author, Stop, Snooze, lost links, reordering, duplicates, reboots. */
    @Test
    fun `the last move rings everywhere unless that ring was stopped`() {
        var rang = 0
        var stopped = 0
        repeat(MORNINGS) { seed ->
            val random = Random(seed)
            val mesh = mesh()
            mesh.runTo(clock("06:58:00"))
            var revision = 42L
            repeat(random.nextInt(5, 20)) { step ->
                val node = mesh.nodes.values.random(random)
                when (random.nextInt(9)) {
                    0, 1, 2 -> tick(mesh, random.nextLong(6 * 60_000L))
                    3 -> node.stop("stop-$step")
                    4 -> node.snooze("snooze-$step")
                    5 -> if (!mesh.offline.add(node.id)) mesh.offline.remove(node.id)
                    6 -> shuffleDelivery(mesh, random)
                    7 -> mesh.p.edit(movedBy(random, ++revision, mesh.p))
                    else -> {
                        node.reboot()
                        node.apply(Input.Reconcile(ReconcileReason.BOOT))
                    }
                }
            }
            mesh.offline.clear()
            mesh.p.edit(movedBy(random, ++revision, mesh.p))
            mesh.deliver()
            val spec = mesh.p.state.alarms.getValue(today.alarmId).spec!!
            val base = at("2026-12-31T${spec.localTime}")
            val isAhead = base > mesh.p.clock.utcMs
            tick(mesh, maxOf(0, base - mesh.p.clock.utcMs) + random.nextLong(8 * 60_000L))
            if (random.nextBoolean()) mesh.p.stop("last")
            tick(mesh, 0)
            mesh.deliver()
            tick(mesh, 40 * 60_000L)

            val final = mesh.nodes.values.any { node ->
                node.sent.any { (it.message as? Outbound.Stop)?.let { stop -> stop.planRevision >= spec.movedRevision } == true }
            }
            val phases = mesh.nodes.mapValues { it.value.phase(today) }
            assertTrue(mesh.nodes.values.all { it.playing.isEmpty() }, "seed $seed $phases")
            if (final) {
                stopped++
                assertTrue(phases.values.all { it == Phase.DISMISSED }, "seed $seed $phases")
            } else if (isAhead) {
                rang++
                assertTrue(phases.values.none { it == Phase.DISMISSED }, "seed $seed $phases")
                mesh.nodes.values.forEach { node ->
                    assertEquals(spec.movedRevision, node.occurrence(today).movedRevision, "seed $seed ${node.id}")
                    assertTrue(node.ringsToday().last() >= base, "seed $seed ${node.id} ${node.ringsToday()} $base")
                }
            }
        }
        assertTrue(rang > MORNINGS / 10 && stopped > MORNINGS / 10, "rang $rang, stopped $stopped")
    }

    /** Mostly a later time, sometimes only a label. */
    private fun movedBy(random: Random, revision: Long, author: TestNode): AlarmSpec {
        val known = author.state.alarms.getValue(today.alarmId).spec!!
        val label = "v$revision"
        if (random.nextInt(4) == 0) return known.copy(revision = revision, privateLabel = label)
        val minutes = (author.clock.utcMs - at("2026-12-31T00:00:00")) / 60_000 + random.nextLong(1, 20)
        val time = java.time.LocalTime.of((minutes / 60).toInt(), (minutes % 60).toInt())
        return known.copy(revision = revision, localTime = time, privateLabel = label)
    }

    /** Both 02:10 and 02:20 are 03:00 in Berlin on 28.03.2027 (issue 47). */
    private val spring = occ("2027-03-28")
    private val gap = Instant.parse("2027-03-28T01:00:00Z").toEpochMilli()

    private fun berlin(revision: Long, time: String) = workAlarm(revision, time = time).copy(zoneId = ZoneId.of("Europe/Berlin"))

    /** Plan 42 at 02:10 and the [edits] of it, written on the evening before the clock change. */
    private fun springPlans(vararg edits: AlarmSpec): List<Effect.Broadcast> {
        val phone = TestNode(P, FakeClock(gap - 4 * 3_600_000))
        (listOf(berlin(42, "02:10")) + edits).forEach { assertEquals(ResultCode.APPLIED, phone.edit(it).code) }
        return phone.plans()
    }

    private fun TestNode.stopSpring(revision: Long): Reply =
        apply(Input.RemoteStop(remote(peer, "stop-$revision", clock.utcMs), spring, revision, 0)).reply

    @Test
    fun `a Stop of the old plan ends a ring whose own time has not changed`() {
        val station = TestNode(B, FakeClock(gap - 4 * 3_600_000))
        springPlans(berlin(43, "02:20")).forEach { station.receive(it) }
        assertEquals(43, station.state.alarms.getValue(spring.alarmId).spec?.movedRevision)
        station.runTo(gap + 60_000)
        assertEquals(Phase.RINGING, station.phase(spring))

        // The sender has not received plan 43.
        assertEquals(ResultCode.APPLIED, station.stopSpring(42).code)
        assertEquals(Phase.DISMISSED, station.phase(spring))
        assertTrue(station.playing.isEmpty())
    }

    @Test
    fun `an old Stop does not end the ring when a move was missed on the way`() {
        val station = TestNode(B, FakeClock(gap - 4 * 3_600_000))
        // Plan 43 at 04:00 is lost. Plan 44 returns to the time that the station already knows.
        val plans = springPlans(berlin(43, "04:00"), berlin(44, "02:20"))
        listOf(plans.first(), plans.last()).forEach { station.receive(it) }
        station.runTo(gap + 60_000)

        assertEquals(ResultCode.STALE, station.stopSpring(42).code)
        assertEquals(Phase.RINGING, station.phase(spring))
        assertEquals(ResultCode.APPLIED, station.stopSpring(43).code)
    }

    @Test
    fun `a distant date does not keep an outdated mark`() {
        val phone = TestNode(P, FakeClock(at("2027-02-01T12:00:00")))
        fun distant(revision: Long, time: String) = berlin(revision, time).copy(weekdays = emptySet(), oneShotDate = spring.date)
        phone.edit(distant(42, "02:10"))
        phone.edit(distant(43, "02:20"))
        // Now the alarm is weekly and its time is 03:05, but the date is behind the horizon.
        phone.edit(berlin(44, "03:05"))
        assertEquals(44, phone.state.alarms.getValue(spring.alarmId).movedRevision(spring.date))
        phone.runTo(gap + 6 * 60_000)
        assertEquals(Phase.RINGING, phone.phase(spring))

        assertEquals(ResultCode.STALE, phone.stopSpring(42).code)
        assertEquals(Phase.RINGING, phone.phase(spring))
    }

    @Test
    fun `later edits repeat the mark of every date`() {
        val label = springPlans(berlin(43, "02:20"), berlin(44, "02:20").copy(snoozeSec = 300)).last().message as Outbound.Upsert
        assertEquals(43, label.spec.movedRevision)
        assertEquals(listOf(0L), label.stamps.filter { it.date == spring.date }.map { it.movedRevision })
        assertTrue(label.stamps.filter { it.date != spring.date }.all { it.movedRevision == null })
    }

    @Test
    fun `a label without a mark counts as moved by the last move`() {
        val station = TestNode(B, FakeClock(gap - 4 * 3_600_000))
        val plan = springPlans(berlin(43, "02:20")).last()
        val upsert = plan.message as Outbound.Upsert
        station.receive(plan.copy(message = upsert.copy(stamps = upsert.stamps.map { it.copy(movedRevision = null) })))
        station.runTo(gap + 60_000)
        assertEquals(ResultCode.STALE, station.stopSpring(42).code)
        assertEquals(Phase.RINGING, station.phase(spring))
    }

    /** Time without delivery; the player reports its limit. */
    private fun tick(mesh: TestMesh, duration: Long) {
        val target = mesh.p.clock.utcMs + duration
        while (mesh.p.clock.utcMs < target) {
            val next = minOf(target, mesh.p.clock.utcMs + 20_000)
            mesh.nodes.values.forEach { node ->
                node.runTo(next)
                node.apply(Input.RingTimeout(today))
            }
        }
        mesh.collect()
    }

    private fun shuffleDelivery(mesh: TestMesh, random: Random) {
        mesh.collect()
        val ready = mesh.inFlight.filter { it.from !in mesh.offline && it.to !in mesh.offline && random.nextBoolean() }
        mesh.inFlight.removeAll(ready)
        (ready + ready.filter { random.nextInt(3) == 0 }).shuffled(random).forEach { retry(mesh, it) }
    }

    /** FAILED is temporary: the sender keeps the message. */
    private fun retry(mesh: TestMesh, packet: Packet) {
        if (mesh.hand(packet)?.reply?.code == ResultCode.FAILED) mesh.inFlight += packet
    }

    private companion object {
        const val ORDERS = 2_000
        const val MORNINGS = 1_500
    }
}
