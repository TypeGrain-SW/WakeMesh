package dev.wakemesh.delivery

import dev.wakemesh.domain.model.DeviceId
import dev.wakemesh.domain.model.Input
import dev.wakemesh.domain.model.MessageId
import dev.wakemesh.domain.model.Reply
import dev.wakemesh.domain.model.State
import dev.wakemesh.protocol.Payload

data class MessageKey(val messageId: MessageId, val recipient: DeviceId)

/** One message for one recipient. A retry keeps the ID, the send time and the deadline. */
data class QueuedMessage(
    val key: MessageKey,
    val payload: Payload,
    val sentUtcMs: Long,
    val expiresUtcMs: Long,
    /** Joins the traces of one exchange. */
    val corr: String,
) {
    /** The content may name an alarm, so it stays out of the logs. */
    override fun toString(): String = "QueuedMessage(kind=${payload.kind}, messageId=${key.messageId.value})"
}

/** Messages that wait for an answer. */
interface MessageQueue {
    suspend fun all(): List<QueuedMessage>

    suspend fun find(key: MessageKey): QueuedMessage?

    /** All or nothing. */
    suspend fun put(messages: List<QueuedMessage>)

    suspend fun remove(key: MessageKey)
}

/**
 * What the delivery needs from its node. Everything runs in the one handler of the node, one step at a
 * time, so neither side needs locks.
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

    /** Reduces the inputs in order, stores the outcome in one transaction and runs the effects. */
    suspend fun apply(inputs: List<Input>, cause: String, corr: String): List<Reply>

    /** Whether there is a connection now. A message for any other peer waits. */
    fun isConnected(peer: DeviceId): Boolean

    /**
     * Bytes for the wire, valid as long as the composition of the group has this [epoch]. Null when the message
     * cannot be sent; the node reports the reason itself.
     */
    fun encode(message: QueuedMessage, epoch: Long): ByteArray?

    /** Does not wait. A lost message is sent again. [attempt] is 0 for the first time. */
    fun send(message: QueuedMessage, bytes: ByteArray, attempt: Int)

    /** Runs [work] in the handler after a pause, unless the process ends before. */
    fun later(delayMs: Long, work: suspend () -> Unit)

    /** For diagnostics. [data] contains devices and alarms, so it must never leave a real device as it is. */
    fun trace(event: String, cause: String, corr: String, data: () -> List<Pair<String, Any?>>)
}
