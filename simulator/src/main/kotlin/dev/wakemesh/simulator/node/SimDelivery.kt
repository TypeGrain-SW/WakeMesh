package dev.wakemesh.simulator.node

import dev.wakemesh.delivery.DeliveryNode
import dev.wakemesh.delivery.MessageKey
import dev.wakemesh.delivery.MessageQueue
import dev.wakemesh.delivery.Messenger
import dev.wakemesh.delivery.QueuedMessage
import dev.wakemesh.domain.model.DeviceId
import dev.wakemesh.domain.model.Input
import dev.wakemesh.domain.model.MessageId
import dev.wakemesh.domain.model.OccurrenceId
import dev.wakemesh.domain.model.Reply
import dev.wakemesh.domain.model.State
import dev.wakemesh.protocol.DecodeResult
import dev.wakemesh.protocol.EncodeResult
import dev.wakemesh.protocol.EnvelopeHeader
import dev.wakemesh.simulator.World
import dev.wakemesh.simulator.net.Frame
import dev.wakemesh.simulator.net.Station
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine

/** Connects the delivery of the application to a virtual node: its disk, clock and network. */
class SimDelivery(private val node: SimNode) : DeliveryNode {
    private val world = node.world
    private val messenger = Messenger(this, world.settings.snapshotPageRecords)

    /** Runs a call of the delivery to its end: nothing in a virtual node ever waits. */
    fun run(work: suspend Messenger.() -> Unit) {
        var result: Result<Unit>? = null
        val call: suspend () -> Unit = { messenger.work() }
        call.startCoroutine(Continuation(EmptyCoroutineContext) { result = it })
        checkNotNull(result) { "the delivery waits for something" }.getOrThrow()
    }

    fun reset() = messenger.reset()

    /** [frame] came over the authenticated channel of [Frame.from]. */
    fun receive(frame: Frame) = node.guarded {
        when (val decoded = world.codec.decode(frame.bytes)) {
            is DecodeResult.Rejected -> run { onInvalid(frame.from.id, decoded.error, frame.corr) }
            is DecodeResult.Decoded -> {
                val envelope = decoded.envelope
                val genuine = envelope.senderId == frame.from.id.value && envelope.recipientId == node.station.id.value &&
                    envelope.groupId == World.GROUP_ID
                if (genuine) {
                    run { onMessage(decoded, frame.corr) }
                } else {
                    trace("REFUSED", "foreign-envelope", frame.corr) { emptyList() }
                }
            }
        }
    }

    override val state: State get() = node.state
    override val utcMs: Long get() = node.clock.utcMs
    override val monotonicMs: Long get() = node.clock.monotonicMs

    override val queue = object : MessageQueue {
        override suspend fun all() = node.disk.image.outbox.values.toList()
        override suspend fun find(key: MessageKey) = node.disk.image.outbox[key]
        override suspend fun put(messages: List<QueuedMessage>) = node.disk.putOutbox(messages)
        override suspend fun remove(key: MessageKey) = node.disk.removeOutbox(listOf(key))
    }

    override fun newId() = MessageId(world.ids.nextUuid())

    override fun jitter(from: Long, until: Long): Long = world.jitter.nextLong(from, until)

    override suspend fun apply(inputs: List<Input>, cause: String, corr: String): List<Reply> = 
        node.applyAll(inputs, cause, named(corr))

    override fun isConnected(peer: DeviceId): Boolean = Station.of(peer)?.let { world.network.isUp(node.station, it) } == true

    override fun encode(message: QueuedMessage, epoch: Long): ByteArray? {
        val (id, recipient) = message.key
        val header = EnvelopeHeader(
            World.GROUP_ID, node.station.id.value, recipient.value, id.value, epoch, message.sentUtcMs, message.expiresUtcMs,
        )
        return when (val result = world.codec.encode(header, message.payload)) {
            is EncodeResult.Encoded -> result.bytes
            is EncodeResult.Rejected -> {
                world.observer.problem(node, "cannot encode ${message.payload.kind}: ${result.error}")
                null
            }
        }
    }

    override fun send(message: QueuedMessage, bytes: ByteArray, attempt: Int) {
        val peer = Station.of(message.key.recipient) ?: return
        val kind = message.payload.kind
        world.observer.frameSent(node, message.payload, bytes)
        val fate = world.network.send(Frame(node.station, peer, kind, message.corr, bytes))
        trace("SEND", if (attempt == 0) "first" else "retry", message.corr) {
            listOf("kind" to kind, "to" to peer, "attempt" to attempt, "fate" to fate, "bytes" to bytes.size)
        }
    }

    override fun hasMailbox(peer: DeviceId): Boolean = world.relay.isOn && Station.of(peer) != null

    override fun post(message: QueuedMessage, bytes: ByteArray) {
        val peer = Station.of(message.key.recipient) ?: return
        val kind = message.payload.kind
        world.observer.frameSent(node, message.payload, bytes)
        // The relay gets the time that is left, not a time of the sender's clock.
        val expires = world.loop.now + message.expiresUtcMs - node.clock.utcMs
        world.relay.post(Frame(node.station, peer, kind, message.corr, bytes), expires)
        trace("POST", "mailbox", message.corr) { listOf("kind" to kind, "to" to peer, "bytes" to bytes.size) }
    }

    override fun later(delayMs: Long, work: suspend () -> Unit) = node.later(delayMs) { run { work() } }

    /** Devices and alarms appear under their short names. */
    override fun trace(event: String, cause: String, corr: String, data: () -> List<Pair<String, Any?>>) =
        node.trace(event, cause, named(corr)) { data().map { (key, value) -> key to named(value) } }

    private fun named(value: Any?): Any? = when (value) {
        is DeviceId -> Station.alias(value)
        is OccurrenceId -> node.alias(value)
        is List<*> -> value.map(::named)
        else -> value
    }

    /** Only an exchange of two nodes is named after them. */
    private fun named(corr: String): String = if (!corr.startsWith("sync:")) corr else Station.entries.fold(corr) { text, station -> text.replace(station.id.value, station.name) }
}
