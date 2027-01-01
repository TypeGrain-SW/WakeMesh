package dev.wakemesh.delivery

import dev.wakemesh.domain.model.DeviceId
import dev.wakemesh.domain.model.Effect
import dev.wakemesh.domain.model.Input
import dev.wakemesh.domain.model.MessageId
import dev.wakemesh.domain.model.OccurrenceId
import dev.wakemesh.domain.model.Origin
import dev.wakemesh.domain.model.Outbound
import dev.wakemesh.domain.model.Phase
import dev.wakemesh.domain.model.PresenceSource
import dev.wakemesh.domain.model.Reply
import dev.wakemesh.domain.model.ResultCode
import dev.wakemesh.protocol.AckReason
import dev.wakemesh.protocol.AckResult
import dev.wakemesh.protocol.DecodeResult
import dev.wakemesh.protocol.Freshness
import dev.wakemesh.protocol.Kind
import dev.wakemesh.protocol.Payload
import dev.wakemesh.protocol.WireError
import dev.wakemesh.protocol.checkFreshness
import dev.wakemesh.protocol.v1.Ack
import dev.wakemesh.protocol.v1.DeviceStatus
import dev.wakemesh.protocol.v1.Envelope

/**
 * Outbox and inbound checks of one node. Delivery is at least once until the deadline: an entry
 * leaves the Outbox on a final answer only, FAILED is retried. While there is no link the entries
 * wait, and a new link sends them at once. With a mailbox they go there instead, each only once.
 */
class Messenger(private val node: DeliveryNode, snapshotPageRecords: Int) {
    val sync = SyncService(node, this, snapshotPageRecords)
    val plans = PlanConfirmations()
    val presence = PresenceConfirmations()

    /** Volatile: current retry loop of every entry. */
    private val loops = HashMap<MessageKey, Int>()
    private var loopCounter = 0

    /** Bytes of the last attempt: a retry in the same epoch is the same frame. */
    private val encoded = HashMap<MessageKey, Pair<Long, ByteArray>>()

    /** What is in the mailbox of the recipient, with the epoch of the frame. */
    private val posted = HashMap<MessageKey, Long>()

    /** Sent over the connection that is there now. */
    private val sentDirectly = HashSet<MessageKey>()

    /** Monotonic time. */
    private var lossPauseUntil = 0L
    private var isLossWaiting = false

    /** Peers whose clock is ahead of ours, to report the change and not every message. */
    private val ahead = HashSet<DeviceId>()

    /** Peers that get the status again after a pause. One pause for each, however many were refused. */
    private val statusRepeats = HashSet<DeviceId>()

    /** The same for the presence of the owner. */
    private val presenceRepeats = HashSet<DeviceId>()

    /** The process of the node ends. What is in the queue stays there. */
    fun reset() {
        loops.clear()
        encoded.clear()
        posted.clear()
        sentDirectly.clear()
        lossPauseUntil = 0L
        isLossWaiting = false
        ahead.clear()
        statusRepeats.clear()
        presenceRepeats.clear()
        plans.reset()
        presence.reset()
        sync.reset()
    }

    suspend fun onLinkUp(peer: DeviceId) {
        // The node sends the present one.
        dropFor(peer, Kind.DEVICE_STATUS)
        node.queue.all().filter { it.key.recipient == peer }
            .sortedBy { if (DeliveryPolicy.isAction(it.payload.kind)) 0 else 1 }
            .forEach { start(it.key) }
        sync.request(peer, "link-up")
    }

    /**
     * The mailboxes can be used from now on: after the start of the process, because the owner has turned the cloud on,
     * or after a change of the composition, when the node has dropped the frames that the relay did not have yet. Not
     * for every new connection to the relay.
     */
    suspend fun onMailboxes() = mailboxPeers().forEach { onMailbox(it) }

    /** See [onMailboxes], for one [peer] without a connection. */
    suspend fun onMailbox(peer: DeviceId) {
        postAll(peer)
        sync.request(peer, "mailbox")
    }

    /**
     * Messages for this node were lost in its mailbox. Everybody is asked, because nobody knows who sent them. At most
     * once in [DeliveryPolicy.MAILBOX_LOSS_PAUSE_MS]: a later loss waits for the end of the pause, only in memory.
     */
    suspend fun onMailboxLoss() {
        val wait = lossPauseUntil - node.monotonicMs
        if (wait > 0) {
            if (!isLossWaiting) node.later(wait) {
                isLossWaiting = false
                onMailboxLoss()
            }
            isLossWaiting = true
            return
        }
        lossPauseUntil = node.monotonicMs + DeliveryPolicy.MAILBOX_LOSS_PAUSE_MS
        val peers = node.state.household.members.filter { it != node.state.self && hasMailbox(it) }
        peers.sortedBy { it.value }.forEach { sync.request(it, "mailbox-loss", isLost = true) }
    }

    private fun mailboxPeers() = node.state.household.members
        .filter { it != node.state.self && !node.isConnected(it) && hasMailbox(it) }.sortedBy { it.value }

    /** Also what is there already: [peer] may have lost it. */
    private suspend fun postAll(peer: DeviceId) = postAgain(node.queue.all().filter { it.key.recipient == peer })

    /**
     * The mailbox of [peer] may have lost them. Only what a comparison does not send anyway: two requests that wait for
     * their answers would call each other for ever.
     */
    internal suspend fun postCommands(peer: DeviceId) =
        postAgain(node.queue.all().filter { it.key.recipient == peer && needsResync(it.payload.kind) })

    private suspend fun postAgain(waiting: List<QueuedMessage>) {
        posted -= waiting.map { it.key }.toSet()
        waiting.sortedBy { if (DeliveryPolicy.isAction(it.payload.kind)) 0 else 1 }.forEach { start(it.key) }
    }

    /** A removed station has no access any more. */
    private fun hasMailbox(peer: DeviceId) = peer in node.state.household.members && node.hasMailbox(peer)

    internal fun isReachable(peer: DeviceId) = node.isConnected(peer) || hasMailbox(peer)

    /** Of a message that tells the present state. */
    internal fun lifetimeMs(peer: DeviceId) =
        if (!node.isConnected(peer) && hasMailbox(peer)) DeliveryPolicy.MAILBOX_TTL_MS else DeliveryPolicy.STATUS_TTL_MS

    /** Forgets what nobody can use any more. For the time without connections: otherwise every attempt looks itself. */
    suspend fun sweep() {
        val members = node.state.household.members
        val useless = node.queue.all().filter { it.key.recipient !in members || it.expiresUtcMs <= node.utcMs }
        useless.forEach { giveUp(it) }
        plans.retain(members)
        presence.retain(members)
        useless.filter { isMissed(it.payload.kind) }.map { it.key.recipient }.distinct().forEach { sync.request(it, "expired") }
        useless.filter { it.payload.kind == Kind.PRESENCE_UPDATE }.map { it.key.recipient }.distinct().forEach { sync.sendPresence(it, "expired") }
    }

    /** Replaces a status that [peer] has not confirmed yet. Without a way to the peer nothing is sent: the next connection needs a new status. */
    suspend fun sendStatus(peer: DeviceId, status: DeviceStatus) {
        dropFor(peer, Kind.DEVICE_STATUS)
        if (isReachable(peer)) enqueueStatus(peer, Payload.DeviceStatus(status), "status")
    }

    /** Stores the message for every recipient in one transaction, then sends. */
    suspend fun enqueue(effect: Effect.Broadcast, corr: String) {
        val now = node.utcMs
        val expires = DeliveryPolicy.expiresUtcMs(effect.message, node.state, now)
        val payload = effect.message.toPayload(node.state.household.ownerId)
        (effect.message as? Outbound.Presence)?.takeIf { it.source == PresenceSource.MANUAL }
            ?.let { presence.onChanged(effect.recipients, it.seq) }
        enqueue(effect.messageId, effect.recipients, payload, expires, corr)
        when (val message = effect.message) {
            is Outbound.Stop -> watchDelivery(effect.messageId, message.occurrenceId)
            is Outbound.Snooze -> watchDelivery(effect.messageId, message.occurrenceId)
            else -> Unit
        }
    }

    private suspend fun enqueue(id: MessageId, recipients: Set<DeviceId>, payload: Payload, expiresUtcMs: Long, corr: String) {
        val entries = recipients.sortedBy { it.value }.map {
            val isState = !DeliveryPolicy.isAction(payload.kind) && !DeliveryPolicy.isSchedule(payload.kind)
            val expires = if (isState) maxOf(expiresUtcMs, node.utcMs + lifetimeMs(it)) else expiresUtcMs
            QueuedMessage(MessageKey(id, it), payload, node.utcMs, expires, corr)
        }
        if (payload is Payload.AlarmArmed) recipients.forEach { dropReceipts(it, payload.message.occurrenceId, except = id) }
        node.queue.put(entries)
        entries.forEach { start(it.key) }
    }

    internal suspend fun enqueueStatus(peer: DeviceId, payload: Payload, corr: String): MessageId {
        val id = node.newId()
        enqueue(id, setOf(peer), payload, node.utcMs + lifetimeMs(peer), corr)
        return id
    }

    private suspend fun start(key: MessageKey) {
        val loop = ++loopCounter
        loops[key] = loop
        attempt(key, loop, number = 0)
    }

    private suspend fun attempt(key: MessageKey, loop: Int, number: Int) {
        if (loops[key] != loop) return
        val entry = node.queue.find(key) ?: return
        if (node.utcMs >= entry.expiresUtcMs) {
            node.trace("OUTBOX_EXPIRED", "deadline", entry.corr) { listOf("kind" to entry.payload.kind, "to" to key.recipient) }
            giveUp(entry)
            if (isMissed(entry.payload.kind)) sync.request(key.recipient, "expired")
            if (entry.payload.kind == Kind.PRESENCE_UPDATE) sync.sendPresence(key.recipient, "expired")
            return
        }
        val isConnected = node.isConnected(key.recipient)
        // The peer may have taken the copy from its mailbox and answered over the connection that broke.
        if (!isConnected && sentDirectly.remove(key)) posted.remove(key)
        // An action takes both ways at once: a connection may be dead without knowing it (RFC section 9).
        if (hasMailbox(key.recipient) && (!isConnected || DeliveryPolicy.isAction(entry.payload.kind))) post(entry, loop, number)
        // Without a link the entry waits for the next one.
        if (!isConnected) return
        sentDirectly += key
        transmit(entry, number)
        node.later(DeliveryPolicy.retryDelayMs(number, node::jitter)) { attempt(key, loop, number + 1) }
    }

    private fun post(entry: QueuedMessage, loop: Int, number: Int) {
        val epoch = node.state.household.membershipEpoch
        if (posted[entry.key] != epoch) {
            bytesOf(entry)?.let {
                posted[entry.key] = epoch
                node.post(entry, it)
            }
        }
        // The connection has its own repetitions. They also look at the deadline.
        if (node.isConnected(entry.key.recipient)) return
        val pause = if (posted[entry.key] == epoch) entry.expiresUtcMs - node.utcMs else DeliveryPolicy.MAILBOX_RETRY_MS
        node.later(pause) { attempt(entry.key, loop, number + 1) }
    }

    /** The answer of the peer asks for the same message once more. A connection repeats it anyway. */
    private fun postAgainLater(key: MessageKey) {
        if (key !in posted) return
        node.later(DeliveryPolicy.MAILBOX_RETRY_MS) { if (posted.remove(key) != null && !node.isConnected(key.recipient)) start(key) }
    }

    private fun transmit(message: QueuedMessage, number: Int) {
        bytesOf(message)?.let { node.send(message, it, number) }
    }

    /** The epoch is current at every attempt: a member keeps its messages after a change of the group. */
    private fun bytesOf(message: QueuedMessage): ByteArray? {
        val epoch = node.state.household.membershipEpoch
        encoded[message.key]?.takeIf { it.first == epoch }?.let { return it.second }
        val bytes = node.encode(message, epoch) ?: return null
        if (message.key in loops) encoded[message.key] = epoch to bytes
        return bytes
    }

    /**
     * The peer sent something that breaks WM/1. Call it only when the transport has proven the sender, and
     * then the peer learns why.
     */
    fun onInvalid(from: DeviceId, error: WireError, corr: String) {
        node.trace("REFUSED", "invalid-frame", corr) { listOf("error" to error.code, "field" to error.field) }
        val id = error.messageId ?: return
        val reason = error.ackReason ?: return
        reply(from, Payload.Error(ack(MessageId(id), AckResult.REJECTED, reason)), corr)
    }

    /** The transport has proven the sender, but [reason] forbids to look at the content. */
    fun onRefused(from: DeviceId, id: MessageId, kind: Kind, reason: AckReason, corr: String) {
        node.trace("REFUSED", reason.name, corr) { listOf("kind" to kind, "from" to from) }
        if (kind == Kind.DEVICE_STATUS && reason == AckReason.EXPIRED) node.onStatusExpired(from)
        if (DeliveryPolicy.needsAck(kind)) reply(from, Payload.Ack(ack(id, AckResult.REJECTED, reason)), corr)
    }

    /**
     * The transport has proven the sender and that the message is for this node and this group. Everything
     * else is checked here.
     */
    suspend fun onMessage(message: DecodeResult.Decoded, corr: String) {
        val envelope = message.envelope
        val payload = message.payload
        val from = DeviceId(envelope.senderId)
        node.trace("RECEIVE", "network", corr) { listOf("kind" to payload.kind, "from" to from) }
        val id = MessageId(envelope.messageId)
        val refusal = refusal(envelope)
        if (refusal != null) return onRefused(from, id, payload.kind, refusal, corr)
        val origin = Origin.Remote(from, id, envelope.membershipEpoch, envelope.sentUtcMs)
        when (payload) {
            is Payload.Ack -> onAck(origin, payload.message, corr)
            is Payload.Error -> onAck(origin, payload.message, corr)
            else -> reply(from, Payload.Ack(handle(origin, payload, corr).toAck(id)), corr)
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
        val freshness = checkFreshness(envelope, node.utcMs)
        if (freshness == Freshness.EXPIRED) return AckReason.EXPIRED
        val sender = DeviceId(envelope.senderId)
        if (freshness == Freshness.FRESH) {
            ahead -= sender
        } else if (ahead.add(sender)) {
            node.trace("CLOCK_SKEW", "sender-ahead", "-") { listOf("from" to sender) }
        }
        return null
    }

    private suspend fun handle(origin: Origin.Remote, payload: Payload, corr: String): Reply = when (payload) {
        is Payload.SyncRequest -> sync.onRequest(origin.senderId, corr)
        is Payload.Snapshot -> sync.onPage(origin, payload.message, corr)
        is Payload.DeviceStatus -> {
            node.onStatus(origin.senderId, payload.message)
            ACCEPTED
        }
        is Payload.AlarmTriggered -> {
            val known = node.state.occurrences[occurrenceId(payload.message.occurrenceId)]
            // The peer rings although this node knows the Stop: exchange the outcomes.
            if (known?.phase == Phase.DISMISSED) sync.request(origin.senderId, "rings-after-stop")
            ACCEPTED
        }
        else -> payload.toInput(origin)?.let { input ->
            node.apply(listOf(input), "network", corr).single().let {
                if (input is Input.UpsertAlarm) onPlan(input, it)
                if (DeliveryPolicy.isSchedule(payload.kind)) scheduleAnswer(it, origin.senderId) else it
            }
        } ?: ACCEPTED
    }

    /** A plan that arrives after its start time may already be stopped or snoozed elsewhere. */
    private suspend fun onPlan(input: Input.UpsertAlarm, reply: Reply) {
        val started = input.stamps.any { it.baseUtcMs <= node.utcMs }
        if (reply.code == ResultCode.APPLIED && started) sync.requestAll("late-plan")
    }

    /** By the present state and not by the history of the message: a copy must not confirm more than the first one. */
    private fun scheduleAnswer(reply: Reply, author: DeviceId): Reply {
        val isRefused = reply.code == ResultCode.REJECTED || reply.code == ResultCode.FAILED
        return if (isRefused) reply else sync.refusalForOldRing(author) ?: reply
    }

    private suspend fun onAck(origin: Origin.Remote, ack: Ack, corr: String) {
        val key = MessageKey(MessageId(ack.inReplyTo), origin.senderId)
        val entry = node.queue.find(key) ?: return
        val result = ack.originalResult()
        val kind = entry.payload.kind
        if (result == ResultCode.FAILED) return postAgainLater(key)
        // The compositions are being brought together. The next attempt has the epoch in force by then (ADR-004).
        if (ack.reason == AckReason.WRONG_EPOCH.name) return postAgainLater(key)
        // By our clock the action is still valid, so the clock of the peer is wrong: it may be corrected.
        if (DeliveryPolicy.isAction(kind) && ack.reason == AckReason.EXPIRED.name) return postAgainLater(key)
        if (DeliveryPolicy.isAction(kind)) node.apply(listOf(Input.PeerAck(origin, key.messageId, result)), "ack", corr)
        if (result == ResultCode.REJECTED) giveUp(entry) else drop(key)
        if (kind == Kind.SNAPSHOT && result != ResultCode.REJECTED) plans.onPageConfirmed(origin.senderId, key.messageId)
        val told = (entry.payload as? Payload.PresenceUpdate)?.message
        if (told?.manual == true && result != ResultCode.REJECTED) presence.onConfirmed(origin.senderId, told.seq)
        if (result == ResultCode.REJECTED) {
            // All pages were applied, but not every plan is in force there.
            if (kind == Kind.SNAPSHOT) plans.onLost(origin.senderId)
            node.trace("REJECTED_BY_PEER", ack.reason, corr) { listOf("kind" to kind, "from" to origin.senderId) }
            if (kind == Kind.DEVICE_STATUS && ack.reason == AckReason.EXPIRED.name) repeatStatusLater(origin.senderId)
            if (told != null && ack.reason == AckReason.EXPIRED.name) repeatPresenceLater(origin.senderId)
            if (needsResync(kind)) node.later(RESYNC_MS) { sync.request(origin.senderId, "rejected") }
        }
    }

    /** One of the two clocks is wrong. Once it is corrected, nothing else would bring the status before the next connection. */
    private fun repeatStatusLater(peer: DeviceId) {
        if (!statusRepeats.add(peer)) return
        node.later(DeliveryPolicy.STATUS_TTL_MS) {
            statusRepeats -= peer
            node.repeatStatus(peer)
        }
    }

    private fun repeatPresenceLater(peer: DeviceId) {
        if (!presenceRepeats.add(peer)) return
        node.later(DeliveryPolicy.STATUS_TTL_MS) {
            presenceRepeats -= peer
            sync.sendPresence(peer, "expired")
        }
    }

    /** An expired message of this kind leaves the peer with something old. */
    private fun isMissed(kind: Kind) = needsResync(kind) || kind == Kind.ALARM_ARMED

    private fun needsResync(kind: Kind) = DeliveryPolicy.isAction(kind) || DeliveryPolicy.isSchedule(kind)

    /** For a message that the node handles itself. */
    fun answer(to: DeviceId, id: MessageId, result: AckResult, reason: AckReason? = null) =
        reply(to, Payload.Ack(ack(id, result, reason)), id.value)

    private fun reply(to: DeviceId, payload: Payload, corr: String) {
        if (!isReachable(to)) return
        val now = node.utcMs
        val message = QueuedMessage(MessageKey(node.newId(), to), payload, now, now + lifetimeMs(to), corr)
        if (node.isConnected(to)) transmit(message, number = 0) else bytesOf(message)?.let { node.post(message, it) }
    }

    /** The recipient has not accepted [entry] and will not get it again. */
    private suspend fun giveUp(entry: QueuedMessage) {
        if (DeliveryPolicy.isSchedule(entry.payload.kind)) plans.onLost(entry.key.recipient)
        drop(entry.key)
    }

    private suspend fun drop(key: MessageKey) {
        loops.remove(key)
        encoded.remove(key)
        posted.remove(key)
        sentDirectly.remove(key)
        node.queue.remove(key)
    }

    internal suspend fun dropFor(peer: DeviceId, kind: Kind) = node.queue.all()
        .filter { it.key.recipient == peer && it.payload.kind == kind }
        .forEach { drop(it.key) }

    /** Only the last receipt of an occurrence matters. */
    private suspend fun dropReceipts(peer: DeviceId, occurrenceId: String, except: MessageId) = node.queue.all()
        .filter { it.key.recipient == peer && it.key.messageId != except }
        .filter { (it.payload as? Payload.AlarmArmed)?.message?.occurrenceId == occurrenceId }
        .forEach { drop(it.key) }

    private fun watchDelivery(id: MessageId, occurrence: OccurrenceId) = node.later(DeliveryPolicy.PARTIAL_AFTER_MS) {
        val delivery = node.state.occurrences.values.firstNotNullOfOrNull { it.delivery?.takeIf { d -> d.messageId == id } }
        if (delivery != null && delivery.unconfirmed.isNotEmpty()) {
            node.trace("PARTIAL_DELIVERY", "no-answer", id.value) {
                listOf("occ" to occurrence, "mayStillRing" to delivery.unconfirmed.sortedBy { it.value })
            }
        }
    }

    internal companion object {
        val ACCEPTED = Reply(ResultCode.APPLIED)
        private const val RESYNC_MS = 60_000L
    }
}
