package dev.wakemesh.domain.engine

import dev.wakemesh.domain.model.DeviceId
import dev.wakemesh.domain.model.Effect
import dev.wakemesh.domain.model.Input
import dev.wakemesh.domain.model.Origin
import dev.wakemesh.domain.model.Outbound
import dev.wakemesh.domain.model.ResultCode
import dev.wakemesh.domain.model.Transition

/** Message in flight between two nodes. */
data class Packet(val from: DeviceId, val to: DeviceId, val sentUtcMs: Long, val effect: Effect.Broadcast)

/** Three nodes on one virtual time with a lossy network in between. */
class TestMesh(start: Long) {
    val nodes = listOf(P, B, O).associateWith { TestNode(it, FakeClock(start)) }
    val p = nodes.getValue(P)
    val b = nodes.getValue(B)
    val o = nodes.getValue(O)
    val offline = mutableSetOf<DeviceId>()
    val inFlight = mutableListOf<Packet>()
    private val taken = HashMap<DeviceId, Int>()

    fun collect() {
        nodes.values.forEach { node ->
            node.sent.drop(taken[node.id] ?: 0).forEach { effect ->
                effect.recipients.forEach { inFlight += Packet(node.id, it, node.clock.utcMs, effect) }
            }
            taken[node.id] = node.sent.size
        }
    }

    /** Delivers everything that can be delivered; packets for offline nodes stay in the Outbox. */
    fun deliver() {
        do {
            collect()
            val ready = inFlight.filter { it.from !in offline && it.to !in offline }
            inFlight.removeAll(ready)
            ready.forEach { hand(it) }
        } while (ready.isNotEmpty())
    }

    /** Hands one copy over; the ACK returns only when both nodes are online. */
    fun hand(packet: Packet): Transition? {
        val receiver = nodes.getValue(packet.to)
        val origin = Origin.Remote(packet.from, packet.effect.messageId, HOUSEHOLD.membershipEpoch, packet.sentUtcMs)
        val transition = receiver.apply(toInput(origin, packet.effect.message) ?: return null)
        val code = transition.reply.let { if (it.code == ResultCode.DUPLICATE) it.original!! else it.code }
        if (packet.from !in offline) {
            val ack = Origin.Remote(packet.to, origin.messageId, HOUSEHOLD.membershipEpoch, receiver.clock.utcMs)
            nodes.getValue(packet.from).apply(Input.PeerAck(ack, origin.messageId, code))
        }
        return transition
    }

    /** Moves the time of all nodes that are switched on. */
    fun runTo(target: Long, off: Set<DeviceId> = emptySet()) {
        val running = nodes.values.filter { it.id !in off }
        while (true) {
            val next = running.flatMap { it.timers.values }.filter { it <= target }.minOrNull() ?: break
            running.forEach { it.runTo(maxOf(next, it.clock.utcMs)) }
            deliver()
        }
        running.forEach { it.runTo(target) }
        deliver()
    }

    private fun toInput(origin: Origin.Remote, message: Outbound): Input? = when (message) {
        is Outbound.Upsert -> Input.UpsertAlarm(origin, message.spec, message.stamps)
        is Outbound.Delete -> Input.DeleteAlarm(origin, message.alarmId, message.revision)
        is Outbound.Skip -> Input.SkipOccurrence(origin, message.occurrenceId, message.revision, message.skip)
        is Outbound.Stop -> Input.RemoteStop(origin, message.occurrenceId, message.planRevision, message.round)
        is Outbound.Snooze -> with(message) {
            Input.RemoteSnooze(origin, occurrenceId, planRevision, round, resumeUtcMs, fromOffsetSec)
        }
        is Outbound.Armed ->
            Input.PeerArmed(origin, message.occurrenceId, message.planRevision, message.round, message.triggerUtcMs)
        is Outbound.Presence -> Input.PresenceUpdate(origin, message.seq, message.source, message.report)
        is Outbound.Triggered -> null
    }
}
