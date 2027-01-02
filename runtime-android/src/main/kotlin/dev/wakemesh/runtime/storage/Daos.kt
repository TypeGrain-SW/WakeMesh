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

    @Query("SELECT * FROM farewell")
    suspend fun farewells(): List<FarewellRow>

    @Upsert
    suspend fun putFarewells(rows: List<FarewellRow>)

    @Query("DELETE FROM farewell WHERE deviceId = :deviceId")
    suspend fun deleteFarewell(deviceId: String)

    @Query("SELECT * FROM key_change")
    suspend fun keyChanges(): List<KeyChangeRow>

    @Upsert
    suspend fun putKeyChanges(rows: List<KeyChangeRow>)

    @Query("DELETE FROM key_change WHERE deviceId = :deviceId")
    suspend fun deleteKeyChange(deviceId: String)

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
        return StateRows(node, alarms(), occurrences(), inbox(), effects(), membership(), farewells(), keyChanges())
    }

    /** State, Inbox, effect journal, composition, farewells and key changes are saved together or not at all. */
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
        changes.deletedFarewells.forEach { deleteFarewell(it) }
        putFarewells(changes.farewells)
        changes.deletedKeyChanges.forEach { deleteKeyChange(it) }
        putKeyChanges(changes.keyChanges)
        putNode(changes.node)
    }
}

@Dao
interface NotReadyDao {
    @Query("SELECT deviceId FROM not_ready")
    suspend fun all(): List<String>

    @Upsert
    suspend fun add(row: NotReadyRow)

    @Query("DELETE FROM not_ready WHERE deviceId = :deviceId")
    suspend fun delete(deviceId: String)
}

@Dao
interface CloudDao {
    @Query("SELECT * FROM cloud")
    suspend fun find(): CloudRow?

    @Upsert
    suspend fun put(row: CloudRow)
}

@Dao
interface OutboxDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun add(rows: List<OutboxRow>)

    @Query("SELECT * FROM outbox ORDER BY position")
    suspend fun all(): List<OutboxRow>

    @Query("DELETE FROM outbox WHERE messageId = :messageId AND recipientId = :recipientId")
    suspend fun delete(messageId: String, recipientId: String)
}
