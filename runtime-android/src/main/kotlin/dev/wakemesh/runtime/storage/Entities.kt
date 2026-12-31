package dev.wakemesh.runtime.storage

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/*
 * Key columns are stored openly for queries and migrations. Everything else is a versioned payload
 * written by StateCodec, so a new domain field needs a codec version instead of a table rebuild.
 */

/** Single row. [sequence] grows with every commit and guards against a second writer. */
@Entity(tableName = "node")
data class NodeRow(
    @PrimaryKey val id: Int = SINGLE_ID,
    val sequence: Long,
    val deviceId: String,
    val payload: ByteArray,
) {
    companion object {
        const val SINGLE_ID = 0
    }
}

/** Single row: the signed composition as it was received, and the key that it was checked with. */
@Entity(tableName = "membership")
data class MembershipRow(
    @PrimaryKey val id: Int = NodeRow.SINGLE_ID,
    val groupId: String,
    val ownerId: String,
    val ownerSignKey: ByteArray,
    val message: ByteArray,
)

@Entity(tableName = "alarm")
data class AlarmRow(@PrimaryKey val alarmId: String, val writerId: String, val revision: Long, val payload: ByteArray)

@Entity(tableName = "occurrence", indices = [Index("alarmId")])
data class OccurrenceRow(
    @PrimaryKey val occurrenceId: String,
    val alarmId: String,
    val planRevision: Long,
    val round: Int,
    val phase: String,
    val payload: ByteArray,
)

/** Result of a command, kept for duplicates. */
@Entity(tableName = "inbox", primaryKeys = ["senderId", "messageId"])
data class InboxRow(
    val senderId: String,
    val messageId: String,
    val code: String,
    val reason: String?,
    val original: String?,
    val receivedUtcMs: Long,
)

/** Journal of effects that are committed but not finished. A finished effect leaves the journal. */
@Entity(tableName = "effect")
data class EffectRow(
    @PrimaryKey val effectId: String,
    /** Order in which the engine emitted the effects. */
    val position: Long,
    val kind: String,
    val planRevision: Long,
    val round: Int,
    val generation: Long,
    val payload: ByteArray,
    val attempts: Int = 0,
)

/** One message for one recipient. Delivery belongs to the transport; here it is only data. */
@Entity(tableName = "outbox", primaryKeys = ["messageId", "recipientId"])
data class OutboxRow(
    val messageId: String,
    val recipientId: String,
    val payload: ByteArray,
    val createdUtcMs: Long,
    val deadlineUtcMs: Long? = null,
    val attempts: Int = 0,
    val lastAttemptUtcMs: Long? = null,
    val lastAck: String? = null,
)
