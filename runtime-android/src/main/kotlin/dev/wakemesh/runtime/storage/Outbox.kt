package dev.wakemesh.runtime.storage

import dev.wakemesh.delivery.MessageKey
import dev.wakemesh.delivery.QueuedMessage
import dev.wakemesh.domain.model.DeviceId
import dev.wakemesh.domain.model.MessageId
import dev.wakemesh.protocol.WireCodec

/** Messages that must survive the process. Every function throws a [StorageException] when the disk fails. */
interface Outbox {
    /** In the order in which they were added. */
    suspend fun load(): List<QueuedMessage>

    /** All or nothing. */
    suspend fun add(messages: List<QueuedMessage>)

    suspend fun remove(key: MessageKey)
}

class RoomOutbox(database: WakeMeshDatabase) : Outbox {
    private val dao = database.outboxDao()
    private val codec = WireCodec()

    /** A damaged row is left out: the peers compare their states at every connection anyway. */
    override suspend fun load(): List<QueuedMessage> = guarded { dao.all() }.mapNotNull { row ->
        val payload = codec.restore(row.kind, row.payload) ?: return@mapNotNull null
        val key = MessageKey(MessageId(row.messageId), DeviceId(row.recipientId))
        QueuedMessage(key, payload, row.sentUtcMs, row.expiresUtcMs, row.corr)
    }

    override suspend fun add(messages: List<QueuedMessage>) = guarded {
        dao.add(
            messages.map {
                OutboxRow(
                    messageId = it.key.messageId.value,
                    recipientId = it.key.recipient.value,
                    kind = it.payload.kind.name,
                    payload = it.payload.message.toByteArray(),
                    sentUtcMs = it.sentUtcMs,
                    expiresUtcMs = it.expiresUtcMs,
                    corr = it.corr,
                )
            },
        )
    }

    override suspend fun remove(key: MessageKey) = guarded { dao.delete(key.messageId.value, key.recipient.value) }
}
