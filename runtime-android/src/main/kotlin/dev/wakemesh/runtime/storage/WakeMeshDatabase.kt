package dev.wakemesh.runtime.storage

import androidx.room.Database
import androidx.room.RoomDatabase

@Database(
    entities = [
        NodeRow::class, AlarmRow::class, OccurrenceRow::class, InboxRow::class, EffectRow::class, OutboxRow::class,
        MembershipRow::class,
    ],
    version = WakeMeshDatabase.VERSION,
    exportSchema = true,
)
abstract class WakeMeshDatabase : RoomDatabase() {
    abstract fun stateDao(): StateDao

    abstract fun outboxDao(): OutboxDao

    companion object {
        const val VERSION = 3
        const val FILE_NAME = "wakemesh.db"
    }
}
