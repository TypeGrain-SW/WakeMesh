package dev.wakemesh.delivery

import dev.wakemesh.domain.model.DeviceId
import dev.wakemesh.domain.model.Effect
import dev.wakemesh.domain.model.EffectId
import dev.wakemesh.domain.model.EffectVersion
import dev.wakemesh.domain.model.Household
import dev.wakemesh.domain.model.Input
import dev.wakemesh.domain.model.MessageId
import dev.wakemesh.domain.model.OccurrenceId
import dev.wakemesh.domain.model.Origin
import dev.wakemesh.domain.model.Outbound
import dev.wakemesh.domain.model.Reply
import dev.wakemesh.domain.model.State
import dev.wakemesh.protocol.AckReason
import dev.wakemesh.protocol.AckResult
import dev.wakemesh.protocol.DecodeResult
import dev.wakemesh.protocol.Payload
import dev.wakemesh.protocol.v1.Envelope
import dev.wakemesh.protocol.v1.Snapshot
import java.time.LocalDate
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** The exchange of whole nodes is tested in the simulator. */
class MessengerTest {
    /** Without connections and a relay messages only wait. */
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

        var hasRelay = false
        var connected = false
        val posts = ArrayList<String>()
        val sent = ArrayList<String>()
        val timers = ArrayList<Pair<Long, suspend () -> Unit>>()
        private var ids = 0

        override fun hasMailbox(peer: DeviceId) = hasRelay
        override fun post(message: QueuedMessage, bytes: ByteArray) {
            posts += message.key.messageId.value
        }

        override fun newId() = MessageId("new-${++ids}")
        override fun jitter(from: Long, until: Long) = from
        override suspend fun apply(inputs: List<Input>, cause: String, corr: String): List<Reply> = error("not needed")
        override fun isConnected(peer: DeviceId) = connected
        override fun encode(message: QueuedMessage, epoch: Long) = ByteArray(1)
        override fun send(message: QueuedMessage, bytes: ByteArray, attempt: Int) {
            sent += message.key.messageId.value
        }

        override fun later(delayMs: Long, work: suspend () -> Unit) {
            timers += utcMs + delayMs to work
        }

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

    /** Runs every timer that is due in the next [ms]. */
    private fun pass(ms: Long) {
        val end = node.utcMs + ms
        while (true) {
            val next = node.timers.filter { it.first <= end }.minByOrNull { it.first } ?: break
            node.timers -= next
            node.utcMs = maxOf(node.utcMs, next.first)
            run(next.second)
        }
        node.utcMs = end
    }

    @Test
    fun `the mailbox gets a message once`() {
        node.hasRelay = true
        run { messenger.enqueue(armed("a", round = 0), "test") }
        pass(60 * 60_000)

        assertEquals(listOf("a"), node.posts)
        assertEquals(1, node.stored.size)
    }

    @Test
    fun `a message for a mailbox lives for a day`() {
        node.hasRelay = true
        run { messenger.enqueue(armed("a", round = 0), "test") }

        assertEquals(node.utcMs + DeliveryPolicy.MAILBOX_TTL_MS, node.stored.values.single().expiresUtcMs)
    }

    @Test
    fun `a message goes to the mailbox again after a connection breaks`() {
        node.hasRelay = true
        run { messenger.enqueue(armed("a", round = 0), "test") }
        node.connected = true
        run { messenger.onLinkUp(PHONE) }
        node.connected = false
        pass(60_000)

        assertEquals(2, node.posts.count { it == "a" })
    }

    @Test
    fun `nothing goes to the mailbox while there is a connection`() {
        node.hasRelay = true
        node.connected = true
        run { messenger.enqueue(armed("a", round = 0), "test") }

        assertEquals(emptyList<String>(), node.posts)
        assertEquals(listOf("a"), node.sent)
    }

    @Test
    fun `losses ask for a comparison at most once in ten minutes`() {
        node.hasRelay = true
        repeat(5) { run { messenger.onMailboxLoss() } }
        assertEquals(1, node.posts.size)

        pass(DeliveryPolicy.MAILBOX_LOSS_PAUSE_MS)
        assertEquals(2, node.posts.size)
    }

    @Test
    fun `a Stop goes both ways while there is a connection`() {
        node.hasRelay = true
        node.connected = true
        val stop = Outbound.Stop(OccurrenceId(ALARM, LocalDate.of(2026, 12, 31)), planRevision = 1, round = 0)
        run { messenger.enqueue(armed("a", round = 0).copy(messageId = MessageId("stop"), message = stop), "test") }

        assertEquals(listOf("stop"), node.posts)
        assertEquals(listOf("stop"), node.sent)
    }

    @Test
    fun `one request for a comparison waits in a mailbox`() {
        node.hasRelay = true
        repeat(3) { run { messenger.sync.request(PHONE, "test") } }

        assertEquals(1, node.posts.size)
    }

    @Test
    fun `a request through a mailbox is returned once a day`() {
        node.hasRelay = true
        fun requests() = node.stored.values.count { it.payload is Payload.SyncRequest }
        run { messenger.sync.onRequest(PHONE, "test") }
        assertEquals(1, requests())
        node.stored.clear()
        // The answer closes the request. Only the pause holds the next one back.
        val page = Snapshot.newBuilder().setSnapshotId("s").setWriterId(PHONE.value).setPage(1).setTotal(1).build()
        run { messenger.sync.onPage(Origin.Remote(PHONE, MessageId("page"), 1, node.utcMs), page, "test") }
        node.stored.clear()

        node.utcMs += DeliveryPolicy.MAILBOX_TTL_MS / 2
        run { messenger.sync.onRequest(PHONE, "test") }
        assertEquals(0, requests())

        node.utcMs += DeliveryPolicy.MAILBOX_TTL_MS
        run { messenger.sync.onRequest(PHONE, "test") }
        assertEquals(1, requests())
    }

    @Test
    fun `a snapshot that cannot be read is asked for again, but not without a pause`() {
        node.hasRelay = true
        run { messenger.sync.request(PHONE, "test") }
        repeat(3) { number ->
            val page = Snapshot.newBuilder().setSnapshotId("bad-$number").setWriterId(PHONE.value).setPage(2).setTotal(1).build()
            run { messenger.sync.onPage(Origin.Remote(PHONE, MessageId("page-$number"), 1, node.utcMs), page, "test") }
        }
        assertEquals(2, node.posts.size)
    }

    private fun answer(reason: AckReason) {
        val envelope = Envelope.newBuilder().setSenderId(PHONE.value).setRecipientId(BEDROOM.value).setMessageId("answer")
            .setMembershipEpoch(1).setSentUtcMs(node.utcMs).setExpiresUtcMs(node.utcMs + 60_000).build()
        val ack = Payload.Ack(ack(MessageId("a"), AckResult.REJECTED, reason))
        run { messenger.onMessage(DecodeResult.Decoded(envelope, ack), "test") }
    }
}
