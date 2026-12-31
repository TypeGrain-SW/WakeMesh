package dev.wakemesh.simulator.check

import dev.wakemesh.domain.model.ArmState
import dev.wakemesh.domain.model.Phase
import dev.wakemesh.simulator.World
import dev.wakemesh.simulator.net.Station
import dev.wakemesh.simulator.node.DeliveryPolicy

/** Rules that hold once all nodes are on, connected and had time to synchronize (R2, R3, R4). */
class Convergence(private val world: World, private val checker: InvariantChecker) {
    fun check() {
        checker.checkQuiet()
        schedules()
        outcomes()
        delivery()
        readiness()
    }

    private fun schedules() {
        val author = world.node(Station.P)
        for (node in world.nodes.values - author) {
            for ((id, record) in author.state.alarms) {
                val known = node.state.alarms[id]
                val concerned = record.spec?.target(node.station.id) != null || known != null
                if (concerned && known?.revision != record.revision && !(record.deleted && known?.deleted == true)) {
                    checker.fail("R2", node, "${world.alias(id)} stays at revision ${known?.revision}, the author has ${record.revision}")
                }
            }
        }
    }

    private fun outcomes() {
        val ids = world.nodes.values.flatMap { it.state.occurrences.keys }.distinct()
        for (id in ids) {
            val known = world.nodes.mapNotNull { (station, node) -> node.state.occurrences[id]?.let { station to it } }
            for ((station, occurrence) in known) {
                val dismissed = occurrence.phase == Phase.DISMISSED
                if (dismissed != id in checker.stops && (dismissed || id !in checker.falseStops)) {
                    val text = if (dismissed) "is DISMISSED, but nobody pressed Stop" else "is ${occurrence.phase} after Stop on another node"
                    checker.failOutcome("R3", world.node(station), id, "${world.alias(id)} $text")
                }
            }
            val open = known.filter { it.second.phase != Phase.DISMISSED }
            for (sameRevision in open.groupBy { it.second.planRevision }.values) {
                val snoozes = sameRevision.map { (_, it) -> it.snooze?.let { s -> s.round to s.resumeUtcMs } }.distinct()
                if (snoozes.size > 1 && id !in checker.doubtfulSnoozes) {
                    checker.failOutcome("R3", world.node(sameRevision[0].first), id, "${world.alias(id)} has different snoozes: $snoozes")
                }
            }
        }
    }

    private fun delivery() {
        for (node in world.nodes.values) {
            val waiting = node.disk.image.outbox.values.filter { DeliveryPolicy.isAction(it.payload.kind) || DeliveryPolicy.isSchedule(it.payload.kind) }
            if (waiting.isNotEmpty()) checker.fail("R4", node, "undelivered after the network returned: ${waiting.map { it.payload.kind }}")
            for (occurrence in node.state.occurrences.values) {
                val unconfirmed = occurrence.delivery?.unconfirmed.orEmpty()
                if (occurrence.phase == Phase.DISMISSED && unconfirmed.isNotEmpty() && occurrence.id !in checker.falseStops) {
                    for (peer in unconfirmed.mapNotNull(Station::of)) {
                        // A peer without this date in its plan refuses the Stop for good. The warning
                        // then stays: it is needless, but it hides no risk.
                        val phase = world.node(peer).state.occurrences[occurrence.id]?.phase ?: continue
                        // The same for a Snooze made here that the peer refused before it got the Stop.
                        if (phase == Phase.DISMISSED && !checker.isStop(occurrence.delivery?.messageId)) continue
                        val text = "Stop of ${world.alias(occurrence.id)} is still unconfirmed by $peer"
                        checker.failOutcome("R4", node, occurrence.id, text, holder = world.node(peer))
                    }
                }
            }
        }
    }

    /** The author must see the readiness of the nearest signal on every target. */
    private fun readiness() {
        val author = world.node(Station.P)
        val next = author.state.occurrences.values
            .filter { it.baseUtcMs > author.clock.utcMs && it.phase != Phase.SKIPPED }
            .groupBy { it.id.alarmId }
            .mapNotNull { (_, future) -> future.minByOrNull { it.baseUtcMs } }
        for (occurrence in next) {
            val missing = occurrence.targets.values.filter { it.armState != ArmState.ARMED }.map { Station.alias(it.deviceId) }
            if (missing.isNotEmpty()) checker.fail("R2", author, "no ARMED receipt for ${world.alias(occurrence.id)} from $missing")
        }
    }
}
