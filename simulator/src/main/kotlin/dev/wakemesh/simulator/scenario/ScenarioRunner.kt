package dev.wakemesh.simulator.scenario

import dev.wakemesh.domain.engine.Engine
import dev.wakemesh.domain.engine.WakeEngine
import dev.wakemesh.domain.model.AlarmSpec
import dev.wakemesh.domain.model.AlarmTarget
import dev.wakemesh.domain.model.ArmState
import dev.wakemesh.domain.model.Authority
import dev.wakemesh.domain.model.Household
import dev.wakemesh.domain.model.Input
import dev.wakemesh.domain.model.OccurrenceId
import dev.wakemesh.domain.model.Origin
import dev.wakemesh.domain.model.PresenceReport
import dev.wakemesh.domain.model.Reply
import dev.wakemesh.domain.model.ResultCode
import dev.wakemesh.simulator.World
import dev.wakemesh.simulator.check.Convergence
import dev.wakemesh.simulator.check.InvariantChecker
import dev.wakemesh.simulator.check.Violation
import dev.wakemesh.simulator.net.Station
import dev.wakemesh.simulator.trace.Trace
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import kotlin.math.abs

/** Outcome of one scenario or one random sequence; [name] and [seed] are enough to run it again. */
class RunResult(
    val name: String,
    val seed: Long,
    val violations: List<Violation>,
    val trace: List<String>,
) {
    val passed: Boolean get() = violations.isEmpty()

    fun report(): String = if (passed) {
        "PASS $name seed=$seed"
    } else {
        violations.joinToString("\n", "FAIL $name seed=$seed\n", "\nRepeat: ${repeatCommand(name, seed)}") { "  $it" }
    }

    companion object {
        fun repeatCommand(name: String, seed: Long) =
            "./gradlew :simulator:run --args=\"--scenario $name --seed $seed --trace build/trace.jsonl\""
    }
}

fun alarmSpec(step: Step.SetAlarm): AlarmSpec = AlarmSpec(
    alarmId = World.alarmId(step.alarm),
    revision = step.revision,
    writerId = Station.P.id,
    zoneId = JERUSALEM,
    localTime = LocalTime.parse(step.time),
    targets = listOf(
        AlarmTarget(Station.P.id),
        AlarmTarget(Station.B.id, 0, step.homePresence),
        AlarmTarget(Station.O.id, step.officeOffsetSec, step.homePresence),
    ),
    weekdays = if (step.date == null) step.weekdays.map(DayOfWeek::of).toSet() else emptySet(),
    oneShotDate = step.date?.let(LocalDate::parse),
    unknownPolicy = step.unknownPolicy,
    privateLabel = InvariantChecker.PRIVATE_LABEL,
)

/** Executes the steps of one [Scenario] and turns unmet expectations into violations. */
class ScenarioRunner(private val scenario: Scenario, private val seed: Long, engine: Engine = WakeEngine(), traced: Boolean = true) {
    private val trace = Trace(traced)
    private val world = World(scenario.settings, seed, trace, engine)
    private val checker = InvariantChecker(world)

    fun run(): RunResult {
        trace.header("scenario" to scenario.name, "seed" to seed)
        world.network.records = true
        world.observer = checker
        world.start()
        for ((time, step) in scenario.steps) {
            world.loop.runTo(at(time))
            trace.event(world.loop.now, "-", "STEP", "scenario", "-") { listOf("step" to step::class.simpleName) }
            execute(step)
        }
        world.loop.runTo(at(scenario.end))
        if (scenario.converges) Convergence(world, checker).check()
        trace.event(world.loop.now, "-", "END", "scenario", "-") {
            listOf("result" to if (checker.violations.isEmpty()) "PASS" else "FAIL", "violations" to checker.violations.size)
        }
        return RunResult(scenario.name, seed, checker.violations, trace.lines)
    }

    private fun execute(step: Step) {
        when (step) {
            is Step.SetAlarm -> asOwner { Input.UpsertAlarm(it, alarmSpec(step)) }
            is Step.DeleteAlarm -> asOwner { Input.DeleteAlarm(it, World.alarmId(step.alarm), step.revision) }
            is Step.Skip -> asOwner { Input.SkipOccurrence(it, occ(step.date, step.alarm), step.revision, step.skip) }
            is Step.Stop -> expectReply(step, step.on, world.node(step.on).pressStop(occ(step.date, step.alarm)), step.expect)
            is Step.Snooze ->
                expectReply(step, step.on, world.node(step.on).pressSnooze(occ(step.date, step.alarm), step.durationSec), step.expect)
            is Step.PowerOff -> world.node(step.on).powerOff("scenario")
            is Step.PowerOn -> world.node(step.on).powerOn()
            is Step.Reboot -> world.node(step.on).reboot("scenario")
            is Step.KillProcess -> world.node(step.on).killProcess("scenario")
            is Step.Crash -> world.node(step.on).crashPlan = step.plan
            is Step.SetClock -> world.node(step.on).setClock(at(step.time))
            is Step.SetZone -> world.node(step.on).setZone(ZoneId.of(step.zone))
            is Step.Network -> world.network.profile = step.profile
            is Step.Partition -> world.network.setBlocked(step.a, step.b, step.blocked)
            is Step.Isolate -> (Station.entries - step.on).forEach { world.network.setBlocked(step.on, it, step.blocked) }
            is Step.CloudOn -> {
                world.relay.limit = step.limit
                world.turnCloudOn()
            }
            is Step.CloudOffline -> world.relay.setOffline(step.on, step.offline)
            is Step.Drop -> world.network.drop(step.kind, step.from, step.to, step.count)
            is Step.Replay -> replay(step)
            is Step.Presence -> asOwner {
                val now = world.node(Station.P).clock.utcMs
                Input.PresenceUpdate(it, step.seq, step.source, PresenceReport(step.status, now, now + step.hours * HOUR_MS))
            }
            is Step.SetMembers -> {
                val household = Household(Station.P.id, step.epoch, step.members.map { it.id }.toSet())
                step.to.forEach { world.updateHousehold(it, household) }
            }
            else -> expect(step)
        }
    }

    private fun expect(step: Step) {
        when (step) {
            is Step.ExpectPhase ->
                check(step, step.on, step.phase, world.node(step.on).state.occurrences[occ(step.date, step.alarm)]?.phase)
            is Step.ExpectTimers -> {
                val timers = world.node(step.on).scheduler.timers.filterKeys { it.occurrenceId == occ(step.date, step.alarm) }
                check(step, step.on, step.times.map { utc(at(it)) }, timers.values.map(::utc))
            }
            is Step.ExpectRings -> {
                val rings = checker.ringLog.filter { it.first == step.on && it.second == occ(step.date, step.alarm) }.map { it.third }
                val expected = step.times.map(::at)
                val same = rings.size == expected.size && rings.zip(expected).all { (a, b) -> abs(a - b) <= RING_TOLERANCE_MS }
                if (!same) check(step, step.on, expected.map(::utc), rings.map(::utc))
            }
            is Step.ExpectSound -> check(step, step.on, step.playing, world.node(step.on).player.playing.isNotEmpty())
            is Step.ExpectReceipt -> {
                val plan = world.node(step.viewer).state.occurrences[occ(step.date)]?.targets?.get(step.target.id)
                check(step, step.viewer, step.time?.let { utc(at(it)) }, plan?.takeIf { it.armState == ArmState.ARMED }?.let { utc(it.triggerUtcMs) })
            }
            is Step.ExpectUnconfirmed -> {
                val delivery = world.node(step.on).state.occurrences[occ(step.date)]?.delivery
                check(step, step.on, step.peers.map { it.name }.sorted(), delivery?.unconfirmed.orEmpty().map(Station::alias).sorted())
            }
            is Step.ExpectOutbox -> {
                val entries = world.node(step.on).disk.image.outbox.values
                check(step, step.on, step.count, entries.count { it.key.recipient == step.to.id && it.payload.kind == step.kind })
            }
            is Step.ExpectPosts ->
                if (world.relay.taken > step.count) checker.fail("EXPECT", world.node(Station.P), "$step: the relay took ${world.relay.taken}")
            is Step.ExpectLosses ->
                if (world.relay.losses !in step.times) checker.fail("EXPECT", world.node(Station.P), "$step: there were ${world.relay.losses}")
            is Step.ExpectRevision -> {
                val record = world.node(step.on).state.alarms[World.alarmId(step.alarm)]
                check(step, step.on, step.revision to step.deleted, record?.revision to (record?.deleted ?: false))
            }
            else -> error("not an expectation: $step")
        }
    }

    private fun replay(step: Step.Replay) {
        val frames = world.network.recorded(step.kind, step.from, step.to)
        val frame = if (step.index < 0) frames.lastOrNull() else frames.getOrNull(step.index)
        if (frame == null) checker.fail("EXPECT", world.node(step.from), "$step: no such frame was sent") else world.network.transmit(frame)
    }

    private fun asOwner(input: (Origin.Local) -> Input) {
        val reply = world.node(Station.P).userAction(Authority.AUTHORIZED, input)
        if (reply.code != ResultCode.APPLIED) checker.fail("EXPECT", world.node(Station.P), "the owner's command got $reply")
    }

    private fun expectReply(step: Step, on: Station, reply: Reply, expected: ResultCode) = check(step, on, expected, reply.code)

    private fun check(step: Step, on: Station, expected: Any?, actual: Any?) {
        if (expected != actual) checker.fail("EXPECT", world.node(on), "$step: expected $expected, was $actual")
    }

    private fun occ(date: String, alarm: Int = 1) = OccurrenceId(World.alarmId(alarm), LocalDate.parse(date))

    private fun utc(time: Long) = Instant.ofEpochMilli(time).toString()

    private companion object {
        const val HOUR_MS = 3_600_000L
        const val RING_TOLERANCE_MS = 1_000L
    }
}
