package dev.wakemesh.runtime.core

import dev.wakemesh.channel.EcdsaP256Verifier
import dev.wakemesh.channel.FrameOpener
import dev.wakemesh.channel.FrameSealer
import dev.wakemesh.channel.OpenResult
import dev.wakemesh.channel.SealResult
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
import dev.wakemesh.protocol.VerifiedMembership
import dev.wakemesh.protocol.WireCodec
import dev.wakemesh.protocol.confirmsApplied
import dev.wakemesh.protocol.v1.Membership
import dev.wakemesh.runtime.security.NodeKeys
import dev.wakemesh.runtime.storage.GroupRecord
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

    /** A node that is alone or whose transport has not started yet. */
    object None : PeerTransport {
        override fun isConnected(peer: DeviceId) = false

        override fun send(peer: DeviceId, frame: ByteArray) = Unit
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

    /** They have not confirmed a plan. An expired one counts until it is forgotten. */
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

/** The core as the delivery sees it. Used only in the serial handler. */
internal interface DeliveryHost {
    val state: State
    val group: GroupRecord?

    /** See [dev.wakemesh.runtime.storage.StoredState.farewells]. */
    val farewells: Map<String, GroupRecord>

    /** False while the memory knows more than the disk. */
    val isSaved: Boolean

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
    private val host: DeliveryHost,
    private val parts: CoreParts,
) : DeliveryNode {
    /** Everything that depends on the composition in force. */
    private class Protection(val record: GroupRecord, val composition: VerifiedMembership, val sealer: FrameSealer, val opener: FrameOpener)

    private val codec = WireCodec()
    private val messenger = Messenger(this, PAGE_RECORDS)
    private var protection: Protection? = null
    private val farewells = HashMap<String, Protection>()

    /** Only in memory: after a restart the first connection tells more than an old time. */
    private val lastContacts = HashMap<DeviceId, Long>()

    suspend fun enqueue(effect: Effect.Broadcast) = messenger.enqueue(effect, effect.messageId.value)

    suspend fun requestSnapshot(peer: DeviceId) = messenger.sync.request(peer, "revision-conflict")

    /** The composition goes first: a peer with an older one could not use anything else. */
    suspend fun onLinkUp(peer: DeviceId) {
        lastContacts[peer] = utcMs
        if (peer.value in host.farewells) return sendFarewell(peer)
        sendGroup(peer)
        messenger.onLinkUp(peer)
    }

    /** The peer was there until now, or for at most the silence that ends a connection less. */
    fun onLinkDown(peer: DeviceId) {
        lastContacts[peer] = utcMs
    }

    fun contacts(): Map<String, PeerContact> {
        val unconfirmed = queue.peersWithUnconfirmedPlans()
        return (state.household.members - state.self).associate { peer ->
            val isConnected = isConnected(peer)
            val last = lastContacts[peer]
            val plans = when {
                peer in unconfirmed -> PlanDelivery.WAITING
                // A plan that was not confirmed for so long has left the queue.
                isConnected || last != null && utcMs - last < DeliveryPolicy.SCHEDULE_TTL_MS -> PlanDelivery.CONFIRMED
                else -> PlanDelivery.UNKNOWN
            }
            peer.value to PeerContact(isConnected, last, plans)
        }
    }

    /** Tells the connected members at once and sends again what waited for the new composition. */
    suspend fun onGroupChanged() {
        messenger.sweep()
        (state.household.members - state.self).filter(::isConnected).sortedBy { it.value }.forEach { onLinkUp(it) }
        sendFarewells()
    }

    suspend fun sweep() {
        messenger.sweep()
        sendFarewells()
    }

    /**
     * @param peer has proven its TLS key. A frame of another member over this connection is refused: nobody
     * passes messages on yet.
     */
    suspend fun onFrame(peer: DeviceId, frame: ByteArray) {
        lastContacts[peer] = utcMs
        if (peer.value in host.farewells) return onFarewellAnswer(peer, frame)
        val protection = protection() ?: return
        when (val result = protection.opener.open(frame, protection.composition, utcMs)) {
            is OpenResult.Accepted -> {
                val envelope = result.message.envelope
                val payload = result.message.payload
                when {
                    envelope.senderId != peer.value -> refused("foreign frame")
                    payload is Payload.Membership -> onGroup(peer, MessageId(envelope.messageId), payload.message, protection.composition)
                    else -> messenger.onMessage(result.message, envelope.messageId)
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
        when (received.orderAfter(current)) {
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
            }
        }
    }

    /** Only the keys: the owner may change the role and the rights. */
    private fun VerifiedMembership.self() =
        document.membersList.firstOrNull { it.deviceId == state.self.value }?.let { Triple(it.tlsKey, it.signKey, it.hpkeKey) }

    /** Not repeated: a message that meets another epoch brings the compositions together again. */
    private fun sendGroup(peer: DeviceId) {
        val composition = protection()?.composition ?: return
        // Long, because the clock of the peer may be wrong and a composition does not get old.
        val message = QueuedMessage(
            MessageKey(newId(), peer), Payload.Membership(composition.message), utcMs, utcMs + DeliveryPolicy.SCHEDULE_TTL_MS, corr = "group",
        )
        encode(message, composition.document.epoch)?.let { parts.transport.send(peer, it) }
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

    private fun sendFarewells() = host.farewells.keys.map(::DeviceId).filter(::isConnected).forEach(::sendFarewell)

    /** The composition without [peer], protected with the last one that it was in: it knows no other (ADR-004). */
    private fun sendFarewell(peer: DeviceId) {
        val composition = protection()?.composition ?: return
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
        farewells -= peer.value
    }

    /** The same after a restart, so an answer that comes late still counts. */
    private fun farewellId(peer: DeviceId, last: Protection): MessageId {
        val document = last.composition.document
        val text = "farewell|${document.groupId}|${document.epoch}|${peer.value}"
        return MessageId(UUID.nameUUIDFromBytes(text.toByteArray()).toString())
    }

    private fun farewellProtection(peer: DeviceId): Protection? {
        val record = host.farewells[peer.value] ?: return null
        return farewells[peer.value]?.takeIf { it.record == record } ?: protect(record)?.also { farewells[peer.value] = it }
    }

    private fun refused(why: String) = parts.log("Frame refused: $why")

    /** Null while this node has no group or cannot use its keys. */
    private fun protection(): Protection? {
        val record = host.group ?: return null
        return protection?.takeIf { it.record == record } ?: protect(record)?.also { protection = it }
    }

    private fun protect(record: GroupRecord): Protection? {
        val composition = record.verified()
        val keys = if (composition == null) null else nodeKeys()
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
        null
    } catch (_: GeneralSecurityException) {
        null
    } catch (_: ProviderException) {
        null
    }

    override val state: State get() = host.state
    override val utcMs: Long get() = parts.now().utcMs
    override val monotonicMs: Long get() = parts.now().monotonicMs

    override fun newId() = MessageId(parts.newId())

    override fun jitter(from: Long, until: Long): Long = Random.nextLong(from, until)

    override suspend fun apply(inputs: List<Input>, cause: String, corr: String): List<Reply> = host.apply(inputs)

    override fun isConnected(peer: DeviceId): Boolean = parts.transport.isConnected(peer)

    override fun encode(message: QueuedMessage, epoch: Long): ByteArray? {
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
                null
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

        /** Messages that tell a peer what this node has saved. An action is not one: it must go out in any case. */
        val PROMISES = setOf(Kind.ALARM_ARMED, Kind.SNAPSHOT)
        val PROBLEMS = setOf("OUTBOX_EXPIRED", "REFUSED", "REJECTED_BY_PEER", "PARTIAL_DELIVERY", "CLOCK_SKEW")
    }
}
