package dev.wakemesh.delivery

import dev.wakemesh.domain.model.DeviceId
import dev.wakemesh.domain.model.Effect
import dev.wakemesh.domain.model.EffectId
import dev.wakemesh.domain.model.EffectVersion
import dev.wakemesh.domain.model.Household
import dev.wakemesh.domain.model.Input
import dev.wakemesh.domain.model.MessageId
import dev.wakemesh.domain.model.OccurrenceId
import dev.wakemesh.domain.model.Outbound
import dev.wakemesh.domain.model.Reply
import dev.wakemesh.domain.model.State
import dev.wakemesh.protocol.AckReason
import dev.wakemesh.protocol.AckResult
import dev.wakemesh.protocol.DecodeResult
import dev.wakemesh.protocol.Payload
import dev.wakemesh.protocol.v1.Envelope
import java.time.LocalDate
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** The exchange of whole nodes is tested in the simulator. */
class MessengerTest {
    /** A node without connections: messages only wait. */
    private class Node : DeliveryNode {
        val stored = LinkedHashMap<MessageKey, QueuedMessage>()
        override val state = State(BEDROOM, Household(PHONE, membershipEpoch = 1, members = setOf(PHONE, BEDROOM)))
        override var utcMs = 1_000L
        override val monotonicMs get() = utcMs
        override val queue = object : MessageQueue {
            override suspend fun all() = stored.values.toList()
            override suspend fun find(key: MessageKey) = stored[key]
            override suspend fun put(messages: List<QueuedMessage>) = messages.forEach { stored.putIfAbsent(it.key, it) }
            override suspend fun remove(key: MessageKey) {
                stored.remove(key)
            }
        }

        override fun newId() = error("not needed")
        override fun jitter(from: Long, until: Long) = from
        override suspend fun apply(inputs: List<Input>, cause: String, corr: String): List<Reply> = error("not needed")
        override fun isConnected(peer: DeviceId) = false
        override fun encode(message: QueuedMessage, epoch: Long) = error("not needed")
        override fun send(message: QueuedMessage, bytes: ByteArray, attempt: Int) = error("not needed")
        override fun later(delayMs: Long, work: suspend () -> Unit) = Unit
        override fun trace(event: String, cause: String, corr: String, data: () -> List<Pair<String, Any?>>) = Unit
    }

    private val node = Node()
    private val messenger = Messenger(node, snapshotPageRecords = 10)

    private fun run(work: suspend () -> Unit) {
        var result: Result<Unit>? = null
        work.startCoroutine(Continuation(EmptyCoroutineContext) { result = it })
        checkNotNull(result) { "waits for something" }.getOrThrow()
    }

    private fun armed(id: String, round: Int) = Effect.Broadcast(
        EffectId("effect-$id"),
        EffectVersion(planRevision = 1, round, generation = 1),
        MessageId(id),
        setOf(PHONE),
        Outbound.Armed(OccurrenceId(ALARM, LocalDate.of(2026, 12, 31)), planRevision = 1, round, triggerUtcMs = 5_000),
    )

    @Test
    fun `only the last receipt of an occurrence waits`() {
        run { messenger.enqueue(armed("a", round = 0), "test") }
        run { messenger.enqueue(armed("b", round = 1), "test") }

        assertEquals(listOf("b"), node.stored.keys.map { it.messageId.value })
    }

    @Test
    fun `a receipt that is queued again after a crash keeps its send time and deadline`() {
        run { messenger.enqueue(armed("a", round = 0), "test") }
        val first = node.stored.toMap()

        node.utcMs += 60_000
        run { messenger.enqueue(armed("a", round = 0), "test") }

        assertEquals(first, node.stored)
    }

    @Test
    fun `a message that met another epoch waits for the next attempt, a refused one does not`() {
        run { messenger.enqueue(armed("a", round = 0), "test") }
        answer(AckReason.WRONG_EPOCH)
        assertEquals(1, node.stored.size)
        answer(AckReason.FORBIDDEN)
        assertEquals(0, node.stored.size)
    }

    private fun answer(reason: AckReason) {
        val envelope = Envelope.newBuilder().setSenderId(PHONE.value).setRecipientId(BEDROOM.value).setMessageId("answer")
            .setMembershipEpoch(1).setSentUtcMs(node.utcMs).setExpiresUtcMs(node.utcMs + 60_000).build()
        val ack = Payload.Ack(ack(MessageId("a"), AckResult.REJECTED, reason))
        run { messenger.onMessage(DecodeResult.Decoded(envelope, ack), "test") }
    }
}
