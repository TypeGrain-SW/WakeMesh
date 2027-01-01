package dev.wakemesh.simulator.scenario

import dev.wakemesh.domain.engine.Engine
import dev.wakemesh.domain.engine.WakeEngine
import dev.wakemesh.domain.model.Authority
import dev.wakemesh.domain.model.Input
import dev.wakemesh.domain.model.OccurrenceId
import dev.wakemesh.domain.model.Origin
import dev.wakemesh.domain.model.PresenceReport
import dev.wakemesh.domain.model.PresenceRule
import dev.wakemesh.domain.model.PresenceSource
import dev.wakemesh.domain.model.PresenceStatus
import dev.wakemesh.domain.model.UnknownPolicy
import dev.wakemesh.protocol.Kind
import dev.wakemesh.simulator.ClockError
import dev.wakemesh.simulator.World
import dev.wakemesh.simulator.WorldSettings
import dev.wakemesh.simulator.check.Convergence
import dev.wakemesh.simulator.check.InvariantChecker
import dev.wakemesh.simulator.core.SimRandom
import dev.wakemesh.simulator.net.LinkProfile
import dev.wakemesh.simulator.net.Station
import dev.wakemesh.simulator.node.CrashPlan
import dev.wakemesh.simulator.node.CrashPoint
import dev.wakemesh.simulator.node.SimNode
import dev.wakemesh.simulator.trace.Trace
import java.time.LocalDate
import java.util.Locale

/**
 * One random night from one seed: bad network, wrong clocks, crashes, power loss, plan changes and
 * buttons. Then everything is repaired, the nodes must agree, and the next work day must ring.
 */
class Reliability(private val seed: Long, engine: Engine = WakeEngine(), traced: Boolean = false) {
    private val random = SimRandom(seed).fork("plan")

    /** Rarer presence rules, apart from the other choices of the night. */
    private val rules = SimRandom(seed).fork("rules")

    /** Half of the nights have the relay, and some of them end without the home network. */
    private val cloud = SimRandom(seed).fork("cloud")
    private val hasCloud = cloud.chance(50)
    private val trace = Trace(traced)
    private val world = World(settings(), seed, trace, engine)
    private val checker = InvariantChecker(world)
    private val alarms = if (random.chance(40)) listOf(1, 2) else listOf(1)
    private var presenceSeq = 0L
    private var jumpCount = 0

    /** Nodes whose clock is wrong now, with the number of the last jump. */
    private val jumps = HashMap<Station, Int>()

    val rings: Int get() = checker.ringLog.size
    val stops: Int get() = checker.stops.size

    fun run(): RunResult {
        trace.header("scenario" to NAME, "seed" to seed)
        world.observer = checker
        world.start()
        if (hasCloud) world.turnCloudOn()
        world.loop.runTo(at("${EVENING}T22:00:00"))
        if (random.chance(5)) jumpClock(world.node(Station.P))
        alarms.forEach { edit(it, time = if (it == 1) "07:00" else "07:0${random.nextInt(0, 5)}") }
        world.loop.runTo(at("${EVENING}T22:05:00"))
        repeat(random.nextInt(0, 4)) {
            world.loop.runTo(random.nextLong(world.loop.now, at("${TODAY}T06:50:00")))
            night()
            if (hasCloud) cloudFault()
        }
        world.loop.runTo(maxOf(world.loop.now, at("${TODAY}T06:58:00")))
        repeat(random.nextInt(4, 18)) {
            world.loop.runTo(world.loop.now + random.nextLong(4 * MINUTE_MS))
            morning()
            if (hasCloud) cloudFault()
        }
        repair()
        world.loop.runTo(maxOf(world.loop.now + 20 * MINUTE_MS, at("${TODAY}T10:00:00")))
        Convergence(world, checker).check()
        world.loop.runTo(at("${NEXT}T08:30:00"))
        checker.checkQuiet()
        trace.event(world.loop.now, "-", "END", "suite", "-") {
            listOf("result" to if (checker.violations.isEmpty()) "PASS" else "FAIL", "rings" to rings, "stops" to stops)
        }
        return RunResult(NAME, seed, checker.violations, trace.lines)
    }

    private fun settings(): WorldSettings {
        val spread = if (random.chance(25)) 20_000L else 2_000L
        return WorldSettings(
            startUtcMs = at("${EVENING}T21:58:00"),
            clocks = Station.entries.associateWith { ClockError(random.nextLong(-spread, spread + 1), random.nextInt(-50, 51)) },
            profile = badNetwork(),
            snapshotPageRecords = random.nextInt(1, 5),
        )
    }

    private fun badNetwork() = LinkProfile(
        lossPercent = random.nextInt(0, 45),
        duplicatePercent = random.nextInt(0, 35),
        minDelayMs = 5,
        maxDelayMs = random.nextLong(10, 4_000),
    )

    /** Changes of the plan and faults before the alarm. */
    private fun night() = when (random.nextInt(12)) {
        0, 1 -> edit(alarms.random(random), randomTime())
        2 -> skip()
        3 -> race()
        4 -> presence()
        5 -> if (alarms.size > 1) delete(2) else skip()
        6 -> jumpClock(anyNode())
        7 -> partition()
        8 -> powerCycle()
        else -> fault()
    }

    private fun morning() = when (random.nextInt(20)) {
        0, 1, 2, 3 -> press(stop = true)
        4, 5, 6, 7, 8 -> press(stop = false)
        9, 10, 11 -> partition()
        12, 13 -> fault()
        14 -> powerCycle()
        15 -> jumpClock(anyNode())
        16 -> edit(alarms.random(random), randomTime())
        17 -> if (random.nextBoolean()) race() else skip()
        18 -> world.network.profile = badNetwork()
        else -> presence()
    }

    /** A button on a ringing node; sometimes on a node or a date where it must be refused. */
    private fun press(stop: Boolean) {
        val ringing = world.nodes.values.filter { it.player.playing.isNotEmpty() }
        val node = if (ringing.isEmpty() || random.chance(15)) anyNode() else ringing.random(random)
        val playing = node.player.playing.toList()
        val id = if (playing.isEmpty() || random.chance(10)) {
            occ(alarms.random(random), if (random.chance(20)) NEXT else TODAY)
        } else {
            playing.random(random)
        }
        if (random.chance(10)) crash(node)
        if (stop) node.pressStop(id) else node.pressSnooze(id, random.nextInt(1, 901).takeIf { random.chance(80) })
    }

    private fun edit(alarm: Int, time: String) = asOwner { origin ->
        val usual = if (random.chance(50)) PresenceRule.HOME_ONLY else PresenceRule.ALWAYS
        val presence = if (rules.chance(20)) PresenceRule.AWAY_ONLY else usual
        val unknown = if (rules.chance(20)) UnknownPolicy.SILENT else UnknownPolicy.RING
        Input.UpsertAlarm(origin, alarmSpec(Step.SetAlarm(nextRevision(alarm), time, homePresence = presence, unknownPolicy = unknown, alarm = alarm)))
    }

    private fun delete(alarm: Int) = asOwner { Input.DeleteAlarm(it, World.alarmId(alarm), nextRevision(alarm)) }

    private fun skip() = asOwner {
        val alarm = alarms.random(random)
        val date = if (random.chance(70)) TODAY else NEXT
        Input.SkipOccurrence(it, occ(alarm, date), nextRevision(alarm), random.chance(60))
    }

    /** A new plan is lost for a while, so that a Skip or a Stop overtakes it. */
    private fun race() {
        val alarm = alarms.random(random)
        val target = listOf(Station.B, Station.O).random(random)
        world.network.drop(Kind.ALARM_UPSERT, Station.P, target, random.nextInt(1, 6))
        edit(alarm, randomTime())
        if (random.nextBoolean()) asOwner { Input.SkipOccurrence(it, occ(alarm, TODAY), nextRevision(alarm), random.nextBoolean()) }
    }

    private fun presence() = asOwner {
        val now = world.node(Station.P).clock.utcMs
        val status = if (random.nextBoolean()) PresenceStatus.AWAY_CONFIRMED else PresenceStatus.HOME_CONFIRMED
        val source = if (random.nextInt(3) == 0) PresenceSource.MANUAL else PresenceSource.AUTOMATIC
        Input.PresenceUpdate(it, ++presenceSeq, source, PresenceReport(status, now, now + random.nextLong(1, 11) * HOUR_MS))
    }

    private fun partition() {
        val (a, b) = Station.entries.shuffled(random).take(2)
        world.network.setBlocked(a, b, !world.network.isBlocked(a, b))
    }

    private fun powerCycle() {
        val node = anyNode()
        if (node.powered) node.powerOff("random") else node.powerOn()
    }

    private fun fault() {
        val node = anyNode()
        when (random.nextInt(4)) {
            0 -> node.killProcess("random")
            1 -> node.reboot("random")
            else -> crash(node)
        }
    }

    private fun crash(node: SimNode) {
        node.crashPlan = CrashPlan(CrashPoint.entries.random(random), reboot = random.chance(30), skip = random.nextInt(0, 3))
    }

    /** The clock of one node goes wrong and is corrected after a while. */
    private fun jumpClock(node: SimNode) {
        val error = if (random.chance(65)) random.nextLong(10_000, 12 * HOUR_MS) else -random.nextLong(10_000, 2 * HOUR_MS)
        node.setClock(world.loop.now + error)
        val mark = ++jumpCount
        jumps[node.station] = mark
        world.loop.after(random.nextLong(MINUTE_MS, 30 * MINUTE_MS)) { if (jumps[node.station] == mark) correct(node.station) }
    }

    private fun correct(station: Station) {
        jumps.remove(station)
        world.node(station).setClock(world.loop.now + random.nextLong(-1_000, 1_001))
    }

    private fun cloudFault() {
        val station = Station.entries.random(cloud)
        if (cloud.chance(30)) world.relay.setOffline(station, !world.relay.isOffline(station))
    }

    private fun repair() {
        world.network.profile = LinkProfile(minDelayMs = 5, maxDelayMs = 100)
        world.nodes.values.forEach { it.crashPlan = null }
        jumps.keys.toList().sorted().forEach(::correct)
        for (a in Station.entries) for (b in Station.entries.filter { it > a }) world.network.setBlocked(a, b, false)
        Station.entries.forEach { world.relay.setOffline(it, false) }
        if (hasCloud && cloud.chance(40)) {
            val away = Station.entries.random(cloud)
            (Station.entries - away).forEach { world.network.setBlocked(away, it, true) }
        }
        world.network.drop(Kind.ALARM_UPSERT, Station.P, Station.B, 0)
        world.network.drop(Kind.ALARM_UPSERT, Station.P, Station.O, 0)
        world.nodes.values.forEach { it.powerOn() }
    }

    private fun asOwner(input: (Origin.Local) -> Input) {
        world.node(Station.P).userAction(Authority.AUTHORIZED, input)
    }

    private fun nextRevision(alarm: Int): Long =
        (world.node(Station.P).state.alarms[World.alarmId(alarm)]?.latestRevision ?: FIRST_REVISION) + 1

    /** 06:30 to 07:39: around the first time, so that an edit may come after a start or a Stop. */
    private fun randomTime(): String = "%02d:%02d".format(Locale.ROOT, if (random.nextBoolean()) 6 else 7, random.nextInt(0, 40)).let {
        if (it < "06:30") "07:00" else it
    }

    private fun anyNode() = world.nodes.values.random(random)

    private fun occ(alarm: Int, date: String) = OccurrenceId(World.alarmId(alarm), LocalDate.parse(date))

    companion object {
        const val NAME = "reliability"

        // Two work days in a row, Wednesday and Thursday.
        private const val EVENING = "2026-12-29"
        private const val TODAY = "2026-12-30"
        private const val NEXT = "2026-12-31"
        private const val FIRST_REVISION = 41L
        private const val MINUTE_MS = 60_000L
        private const val HOUR_MS = 60 * MINUTE_MS
    }
}
