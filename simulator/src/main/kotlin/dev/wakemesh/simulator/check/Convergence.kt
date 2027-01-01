package dev.wakemesh.simulator.check

import dev.wakemesh.delivery.DeliveryPolicy
import dev.wakemesh.domain.model.ArmState
import dev.wakemesh.domain.model.Phase
import dev.wakemesh.simulator.World
import dev.wakemesh.simulator.net.Station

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
                val stopped = checker.stops[id]
                // A Stop of a revision before the last move is about another ring (ADR-002, issue 10).
                val expected = stopped != null && (dismissed || stopped >= occurrence.movedRevision)
                if (dismissed != expected && (dismissed || id !in checker.falseStops)) {
                    val text = if (dismissed) "is DISMISSED, but nobody pressed Stop" else "is ${occurrence.phase} after Stop on another node"
                    checker.fail("R3", world.node(station), "${world.alias(id)} $text")
                }
            }
            val open = known.filter { it.second.phase != Phase.DISMISSED }
            for (sameRevision in open.groupBy { it.second.planRevision }.values) {
                val snoozes = sameRevision.map { (_, it) -> it.snooze?.let { s -> Triple(s.round, s.resumeUtcMs, s.fromOffsetSec) } }.distinct()
                if (snoozes.size > 1 && id !in checker.doubtfulSnoozes) {
                    checker.fail("R3", world.node(sameRevision[0].first), "${world.alias(id)} has different snoozes: $snoozes")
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
                        val other = world.node(peer).state.occurrences[occurrence.id] ?: continue
                        val phase = other.phase
                        // The same when the peer already follows a later time: the Stop is not about it.
                        if (other.movedRevision > (occurrence.dismissal?.planRevision ?: 0)) continue
                        // The same for a Snooze made here that the peer refused before it got the Stop.
                        if (phase == Phase.DISMISSED && !checker.isStop(occurrence.delivery?.messageId)) continue
                        val text = "Stop of ${world.alias(occurrence.id)} is still unconfirmed by $peer"
                        checker.fail("R4", node, text)
                    }
                }
            }
        }
    }

    /** The author must see the readiness of the nearest signal on every target. A date that it has stopped gives none. */
    private fun readiness() {
        val author = world.node(Station.P)
        val next = author.state.occurrences.values
            .filter { it.baseUtcMs > author.clock.utcMs && it.phase != Phase.SKIPPED && it.phase != Phase.DISMISSED }
            .groupBy { it.id.alarmId }
            .mapNotNull { (_, future) -> future.minByOrNull { it.baseUtcMs } }
        for (occurrence in next) {
            // The Stop of a false ring is final only on the author: the stations still wait for that date and announce it.
            val othersAreEarlier = author.state.occurrences.values.any {
                it.id.alarmId == occurrence.id.alarmId && it.phase == Phase.DISMISSED &&
                    it.baseUtcMs > author.clock.utcMs && it.baseUtcMs < occurrence.baseUtcMs
            }
            val due = occurrence.targets.values.filter { !othersAreEarlier || it.deviceId == author.station.id }
            val missing = due.filter { it.armState != ArmState.ARMED }.map { Station.alias(it.deviceId) }
            if (missing.isNotEmpty()) checker.fail("R2", author, "no ARMED receipt for ${world.alias(occurrence.id)} from $missing")
        }
    }
}
