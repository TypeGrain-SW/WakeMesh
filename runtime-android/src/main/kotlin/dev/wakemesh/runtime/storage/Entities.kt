package dev.wakemesh.runtime.storage

import androidx.room.ColumnInfo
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
    /** See [StoredState.wasRemoved]. */
    @ColumnInfo(defaultValue = "0") val wasRemoved: Boolean = false,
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

/** A removed device that has not confirmed it yet, with the last composition that it was in. */
@Entity(tableName = "farewell")
data class FarewellRow(
    @PrimaryKey val deviceId: String,
    val groupId: String,
    val ownerId: String,
    val ownerSignKey: ByteArray,
    val message: ByteArray,
)

/** A device that has not confirmed the new signing key of the owner, see [KeyChange]. */
@Entity(tableName = "key_change")
data class KeyChangeRow(
    @PrimaryKey val deviceId: String,
    val groupId: String,
    val ownerId: String,
    val lastSignKey: ByteArray,
    val lastMessage: ByteArray,
    val nextSignKey: ByteArray,
    val nextMessage: ByteArray,
)

/** See [NotReadyStore]. */
@Entity(tableName = "not_ready")
data class NotReadyRow(@PrimaryKey val deviceId: String)

/** One row, see [CloudRecord]. */
@Entity(tableName = "cloud")
data class CloudRow(
    @PrimaryKey val id: Int = NodeRow.SINGLE_ID,
    val route: String,
    val cursor: Long,
    val losses: Long,
    val rosterEpoch: Long,
    val ownerKey: ByteArray?,
)

/** One message for one recipient, as the delivery has put it in the queue. */
@Entity(tableName = "outbox", indices = [Index("messageId", "recipientId", unique = true)])
data class OutboxRow(
    /** Order in which the messages were put. */
    @PrimaryKey(autoGenerate = true) val position: Long = 0,
    val messageId: String,
    val recipientId: String,
    val kind: String,
    /** WM/1 message without the envelope. */
    val payload: ByteArray,
    val sentUtcMs: Long,
    val expiresUtcMs: Long,
    val corr: String,
)
