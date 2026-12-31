package dev.wakemesh.simulator.node

import dev.wakemesh.delivery.DeliveryPolicy
import dev.wakemesh.delivery.ack
import dev.wakemesh.delivery.occurrenceId
import dev.wakemesh.delivery.originalResult
import dev.wakemesh.delivery.toAck
import dev.wakemesh.delivery.toInput
import dev.wakemesh.delivery.toPayload
import dev.wakemesh.domain.model.DeviceId
import dev.wakemesh.domain.model.Effect
import dev.wakemesh.domain.model.Input
import dev.wakemesh.domain.model.MessageId
import dev.wakemesh.domain.model.Origin
import dev.wakemesh.domain.model.Outbound
import dev.wakemesh.domain.model.Phase
import dev.wakemesh.domain.model.Reply
import dev.wakemesh.domain.model.ResultCode
import dev.wakemesh.protocol.AckReason
import dev.wakemesh.protocol.AckResult
import dev.wakemesh.protocol.DecodeResult
import dev.wakemesh.protocol.EncodeResult
import dev.wakemesh.protocol.EnvelopeHeader
import dev.wakemesh.protocol.Freshness
import dev.wakemesh.protocol.Kind
import dev.wakemesh.protocol.Payload
import dev.wakemesh.protocol.checkFreshness
import dev.wakemesh.protocol.v1.Ack
import dev.wakemesh.protocol.v1.Envelope
import dev.wakemesh.simulator.World
import dev.wakemesh.simulator.net.Frame
import dev.wakemesh.simulator.net.Station

/**
 * Outbox and inbound checks of one node. Delivery is at least once until the deadline: an entry
 * leaves the Outbox on a final answer only, FAILED is retried. While there is no link the entries
 * wait, and a new link sends them at once.
 */
class Messenger(private val node: SimNode) {
    private val world = node.world
    val sync = SyncService(node, this)

    /** Volatile: current retry loop of every entry. */
    private val loops = HashMap<OutboxKey, Int>()
    private var loopCounter = 0

    /** Bytes of the last attempt: a retry in the same epoch is the same frame. */
    private val encoded = HashMap<OutboxKey, Pair<Long, ByteArray>>()

    /** Peers whose clock is ahead of ours, to report the change and not every message. */
    private val ahead = HashSet<DeviceId>()

    fun reset() {
        loops.clear()
        encoded.clear()
        ahead.clear()
        sync.reset()
    }

    fun onLinkUp(peer: Station) = node.guarded {
        node.disk.image.outbox.values.filter { it.key.recipient == peer.id }
            .sortedBy { if (DeliveryPolicy.isAction(it.payload.kind)) 0 else 1 }
            .forEach { start(it.key) }
        sync.request(peer.id, "link-up")
    }

    /** Stores the message for every recipient in one transaction, then sends. */
    fun enqueue(effect: Effect.Broadcast, corr: String) {
        val now = node.clock.utcMs
        val expires = DeliveryPolicy.expiresUtcMs(effect.message, node.state, now)
        val payload = effect.message.toPayload(node.state.household.ownerId)
        enqueue(effect.messageId, effect.recipients, payload, expires, corr)
        when (val message = effect.message) {
            is Outbound.Stop -> watchDelivery(effect.messageId, message.occurrenceId.let(node::alias))
            is Outbound.Snooze -> watchDelivery(effect.messageId, message.occurrenceId.let(node::alias))
            else -> Unit
        }
    }

    fun enqueue(id: MessageId, recipients: Set<DeviceId>, payload: Payload, expiresUtcMs: Long, corr: String) {
        val entries = recipients.sortedBy { it.value }.map {
            OutboxEntry(OutboxKey(id, it), payload, node.clock.utcMs, expiresUtcMs, corr)
        }
        if (payload is Payload.AlarmArmed) recipients.forEach { dropReceipts(it, payload.message.occurrenceId) }
        node.disk.putOutbox(entries)
        entries.forEach { start(it.key) }
    }

    fun enqueueStatus(peer: DeviceId, payload: Payload, corr: String) =
        enqueue(newId(), setOf(peer), payload, node.clock.utcMs + DeliveryPolicy.STATUS_TTL_MS, corr)

    private fun start(key: OutboxKey) {
        val loop = ++loopCounter
        loops[key] = loop
        attempt(key, loop, number = 0)
    }

    private fun attempt(key: OutboxKey, loop: Int, number: Int) {
        if (loops[key] != loop) return
        val entry = node.disk.image.outbox[key] ?: return
        val peer = Station.of(key.recipient)
        if (peer == null || node.clock.utcMs >= entry.expiresUtcMs) {
            node.trace("OUTBOX_EXPIRED", "deadline", entry.corr) { listOf("kind" to entry.payload.kind, "to" to peer) }
            drop(key)
            if (needsResync(entry.payload.kind) || entry.payload.kind == Kind.ALARM_ARMED) sync.request(key.recipient, "expired")
            return
        }
        // Without a link the entry waits for the next one.
        if (!world.network.isUp(node.station, peer)) return
        transmit(peer, key.messageId, entry.payload, entry.sentUtcMs, entry.expiresUtcMs, entry.corr, number)
        node.later(DeliveryPolicy.retryDelayMs(number, world.jitter::nextLong)) { attempt(key, loop, number + 1) }
    }

    /** The epoch is current at every attempt: a member keeps its messages after a change of the group. */
    private fun transmit(peer: Station, id: MessageId, payload: Payload, sent: Long, expires: Long, corr: String, number: Int) {
        val epoch = node.state.household.membershipEpoch
        val key = OutboxKey(id, peer.id)
        val known = encoded[key]?.takeIf { it.first == epoch }?.second
        val bytes = known ?: encode(EnvelopeHeader(World.GROUP_ID, node.station.id.value, peer.id.value, id.value, epoch, sent, expires), payload)
        if (bytes == null) return
        if (known == null && key in loops) encoded[key] = epoch to bytes
        world.observer.frameSent(node, payload, bytes)
        val fate = world.network.send(Frame(node.station, peer, payload.kind, corr, bytes))
        node.trace("SEND", if (number == 0) "first" else "retry", corr) {
            listOf("kind" to payload.kind, "to" to peer, "attempt" to number, "fate" to fate, "bytes" to bytes.size)
        }
    }

    private fun encode(header: EnvelopeHeader, payload: Payload): ByteArray? = when (val result = world.codec.encode(header, payload)) {
        is EncodeResult.Encoded -> result.bytes
        is EncodeResult.Rejected -> {
            world.observer.problem(node, "cannot encode ${payload.kind}: ${result.error}")
            null
        }
    }

    /** [frame] came over the authenticated channel of [Frame.from]. */
    fun receive(frame: Frame) = node.guarded {
        when (val decoded = world.codec.decode(frame.bytes)) {
            is DecodeResult.Rejected -> {
                node.trace("REFUSED", "invalid-frame", frame.corr) { listOf("error" to decoded.error.code, "field" to decoded.error.field) }
                val id = decoded.error.messageId
                val reason = decoded.error.ackReason
                if (id != null && reason != null) {
                    reply(frame, Payload.Error(ack(MessageId(id), AckResult.REJECTED, reason)))
                }
            }
            is DecodeResult.Decoded -> accept(frame, decoded.envelope, decoded.payload)
        }
    }

    private fun accept(frame: Frame, envelope: Envelope, payload: Payload) {
        val genuine = envelope.senderId == frame.from.id.value && envelope.recipientId == node.station.id.value &&
            envelope.groupId == World.GROUP_ID
        if (!genuine) return node.trace("REFUSED", "foreign-envelope", frame.corr) { emptyList() }
        node.trace("RECEIVE", "network", frame.corr) { listOf("kind" to payload.kind, "from" to frame.from) }
        val id = MessageId(envelope.messageId)
        val refusal = refusal(envelope)
        if (refusal != null) {
            node.trace("REFUSED", refusal.name, frame.corr) { listOf("kind" to payload.kind, "from" to frame.from) }
            if (DeliveryPolicy.needsAck(payload.kind)) reply(frame, Payload.Ack(ack(id, AckResult.REJECTED, refusal)))
            return
        }
        val origin = Origin.Remote(DeviceId(envelope.senderId), id, envelope.membershipEpoch, envelope.sentUtcMs)
        when (payload) {
            is Payload.Ack -> onAck(origin, payload.message, frame.corr)
            is Payload.Error -> onAck(origin, payload.message, frame.corr)
            else -> reply(frame, Payload.Ack(handle(origin, payload, frame.corr).toAck(id)))
        }
    }

    /**
     * Deadline and membership. A sender clock ahead of ours is only reported: refusing a Stop or a
     * plan because of it could cost more than applying it (RFC section 6, ADR-003).
     */
    private fun refusal(envelope: Envelope): AckReason? {
        val household = node.state.household
        if (DeviceId(envelope.senderId) !in household.members) return AckReason.FORBIDDEN
        if (envelope.membershipEpoch < household.membershipEpoch) return AckReason.WRONG_EPOCH
        val freshness = checkFreshness(envelope, node.clock.utcMs)
        if (freshness == Freshness.EXPIRED) return AckReason.EXPIRED
        val sender = DeviceId(envelope.senderId)
        if (freshness == Freshness.FRESH) {
            ahead -= sender
        } else if (ahead.add(sender)) {
            node.trace("CLOCK_SKEW", "sender-ahead", "-") { listOf("from" to Station.alias(sender)) }
        }
        return null
    }

    private fun handle(origin: Origin.Remote, payload: Payload, corr: String): Reply = when (payload) {
        is Payload.SyncRequest -> sync.onRequest(origin.senderId, corr)
        is Payload.Snapshot -> sync.onPage(origin, payload.message, corr)
        is Payload.AlarmTriggered -> {
            val known = node.state.occurrences[occurrenceId(payload.message.occurrenceId)]
            // The peer rings although this node knows the Stop: exchange the outcomes.
            if (known?.phase == Phase.DISMISSED) sync.request(origin.senderId, "rings-after-stop")
            ACCEPTED
        }
        else -> payload.toInput(origin)?.let { input ->
            node.apply(input, "network", corr).also { if (input is Input.UpsertAlarm) onPlan(input, it) }
        } ?: ACCEPTED
    }

    /** A plan that arrives after its start time may already be stopped or snoozed elsewhere. */
    private fun onPlan(input: Input.UpsertAlarm, reply: Reply) {
        val started = input.stamps.any { it.baseUtcMs <= node.clock.utcMs }
        if (reply.code == ResultCode.APPLIED && started) sync.requestAll("late-plan")
    }

    private fun onAck(origin: Origin.Remote, ack: Ack, corr: String) {
        val key = OutboxKey(MessageId(ack.inReplyTo), origin.senderId)
        val entry = node.disk.image.outbox[key] ?: return
        val result = ack.originalResult()
        val kind = entry.payload.kind
        if (result == ResultCode.FAILED) return
        // By our clock the action is still valid, so the clock of the peer is wrong: it may be corrected.
        if (DeliveryPolicy.isAction(kind) && ack.reason == AckReason.EXPIRED.name) return
        if (DeliveryPolicy.isAction(kind)) node.apply(Input.PeerAck(origin, key.messageId, result), "ack", corr)
        drop(key)
        if (result == ResultCode.REJECTED) {
            node.trace("REJECTED_BY_PEER", ack.reason, corr) { listOf("kind" to kind, "from" to Station.alias(origin.senderId)) }
            if (needsResync(kind)) node.later(RESYNC_MS) { sync.request(origin.senderId, "rejected") }
        }
    }

    private fun needsResync(kind: Kind) = DeliveryPolicy.isAction(kind) || DeliveryPolicy.isSchedule(kind)

    private fun reply(frame: Frame, payload: Payload) {
        val now = node.clock.utcMs
        if (!world.network.isUp(node.station, frame.from)) return
        transmit(frame.from, newId(), payload, now, now + DeliveryPolicy.STATUS_TTL_MS, frame.corr, number = 0)
    }

    private fun drop(key: OutboxKey) {
        loops.remove(key)
        encoded.remove(key)
        node.disk.removeOutbox(listOf(key))
    }

    fun dropFor(peer: DeviceId, kind: Kind) = node.disk.image.outbox.values
        .filter { it.key.recipient == peer && it.payload.kind == kind }
        .forEach { drop(it.key) }

    /** Only the last receipt of an occurrence matters. */
    private fun dropReceipts(peer: DeviceId, occurrenceId: String) = node.disk.image.outbox.values
        .filter { it.key.recipient == peer && (it.payload as? Payload.AlarmArmed)?.message?.occurrenceId == occurrenceId }
        .forEach { drop(it.key) }

    fun newId() = MessageId(world.ids.nextUuid())

    private fun watchDelivery(id: MessageId, occurrence: String) = node.later(DeliveryPolicy.PARTIAL_AFTER_MS) {
        val delivery = node.state.occurrences.values.firstNotNullOfOrNull { it.delivery?.takeIf { d -> d.messageId == id } }
        if (delivery != null && delivery.unconfirmed.isNotEmpty()) {
            node.trace("PARTIAL_DELIVERY", "no-answer", id.value) {
                listOf("occ" to occurrence, "mayStillRing" to delivery.unconfirmed.map(Station::alias).sorted())
            }
        }
    }

    companion object {
        val ACCEPTED = Reply(ResultCode.APPLIED)
        private const val RESYNC_MS = 60_000L
    }
}
