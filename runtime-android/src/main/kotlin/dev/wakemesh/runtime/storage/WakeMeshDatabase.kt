package dev.wakemesh.runtime.storage

import androidx.room.Database
import androidx.room.RoomDatabase

@Database(
    entities = [
        NodeRow::class, AlarmRow::class, OccurrenceRow::class, InboxRow::class, EffectRow::class, OutboxRow::class,
        MembershipRow::class, FarewellRow::class, KeyChangeRow::class, NotReadyRow::class,
    ],
    version = WakeMeshDatabase.VERSION,
    exportSchema = true,
)
abstract class WakeMeshDatabase : RoomDatabase() {
    abstract fun stateDao(): StateDao

    abstract fun outboxDao(): OutboxDao

    abstract fun notReadyDao(): NotReadyDao

    companion object {
        const val VERSION = 6
        const val FILE_NAME = "wakemesh.db"
    }
}
