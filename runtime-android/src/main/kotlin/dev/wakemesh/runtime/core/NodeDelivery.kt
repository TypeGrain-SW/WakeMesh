package dev.wakemesh.runtime.core

import com.google.protobuf.ByteString
import dev.wakemesh.channel.EcdsaP256Verifier
import dev.wakemesh.channel.FrameOpener
import dev.wakemesh.channel.FrameSealer
import dev.wakemesh.channel.OpenResult
import dev.wakemesh.channel.SealRefusal
import dev.wakemesh.channel.SealResult
import dev.wakemesh.channel.SecureFrame
import dev.wakemesh.delivery.DeliveryNode
import dev.wakemesh.delivery.DeliveryPolicy
import dev.wakemesh.delivery.MessageKey
import dev.wakemesh.delivery.MessageQueue
import dev.wakemesh.delivery.Messenger
import dev.wakemesh.delivery.QueuedMessage
import dev.wakemesh.delivery.ack
import dev.wakemesh.domain.model.DeviceId
import dev.wakemesh.domain.model.Effect
import dev.wakemesh.domain.model.Input
import dev.wakemesh.domain.model.MessageId
import dev.wakemesh.domain.model.Reply
import dev.wakemesh.domain.model.State
import dev.wakemesh.protocol.AckReason
import dev.wakemesh.protocol.AckResult
import dev.wakemesh.protocol.EnvelopeHeader
import dev.wakemesh.protocol.Kind
import dev.wakemesh.protocol.MembershipOrder
import dev.wakemesh.protocol.MembershipResult
import dev.wakemesh.protocol.MembershipTrust
import dev.wakemesh.protocol.Payload
import dev.wakemesh.protocol.PowerMode
import dev.wakemesh.protocol.Readiness
import dev.wakemesh.protocol.VerifiedMembership
import dev.wakemesh.protocol.WireCodec
import dev.wakemesh.protocol.confirmsApplied
import dev.wakemesh.protocol.v1.DeviceStatus
import dev.wakemesh.protocol.v1.Membership
import dev.wakemesh.runtime.security.NodeKeys
import dev.wakemesh.runtime.storage.GroupRecord
import dev.wakemesh.runtime.storage.KeyChange
import dev.wakemesh.runtime.storage.Outbox
import dev.wakemesh.runtime.storage.StorageException
import java.security.GeneralSecurityException
import java.security.ProviderException
import java.util.UUID
import kotlin.random.Random

/** Connections to the other members of the group. No call may wait or throw. */
interface PeerTransport {
    fun isConnected(peer: DeviceId): Boolean

    fun send(peer: DeviceId, frame: ByteArray)

    /** Where [device] was last seen in the local network, and for this node where it listens now. */
    fun addressOf(device: DeviceId): String? = null

    /** The owner knows where [peer] is. Does not wait for the connection, and leaves an existing one alone. */
    fun connectTo(peer: DeviceId, address: String): ConnectResult = ConnectResult.FAILED

    /** A node that is alone or whose transport has not started yet. */
    object None : PeerTransport {
        override fun isConnected(peer: DeviceId) = false

        override fun send(peer: DeviceId, frame: ByteArray) = Unit
    }
}

/** Mailboxes of the other members at the relay (ADR-009). No call may wait or throw. */
interface Mailboxes {
    /** False when this build knows no relay. */
    val isAvailable: Boolean

    /** Holds [frame] until the relay has it or the deadline passes. Keeps the order for every [peer]. */
    fun post(peer: DeviceId, frame: ByteArray, expiresUtcMs: Long)

    /** Forgets what the relay does not have yet: it was made for an earlier composition. */
    fun clear()

    /**
     * Whether the relay needs no key of the owner but [key]. Until then the previous one must stay. An empty [route] is
     * a group without the cloud: the relay may still have to delete the earlier one.
     */
    fun knowsSignKey(route: String, key: ByteString): Boolean

    object None : Mailboxes {
        override val isAvailable get() = false

        override fun post(peer: DeviceId, frame: ByteArray, expiresUtcMs: Long) = Unit

        override fun clear() = Unit

        override fun knowsSignKey(route: String, key: ByteString) = true
    }
}

/**
 * Messages that wait for an answer. Only plans and actions go to the disk: a status is over after minutes, and
 * the first connection after a restart brings the current one.
 *
 * A disk that refuses must not keep a Stop from the other devices (R4), so the message is then sent from the memory.
 * A process that dies before the answer loses it, and the next connection compares the states of both nodes.
 */
internal class WaitingMessages(
    private val outbox: Outbox,
    stored: List<QueuedMessage>,
    private val log: (String) -> Unit,
) : MessageQueue {
    private val messages = stored.associateByTo(LinkedHashMap()) { it.key }

    override suspend fun all() = messages.values.toList()

    override suspend fun find(key: MessageKey) = messages[key]

    override suspend fun put(messages: List<QueuedMessage>) {
        val new = messages.filter { it.key !in this.messages }
        val durable = new.filter { it.isDurable }
        if (durable.isNotEmpty()) onDisk { outbox.add(durable) }
        new.associateByTo(this.messages) { it.key }
    }

    override suspend fun remove(key: MessageKey) {
        if (messages.remove(key)?.isDurable == true) onDisk { outbox.remove(key) }
    }

    /** They have not confirmed a plan that is still in the queue. */
    fun peersWithUnconfirmedPlans(): Set<DeviceId> =
        messages.values.filter { DeliveryPolicy.isSchedule(it.payload.kind) }.map { it.key.recipient }.toSet()

    private suspend fun onDisk(change: suspend () -> Unit) = try {
        change()
    } catch (_: StorageException) {
        log("The queue of messages was not saved")
    }

    private val QueuedMessage.isDurable
        get() = DeliveryPolicy.isAction(payload.kind) || DeliveryPolicy.isSchedule(payload.kind)
}

/** Who a member is. Only the keys: the owner may change the role and the rights. Null when it is not a member. */
internal fun VerifiedMembership.keysOf(deviceId: String): Triple<ByteString, ByteString, ByteString>? =
    document.membersList.firstOrNull { it.deviceId == deviceId }?.let { Triple(it.tlsKey, it.signKey, it.hpkeKey) }

/** The core as the delivery sees it. Used only in the serial handler. */
internal interface DeliveryHost {
    val state: State
    val group: GroupRecord?

    /** See [dev.wakemesh.runtime.storage.StoredState.farewells]. */
    val farewells: Map<String, GroupRecord>

    /** See [dev.wakemesh.runtime.storage.StoredState.keyChanges]. */
    val keyChanges: Map<String, KeyChange>

    /** False while the memory knows more than the disk. */
    val isSaved: Boolean

    /** False when an alarm of this device may not ring or may not be heard. */
    val isReady: Boolean

    /** See [DeliveryNode.apply]. */
    suspend fun apply(inputs: List<Input>): List<Reply>

    /**
     * Saves a newer composition and puts it in force. It was checked with [trust] and has this node in it.
     *
     * @throws StorageException when nothing was saved
     */
    suspend fun changeGroup(membership: VerifiedMembership, trust: MembershipTrust)

    /**
     * This node was removed: forgets the group and everything that came from it.
     *
     * @throws StorageException when nothing was saved
     */
    suspend fun leaveGroup()

    /**
     * [peer] knows the present signing key of this owner.
     *
     * @throws StorageException when nothing was saved
     */
    suspend fun forgetKeyChange(peer: DeviceId)

    /**
     * [peer] knows that it was removed.
     *
     * @throws StorageException when nothing was saved
     */
    suspend fun forgetFarewell(peer: DeviceId)

    /** Runs [work] in the serial handler, unless the storage was opened again in the meantime. */
    fun later(delayMs: Long, work: suspend () -> Unit)
}

/** Connects the shared delivery to the storage, the keys and the transport of this device (ADR-004). */
internal class NodeDelivery(
    override val queue: WaitingMessages,
    private val readiness: PeerReadiness,
    private val host: DeliveryHost,
    private val parts: CoreParts,
) : DeliveryNode {
    /** Everything that depends on one composition. */
    private class Protection(val record: GroupRecord, val composition: VerifiedMembership, val sealer: FrameSealer, val opener: FrameOpener)

    private val codec = WireCodec()
    private val messenger = Messenger(this, PAGE_RECORDS)
    private var protection: Protection? = null

    /** With the compositions that the devices in the farewells and key changes know. */
    private val others = HashMap<GroupRecord, Protection>()

    /** Key changes that the peer has confirmed and the disk may not know about yet. */
    private val caughtUp = HashMap<String, KeyChange>()

    /** Only in memory: after a restart the first connection tells more than an old time. */
    private val lastContacts = HashMap<DeviceId, Long>()

    /** See [PeerContact.hasOtherGroup]. Every connection compares the compositions again. */
    private val conflicts = HashSet<DeviceId>()

    /** The key store has failed since the last frame from the mailbox began. */
    private var areKeysRefused = false

    /** When the mailboxes are opened again, by the monotonic clock. */
    private var opensAgainMs: Long? = null

    /** After refused signatures in a row. */
    private var signRetryMs = KEYS_RETRY_MS

    private var lastTold: Boolean? = null
    private var statusSeq = 0L

    suspend fun enqueue(effect: Effect.Broadcast) = messenger.enqueue(effect, effect.messageId.value)

    suspend fun requestSnapshot(peer: DeviceId) = messenger.sync.request(peer, "revision-conflict")

    /** The composition goes first: a peer with an older one could not use anything else. */
    suspend fun onLinkUp(peer: DeviceId) {
        lastContacts[peer] = utcMs
        keyChangeFor(peer)?.let { return sendKeyChange(peer, it) }
        if (peer.value in host.farewells) return sendFarewell(peer)
        sendGroup(peer)
        readiness.onLinkUp(peer)
        messenger.onLinkUp(peer)
        sendReadiness(peer)
    }

    /** The process has started, or the relay can be used from now on. Peers with a connection need no mailbox. */
    suspend fun openMailboxes() =
        (state.household.members - state.self).filter { !isConnected(it) && hasMailbox(it) }.sortedBy { it.value }.forEach { openMailbox(it) }

    /** As [onLinkUp], but the peer may not be there for hours. */
    private suspend fun openMailbox(peer: DeviceId) {
        keyChangeFor(peer)?.let { return sendKeyChange(peer, it) }
        sendGroup(peer)
        messenger.onMailbox(peer)
        sendReadiness(peer)
    }

    suspend fun onMailboxLoss() = messenger.onMailboxLoss()

    /**
     * From the mailbox of this node. The relay has proven nothing: only the signature in the frame tells who has sent it.
     *
     * @throws StorageException when it was not saved and has to come again
     */
    suspend fun onMail(frame: ByteArray) {
        val sender = SecureFrame.senderOf(frame) ?: return refused("not a frame")
        areKeysRefused = false
        handle(DeviceId(sender), frame, isMail = true)
        // The key store may answer in a moment. A frame that was handled anyway does no harm when it comes again.
        if (areKeysRefused) throw StorageException("the keys cannot be read")
    }

    /** Called after everything that may change it. */
    suspend fun tellReadiness() {
        if (host.isReady == lastTold) return
        lastTold = host.isReady
        (state.household.members - state.self).filter { isConnected(it) || hasMailbox(it) }.sortedBy { it.value }.forEach { sendReadiness(it) }
    }

    private suspend fun sendReadiness(peer: DeviceId) {
        // By the clock, so that it usually grows after a restart too.
        statusSeq = maxOf(statusSeq + 1, utcMs)
        val status = DeviceStatus.newBuilder()
            .setSeq(statusSeq)
            // Nobody uses it yet, and a value that is not updated would mislead.
            .setPowerMode(PowerMode.UNKNOWN.name)
            .setReadiness((if (host.isReady) Readiness.READY else Readiness.NOT_READY).name)
        lastContacts[peer]?.let(status::setLastSyncUtcMs)
        messenger.sendStatus(peer, status.build())
    }

    override suspend fun onStatus(peer: DeviceId, status: DeviceStatus) = readiness.onStatus(peer, status)

    override fun onStatusExpired(peer: DeviceId) = readiness.onExpired(peer)

    override suspend fun repeatStatus(peer: DeviceId) {
        if (peer in state.household.members && (isConnected(peer) || hasMailbox(peer))) sendReadiness(peer)
    }

    fun unclear(): Set<String> = readiness.unclear(state.household.members - state.self)

    fun notReady(): Set<String> = readiness.notReady(state.household.members - state.self)

    /** The peer was there until now, or for at most the silence that ends a connection less. */
    fun onLinkDown(peer: DeviceId) {
        lastContacts[peer] = utcMs
    }

    fun contacts(): Map<String, PeerContact> {
        val unconfirmed = queue.peersWithUnconfirmedPlans()
        return (state.household.members - state.self).associate { peer ->
            val plans = when {
                peer in unconfirmed || messenger.plans.isLost(peer) -> PlanDelivery.WAITING
                messenger.plans.isConfirmed(peer) -> PlanDelivery.CONFIRMED
                else -> PlanDelivery.UNKNOWN
            }
            peer.value to PeerContact(isConnected(peer), lastContacts[peer], plans, hasOtherGroup = peer in conflicts, presence = presenceOf(peer))
        }
    }

    /** Only the owner tells about its presence, so a station does not know what the other stations have heard. */
    private fun presenceOf(peer: DeviceId): PlanDelivery {
        val seq = state.presence.manualSeq
        return when {
            peer == state.household.ownerId || messenger.presence.isConfirmed(peer, seq) -> PlanDelivery.CONFIRMED
            messenger.presence.isWaiting(peer) -> PlanDelivery.WAITING
            else -> PlanDelivery.UNKNOWN
        }
    }

    /** Tells the connected members at once and sends again what waited for the new composition. */
    suspend fun onGroupChanged() {
        conflicts.clear()
        parts.mailboxes.clear()
        messenger.sweep()
        readiness.retain(state.household.members - state.self)
        (state.household.members - state.self).filter(::isConnected).sortedBy { it.value }.forEach { onLinkUp(it) }
        openMailboxes()
        remindLagging()
    }

    suspend fun sweep() {
        messenger.sweep()
        readiness.retain(state.household.members - state.self)
        others.keys.retainAll(host.farewells.values + host.keyChanges.values.flatMap { listOf(it.last, it.next) })
        caughtUp.toMap().forEach { (peer, change) -> saveCaughtUp(DeviceId(peer), change) }
        remindLagging()
    }

    /**
     * @param peer has proven its TLS key. A frame of another member over this connection is refused: nobody
     * passes messages on yet.
     */
    suspend fun onFrame(peer: DeviceId, frame: ByteArray) {
        lastContacts[peer] = utcMs
        handle(peer, frame, isMail = false)
    }

    private suspend fun handle(peer: DeviceId, frame: ByteArray, isMail: Boolean) {
        val change = keyChangeFor(peer)
        if (change != null && !catchUp(peer, change, frame)) return
        if (peer.value in host.farewells) return onFarewellAnswer(peer, frame)
        val protection = protection() ?: return
        when (val result = protection.opener.open(frame, protection.composition, utcMs)) {
            is OpenResult.Accepted -> {
                val envelope = result.message.envelope
                val payload = result.message.payload
                // It may have waited there for a day.
                if (isMail) lastContacts[peer] = maxOf(lastContacts[peer] ?: 0, minOf(envelope.sentUtcMs, utcMs))
                when {
                    envelope.senderId != peer.value -> refused("foreign frame")
                    payload is Payload.Membership -> onGroup(peer, MessageId(envelope.messageId), payload.message, protection.composition)
                    else -> {
                        messenger.onMessage(result.message, envelope.messageId)
                        // A connection begins with the readiness. In the mailbox it may be the message that was lost.
                        if (isMail && payload is Payload.SyncRequest && peer in state.household.members) sendReadiness(peer)
                    }
                }
            }
            is OpenResult.ExchangeOnly -> {
                val envelope = result.message.envelope
                val payload = result.message.payload
                when {
                    envelope.senderId != peer.value -> refused("foreign frame")
                    payload is Payload.Membership -> onGroup(peer, MessageId(envelope.messageId), payload.message, protection.composition)
                    // An answer in another epoch confirms nothing. The composition of the peer comes with it.
                    else -> Unit
                }
            }
            is OpenResult.Refused ->
                if (result.senderId == peer.value) {
                    if (result.reason == AckReason.WRONG_EPOCH) sendGroup(peer)
                    messenger.onRefused(peer, MessageId(result.messageId), result.kind, result.reason, result.messageId)
                } else {
                    refused("foreign frame")
                }
            is OpenResult.Rejected -> {
                refused(result.refusal.name)
                val error = result.error
                if (error != null && result.senderId == peer.value) messenger.onInvalid(peer, error, error.messageId.orEmpty())
            }
        }
    }

    /** Trusted because of the signature of the owner on the document, whoever has passed it on (ADR-003). */
    private suspend fun onGroup(peer: DeviceId, id: MessageId, message: Membership, current: VerifiedMembership) {
        val trust = current.nextTrust
        val received = when (val result = VerifiedMembership.verify(message, trust, EcdsaP256Verifier)) {
            is MembershipResult.Verified -> result.membership
            is MembershipResult.Rejected -> {
                refused("composition ${result.error.code}")
                return messenger.answer(peer, id, AckResult.REJECTED, result.error.ackReason ?: AckReason.FORBIDDEN)
            }
        }
        val order = received.orderAfter(current)
        if (order != MembershipOrder.CONFLICT) conflicts -= peer
        when (order) {
            MembershipOrder.NEWER -> {
                if (received.document.membersList.none { it.deviceId == state.self.value }) return leave(peer, id)
                // Another device has the place of this one.
                if (received.self() != current.self()) return refused("a composition with other keys of this node")
                host.changeGroup(received, trust)
                messenger.answer(peer, id, AckResult.APPLIED)
            }
            MembershipOrder.SAME -> messenger.answer(peer, id, AckResult.APPLIED)
            MembershipOrder.OLDER -> {
                messenger.answer(peer, id, AckResult.STALE)
                sendGroup(peer)
            }
            MembershipOrder.CONFLICT -> {
                refused("two compositions with one epoch")
                messenger.answer(peer, id, AckResult.REJECTED, AckReason.INVALID_STATE)
                // Only once, so that the peer can see it too and the two do not answer each other for ever.
                if (conflicts.add(peer)) sendGroup(peer)
            }
        }
    }

    private fun VerifiedMembership.self() = keysOf(state.self.value)

    /** Not repeated: a message that meets another epoch brings the compositions together again. */
    private fun sendGroup(peer: DeviceId) {
        val composition = protection()?.composition ?: return
        // Long, because the clock of the peer may be wrong and a composition does not get old.
        val message = QueuedMessage(
            MessageKey(newId(), peer), Payload.Membership(composition.message), utcMs, utcMs + DeliveryPolicy.SCHEDULE_TTL_MS, corr = "group",
        )
        encode(message, composition.document.epoch)?.let { pass(message, it) }
    }

    private fun pass(message: QueuedMessage, bytes: ByteArray) {
        val peer = message.key.recipient
        if (!isConnected(peer) && hasMailbox(peer)) post(message, bytes) else parts.transport.send(peer, bytes)
    }

    /** The answer is made before the keys of the group are gone, and sent when the disk knows about the removal. */
    private suspend fun leave(peer: DeviceId, id: MessageId) {
        // Long, because it is given only once and the clock of this node may be slow.
        val answer = QueuedMessage(
            MessageKey(newId(), peer), Payload.Ack(ack(id, AckResult.APPLIED)), utcMs, utcMs + DeliveryPolicy.SCHEDULE_TTL_MS, corr = "group",
        )
        val bytes = encode(answer, state.household.membershipEpoch)
        host.leaveGroup()
        bytes?.let { parts.transport.send(peer, it) }
    }

    /** The connected devices that have not confirmed a new signing key or their removal. */
    private fun remindLagging() = (host.keyChanges.keys + host.farewells.keys).map(::DeviceId).filter(::isConnected).forEach { peer ->
        val change = keyChangeFor(peer)
        if (change != null) sendKeyChange(peer, change) else if (peer.value in host.farewells) sendFarewell(peer)
    }

    /**
     * The step that [peer] has to take before it can understand anything else of this node (ADR-007). Null also when
     * the peer was removed before the change: then the composition with the new key is its farewell.
     */
    private fun keyChangeFor(peer: DeviceId): KeyChange? =
        host.keyChanges[peer.value]?.takeIf { it != caughtUp[peer.value] && it.last != host.farewells[peer.value] }

    /** Signed with the previous key, because [peer] does not know the new one. */
    private fun sendKeyChange(peer: DeviceId, change: KeyChange) {
        val last = protection(change.last) ?: return
        val next = protection(change.next)?.composition ?: return
        val message = QueuedMessage(
            MessageKey(newId(), peer), Payload.Membership(next.message), utcMs, utcMs + DeliveryPolicy.SCHEDULE_TTL_MS, corr = "key",
        )
        seal(message, last.composition.document.epoch, last)?.let { pass(message, it) }
    }

    /**
     * Any frame that [peer] has signed in the epoch of the change or later proves that it knows the new key. Its answer
     * alone would not do: when that is lost, the peer no longer accepts the change and does not repeat the answer.
     *
     * @return false when the peer still lags, and nothing else in the frame counts
     */
    private suspend fun catchUp(peer: DeviceId, change: KeyChange, frame: ByteArray): Boolean {
        val next = protection(change.next) ?: return false
        val epoch = next.opener.signedEpoch(frame, next.composition, peer.value)
        if (epoch == null) {
            refused("unproven, while a key change waits")
            return false
        }
        if (epoch < next.composition.document.epoch) {
            if (asksForComposition(next.opener.open(frame, next.composition, utcMs))) sendKeyChange(peer, change)
            return false
        }
        caughtUp[peer.value] = change
        saveCaughtUp(peer, change)
        // What was said since the change did not go out.
        if (isConnected(peer)) onLinkUp(peer) else if (hasMailbox(peer)) openMailbox(peer)
        return true
    }

    /** Not every old frame does: the change as the reply to a refusal of the change would never end. */
    private fun asksForComposition(result: OpenResult): Boolean = when (result) {
        is OpenResult.Refused -> result.reason == AckReason.WRONG_EPOCH
        is OpenResult.ExchangeOnly -> result.message.payload is Payload.Membership
        is OpenResult.Accepted, is OpenResult.Rejected -> false
    }

    /** A full disk must not hold up the messages of [peer]: the next check tries again. */
    private suspend fun saveCaughtUp(peer: DeviceId, change: KeyChange) {
        try {
            if (host.keyChanges[peer.value] == change) host.forgetKeyChange(peer)
            caughtUp -= peer.value
        } catch (_: StorageException) {
            parts.log("A confirmed key change was not saved")
        }
    }

    /**
     * A composition without [peer], protected with the last one that it was in: it knows no other (ADR-004). When the
     * signing key has changed since then, the peer believes only the composition that the previous key has signed.
     */
    private fun sendFarewell(peer: DeviceId) {
        val change = host.keyChanges[peer.value]
        val composition = (if (change == null || change == caughtUp[peer.value]) protection() else protection(change.next))?.composition ?: return
        val last = farewellProtection(peer) ?: return
        val message = QueuedMessage(
            MessageKey(farewellId(peer, last), peer), Payload.Membership(composition.message),
            utcMs, utcMs + DeliveryPolicy.SCHEDULE_TTL_MS, corr = "farewell",
        )
        seal(message, last.composition.document.epoch, last)?.let { parts.transport.send(peer, it) }
    }

    /** Nothing else of a removed device counts. Without this answer the owner cannot know that it has stopped. */
    private suspend fun onFarewellAnswer(peer: DeviceId, frame: ByteArray) {
        val last = farewellProtection(peer) ?: return
        val message = when (val result = last.opener.open(frame, last.composition, utcMs)) {
            is OpenResult.Accepted -> result.message
            is OpenResult.ExchangeOnly -> result.message
            is OpenResult.Refused, is OpenResult.Rejected -> return
        }
        val answer = (message.payload as? Payload.Ack)?.message ?: return refused("from a removed device")
        val isOurs = message.envelope.senderId == peer.value && answer.inReplyTo == farewellId(peer, last).value
        if (!isOurs || !answer.confirmsApplied) return
        host.forgetFarewell(peer)
    }

    /** The same after a restart, so an answer that comes late still counts. */
    private fun farewellId(peer: DeviceId, last: Protection): MessageId {
        val document = last.composition.document
        val text = "farewell|${document.groupId}|${document.epoch}|${peer.value}"
        return MessageId(UUID.nameUUIDFromBytes(text.toByteArray()).toString())
    }

    private fun farewellProtection(peer: DeviceId): Protection? = host.farewells[peer.value]?.let(::protection)

    private fun protection(record: GroupRecord): Protection? = others[record] ?: protect(record)?.also { others[record] = it }

    private fun refused(why: String) = parts.log("Frame refused: $why")

    /** Null while this node has no group or cannot use its keys. */
    private fun protection(): Protection? {
        val record = host.group ?: return null
        return protection?.takeIf { it.record == record } ?: protect(record)?.also { protection = it }
    }

    private fun protect(record: GroupRecord): Protection? {
        val composition = record.verified()
        val keys = composition?.let { nodeKeys()?.signingIn(it, state.self.value) }
        if (composition == null || keys == null) {
            parts.log("No messages: the composition or the keys cannot be used")
            return null
        }
        val self = state.self.value
        return Protection(record, composition, FrameSealer(self, keys.signer, codec), FrameOpener(self, keys.hpke, codec))
    }

    private fun nodeKeys(): NodeKeys? = try {
        parts.nodeKeys()
    } catch (_: StorageException) {
        refusedKeys()
    } catch (_: GeneralSecurityException) {
        refusedKeys()
    } catch (_: ProviderException) {
        refusedKeys()
    }

    /** Only the previous key may refuse, for one peer, and every attempt tells the others everything again. So the attempts get rare. */
    private fun refusedSignature(): Nothing? {
        val isPlanned = opensAgainMs != null
        refusedKeys(signRetryMs)
        if (!isPlanned) signRetryMs = (signRetryMs * 2).coerceAtMost(LONGEST_SIGN_RETRY_MS)
        return null
    }

    /**
     * Without the keys there seem to be no mailboxes, and a composition or a key change that was not signed is not in
     * the queue. Nothing else would send them later to a peer without a connection.
     */
    private fun refusedKeys(retryMs: Long = KEYS_RETRY_MS): Nothing? {
        areKeysRefused = true
        if (!parts.mailboxes.isAvailable) return null
        val at = monotonicMs + retryMs
        // The rare attempt of one refused signature must not hold up the others.
        if (opensAgainMs.let { it != null && it <= at }) return null
        opensAgainMs = at
        later(retryMs) {
            if (opensAgainMs != at) return@later
            opensAgainMs = null
            openMailboxes()
            if (opensAgainMs == null) signRetryMs = KEYS_RETRY_MS
        }
        return null
    }

    override val state: State get() = host.state
    override val utcMs: Long get() = parts.now().utcMs
    override val monotonicMs: Long get() = parts.now().monotonicMs

    override fun newId() = MessageId(parts.newId())

    override fun jitter(from: Long, until: Long): Long = Random.nextLong(from, until)

    override suspend fun apply(inputs: List<Input>, cause: String, corr: String): List<Reply> = host.apply(inputs)

    override fun isConnected(peer: DeviceId): Boolean = parts.transport.isConnected(peer)

    override fun hasMailbox(peer: DeviceId): Boolean {
        if (!parts.mailboxes.isAvailable) return false
        val document = protection()?.composition?.document ?: return false
        return document.cloudRoute.isNotEmpty() && document.membersList.any { it.deviceId == peer.value }
    }

    override fun post(message: QueuedMessage, bytes: ByteArray) = parts.mailboxes.post(message.key.recipient, bytes, message.expiresUtcMs)

    override fun encode(message: QueuedMessage, epoch: Long): ByteArray? {
        // It could not check the signature. When it can, it gets everything.
        if (keyChangeFor(message.key.recipient) != null) return null
        // The peer would count on something that a restart forgets. A later attempt sends it.
        if (message.payload.kind in PROMISES && !host.isSaved) return null
        return protection()?.let { seal(message, epoch, it) }
    }

    private fun seal(message: QueuedMessage, epoch: Long, protection: Protection): ByteArray? {
        val (id, recipient) = message.key
        val header = EnvelopeHeader(
            protection.composition.document.groupId, state.self.value, recipient.value, id.value, epoch,
            message.sentUtcMs, message.expiresUtcMs,
        )
        return when (val result = protection.sealer.seal(header, message.payload, protection.composition)) {
            is SealResult.Sealed -> result.frame
            is SealResult.Rejected -> {
                parts.log("Not sent: ${message.payload.kind} ${result.refusal} ${result.error?.code ?: ""}")
                if (result.refusal == SealRefusal.SIGNING) refusedSignature() else null
            }
        }
    }

    override fun send(message: QueuedMessage, bytes: ByteArray, attempt: Int) = parts.transport.send(message.key.recipient, bytes)

    override fun later(delayMs: Long, work: suspend () -> Unit) = host.later(delayMs, work)

    /** Only problems, and nothing about devices and alarms. */
    override fun trace(event: String, cause: String, corr: String, data: () -> List<Pair<String, Any?>>) {
        if (event in PROBLEMS) parts.log("Delivery: $event $cause")
    }

    private companion object {
        const val PAGE_RECORDS = 64
        const val KEYS_RETRY_MS = 30_000L
        const val LONGEST_SIGN_RETRY_MS = 10 * 60_000L

        /** Messages that tell a peer what this node has saved. An action is not one: it must go out in any case. */
        val PROMISES = setOf(Kind.ALARM_ARMED, Kind.SNAPSHOT)
        val PROBLEMS = setOf("OUTBOX_EXPIRED", "REFUSED", "REJECTED_BY_PEER", "PARTIAL_DELIVERY", "CLOCK_SKEW")
    }
}
