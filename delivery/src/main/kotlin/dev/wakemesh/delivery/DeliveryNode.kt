package dev.wakemesh.delivery

import dev.wakemesh.domain.model.DeviceId
import dev.wakemesh.domain.model.Input
import dev.wakemesh.domain.model.MessageId
import dev.wakemesh.domain.model.Reply
import dev.wakemesh.domain.model.State
import dev.wakemesh.protocol.Payload
import dev.wakemesh.protocol.v1.DeviceStatus

data class MessageKey(val messageId: MessageId, val recipient: DeviceId)

/** One message for one recipient. A retry keeps the ID, the send time and the deadline. */
data class QueuedMessage(
    val key: MessageKey,
    val payload: Payload,
    val sentUtcMs: Long,
    val expiresUtcMs: Long,
    /** Joins the traces of one exchange. May contain device IDs, see [DeliveryNode.trace]. */
    val corr: String,
) {
    /** The content may name an alarm, so it stays out of the logs. */
    override fun toString(): String = "QueuedMessage(kind=${payload.kind}, messageId=${key.messageId.value})"
}

/**
 * Messages that wait for an answer. A function may throw when the storage fails: the messages that are stored
 * are then sent when the next connection comes up.
 */
interface MessageQueue {
    /** In the order in which they were put. */
    suspend fun all(): List<QueuedMessage>

    suspend fun find(key: MessageKey): QueuedMessage?

    /**
     * All or nothing. An entry whose key is already here stays as it is: after a crash the same effect runs
     * again, and that must not give the message a new send time and deadline.
     */
    suspend fun put(messages: List<QueuedMessage>)

    suspend fun remove(key: MessageKey)
}

/**
 * What the delivery needs from its node. Everything runs in the one handler of the node, one step at a
 * time, so neither side needs locks. The effects of [apply] call [Messenger.enqueue] and [SyncService.request]
 * directly, within the same step: a node that waited for its own handler there would wait forever.
 */
interface DeliveryNode {
    val state: State
    val queue: MessageQueue
    val utcMs: Long

    /** Goes on evenly while the process lives, also when somebody changes the clock. */
    val monotonicMs: Long

    fun newId(): MessageId

    /** A random number for the pauses between the attempts, [until] is excluded. */
    fun jitter(from: Long, until: Long): Long

    /**
     * Reduces the inputs in order, stores the outcome in one transaction and runs the effects. Returns one reply
     * for every input, in the same order, and only after the outcome is stored: the peer gets its ACK then and
     * forgets the message. Throws when it cannot be stored, so that no answer is sent and the peer tries again.
     */
    suspend fun apply(inputs: List<Input>, cause: String, corr: String): List<Reply>

    /** [peer] tells whether it can ring. A status that comes late may be older than the last one. */
    suspend fun onStatus(peer: DeviceId, status: DeviceStatus) = Unit

    /** A status of [peer] came, but by the clock of this node it is over. */
    fun onStatusExpired(peer: DeviceId) = Unit

    /** [peer] has refused the last status because of its time. Sends the present one if there is still a connection. */
    suspend fun repeatStatus(peer: DeviceId) = Unit

    /** Whether there is a connection now. A message for any other peer waits, or goes to its mailbox. */
    fun isConnected(peer: DeviceId): Boolean

    /** Whether [post] works for [peer]: the owner has turned the cloud on. Says nothing about the present network. */
    fun hasMailbox(peer: DeviceId): Boolean = false

    /**
     * Gives the message to the mailbox of its recipient, which keeps the order (ADR-009). Neither waits nor throws.
     * The node holds the [bytes] until the mailbox has them or the deadline passes. What is lost later, for example
     * in a full mailbox, the recipient learns: then it asks for a comparison.
     */
    fun post(message: QueuedMessage, bytes: ByteArray) = Unit

    /**
     * Bytes for the wire, valid as long as the composition of the group has this [epoch]. Null when the message
     * cannot be sent; the node reports the reason itself.
     */
    fun encode(message: QueuedMessage, epoch: Long): ByteArray?

    /** Neither waits nor throws. A lost message is sent again. [attempt] is 0 for the first time. */
    fun send(message: QueuedMessage, bytes: ByteArray, attempt: Int)

    /** Runs [work] in the handler after a pause, unless the process ends before. */
    fun later(delayMs: Long, work: suspend () -> Unit)

    /** For diagnostics. [corr] and [data] name devices and alarms, so they never go to the log of a real device as they are. */
    fun trace(event: String, cause: String, corr: String, data: () -> List<Pair<String, Any?>>)
}
