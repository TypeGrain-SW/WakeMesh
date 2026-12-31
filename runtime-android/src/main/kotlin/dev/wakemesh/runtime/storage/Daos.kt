package dev.wakemesh.runtime.storage

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert

@Dao
interface StateDao {
    @Query("SELECT * FROM node")
    suspend fun node(): NodeRow?

    @Query("SELECT * FROM alarm")
    suspend fun alarms(): List<AlarmRow>

    @Query("SELECT * FROM occurrence")
    suspend fun occurrences(): List<OccurrenceRow>

    @Query("SELECT * FROM inbox")
    suspend fun inbox(): List<InboxRow>

    @Query("SELECT * FROM effect ORDER BY position")
    suspend fun effects(): List<EffectRow>

    @Query("SELECT * FROM membership")
    suspend fun membership(): MembershipRow?

    @Upsert
    suspend fun putMembership(row: MembershipRow)

    @Query("DELETE FROM membership")
    suspend fun deleteMembership()

    @Upsert
    suspend fun putNode(row: NodeRow)

    @Upsert
    suspend fun putAlarms(rows: List<AlarmRow>)

    @Upsert
    suspend fun putOccurrences(rows: List<OccurrenceRow>)

    @Upsert
    suspend fun putInbox(rows: List<InboxRow>)

    @Upsert
    suspend fun putEffects(rows: List<EffectRow>)

    @Query("DELETE FROM alarm WHERE alarmId = :alarmId")
    suspend fun deleteAlarm(alarmId: String)

    @Query("DELETE FROM occurrence WHERE occurrenceId = :occurrenceId")
    suspend fun deleteOccurrence(occurrenceId: String)

    @Query("DELETE FROM inbox WHERE senderId = :senderId AND messageId = :messageId")
    suspend fun deleteInbox(senderId: String, messageId: String)

    @Query("DELETE FROM effect WHERE effectId = :effectId")
    suspend fun deleteEffect(effectId: String)

    @Query("UPDATE effect SET attempts = attempts + 1 WHERE effectId = :effectId")
    suspend fun countAttempt(effectId: String)

    /** One consistent snapshot of all tables. */
    @Transaction
    suspend fun readAll(): StateRows? {
        val node = node() ?: return null
        return StateRows(node, alarms(), occurrences(), inbox(), effects(), membership())
    }

    /** State, Inbox, effect journal and composition change together or not at all. */
    @Transaction
    suspend fun apply(expectedSequence: Long?, changes: RowChanges) {
        val actual = node()?.sequence
        if (actual != expectedSequence) throw StaleCommitException(expectedSequence, actual)
        changes.deletedAlarms.forEach { deleteAlarm(it) }
        changes.deletedOccurrences.forEach { deleteOccurrence(it) }
        changes.deletedInbox.forEach { deleteInbox(it.senderId.value, it.messageId.value) }
        changes.deletedEffects.forEach { deleteEffect(it) }
        putAlarms(changes.alarms)
        putOccurrences(changes.occurrences)
        putInbox(changes.inbox)
        putEffects(changes.effects)
        if (changes.deletesMembership) deleteMembership()
        changes.membership?.let { putMembership(it) }
        putNode(changes.node)
    }
}

@Dao
interface OutboxDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun add(rows: List<OutboxRow>)

    @Query("SELECT * FROM outbox ORDER BY createdUtcMs, messageId, recipientId")
    suspend fun all(): List<OutboxRow>

    @Query(
        "UPDATE outbox SET attempts = attempts + 1, lastAttemptUtcMs = :atUtcMs " +
            "WHERE messageId = :messageId AND recipientId = :recipientId",
    )
    suspend fun countAttempt(messageId: String, recipientId: String, atUtcMs: Long)

    @Query("UPDATE outbox SET deadlineUtcMs = :deadlineUtcMs WHERE messageId = :messageId")
    suspend fun setDeadline(messageId: String, deadlineUtcMs: Long)

    @Query("UPDATE outbox SET lastAck = :code WHERE messageId = :messageId AND recipientId = :recipientId")
    suspend fun setAck(messageId: String, recipientId: String, code: String)

    @Query("DELETE FROM outbox WHERE messageId = :messageId AND recipientId = :recipientId")
    suspend fun delete(messageId: String, recipientId: String)
}
