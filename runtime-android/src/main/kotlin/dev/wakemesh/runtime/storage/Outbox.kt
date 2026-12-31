package dev.wakemesh.runtime.storage

import dev.wakemesh.domain.model.DeviceId
import dev.wakemesh.domain.model.Effect
import dev.wakemesh.domain.model.MessageId
import dev.wakemesh.domain.model.Outbound
import dev.wakemesh.domain.model.ResultCode

/** One message for one recipient. [deadlineUtcMs] is null until the transport sets the message lifetime. */
data class OutboxEntry(
    val messageId: MessageId,
    val recipient: DeviceId,
    val message: Outbound,
    val createdUtcMs: Long,
    val deadlineUtcMs: Long? = null,
    val attempts: Int = 0,
    val lastAttemptUtcMs: Long? = null,
    val lastAck: ResultCode? = null,
)

interface Outbox {
    /** Adds the message for every recipient; an entry that already exists is not changed. */
    suspend fun enqueue(effect: Effect.Broadcast, nowUtcMs: Long)

    suspend fun entries(): List<OutboxEntry>

    suspend fun setDeadline(messageId: MessageId, deadlineUtcMs: Long)

    suspend fun countAttempt(messageId: MessageId, recipient: DeviceId, atUtcMs: Long)

    suspend fun recordAck(messageId: MessageId, recipient: DeviceId, code: ResultCode)

    suspend fun remove(messageId: MessageId, recipient: DeviceId)
}

class RoomOutbox(database: WakeMeshDatabase) : Outbox {
    private val dao = database.outboxDao()

    override suspend fun enqueue(effect: Effect.Broadcast, nowUtcMs: Long) {
        val payload = EffectCodec.encode(effect.message)
        guarded {
            dao.add(effect.recipients.map { OutboxRow(effect.messageId.value, it.value, payload, nowUtcMs) })
        }
    }

    override suspend fun entries(): List<OutboxEntry> = guarded { dao.all() }.map { row ->
        OutboxEntry(
            messageId = MessageId(row.messageId),
            recipient = DeviceId(row.recipientId),
            message = EffectCodec.decodeOutbound(row.payload),
            createdUtcMs = row.createdUtcMs,
            deadlineUtcMs = row.deadlineUtcMs,
            attempts = row.attempts,
            lastAttemptUtcMs = row.lastAttemptUtcMs,
            lastAck = row.lastAck?.let(ResultCode::valueOf),
        )
    }

    override suspend fun setDeadline(messageId: MessageId, deadlineUtcMs: Long) =
        guarded { dao.setDeadline(messageId.value, deadlineUtcMs) }

    override suspend fun countAttempt(messageId: MessageId, recipient: DeviceId, atUtcMs: Long) =
        guarded { dao.countAttempt(messageId.value, recipient.value, atUtcMs) }

    override suspend fun recordAck(messageId: MessageId, recipient: DeviceId, code: ResultCode) =
        guarded { dao.setAck(messageId.value, recipient.value, code.name) }

    override suspend fun remove(messageId: MessageId, recipient: DeviceId) =
        guarded { dao.delete(messageId.value, recipient.value) }
}
