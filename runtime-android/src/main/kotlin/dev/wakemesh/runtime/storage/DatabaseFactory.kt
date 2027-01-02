package dev.wakemesh.runtime.storage

import android.content.Context
import android.util.Log
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory

/** Every version step needs an entry here and a case in the migration test. */
object WakeMeshMigrations {
    /** The composition of the group. A node of version 1 was always alone. */
    private val MEMBERSHIP = object : Migration(1, 2) {
        override fun migrate(db: SupportSQLiteDatabase) = db.execSQL(
            "CREATE TABLE IF NOT EXISTS `membership` (`id` INTEGER NOT NULL, `groupId` TEXT NOT NULL, " +
                "`ownerId` TEXT NOT NULL, `ownerSignKey` BLOB NOT NULL, `message` BLOB NOT NULL, PRIMARY KEY(`id`))",
        )
    }

    /**
     * The queue of the delivery. The old rows were never sent, because there was no delivery. Nothing is lost
     * with them: the first connection compares the whole state of both nodes.
     */
    private val QUEUE = object : Migration(2, 3) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("DROP TABLE `outbox`")
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `outbox` (`position` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "`messageId` TEXT NOT NULL, `recipientId` TEXT NOT NULL, `kind` TEXT NOT NULL, `payload` BLOB NOT NULL, " +
                    "`sentUtcMs` INTEGER NOT NULL, `expiresUtcMs` INTEGER NOT NULL, `corr` TEXT NOT NULL)",
            )
            db.execSQL(
                "CREATE UNIQUE INDEX IF NOT EXISTS `index_outbox_messageId_recipientId` ON `outbox` (`messageId`, `recipientId`)",
            )
        }
    }

    /** Removed devices that have not confirmed it. Before this version nothing could remove a device. */
    private val FAREWELL = object : Migration(3, 4) {
        override fun migrate(db: SupportSQLiteDatabase) = db.execSQL(
            "CREATE TABLE IF NOT EXISTS `farewell` (`deviceId` TEXT NOT NULL, `groupId` TEXT NOT NULL, " +
                "`ownerId` TEXT NOT NULL, `ownerSignKey` BLOB NOT NULL, `message` BLOB NOT NULL, PRIMARY KEY(`deviceId`))",
        )
    }

    /** Devices that have not confirmed a new signing key. Before this version no key could be replaced. */
    private val KEY_CHANGE = object : Migration(4, 5) {
        override fun migrate(db: SupportSQLiteDatabase) = db.execSQL(
            "CREATE TABLE IF NOT EXISTS `key_change` (`deviceId` TEXT NOT NULL, `groupId` TEXT NOT NULL, " +
                "`ownerId` TEXT NOT NULL, `lastSignKey` BLOB NOT NULL, `lastMessage` BLOB NOT NULL, " +
                "`nextSignKey` BLOB NOT NULL, `nextMessage` BLOB NOT NULL, PRIMARY KEY(`deviceId`))",
        )
    }

    /** Devices that have told that they may not ring. Before this version that was only in memory. */
    private val NOT_READY = object : Migration(5, 6) {
        override fun migrate(db: SupportSQLiteDatabase) =
            db.execSQL("CREATE TABLE IF NOT EXISTS `not_ready` (`deviceId` TEXT NOT NULL, PRIMARY KEY(`deviceId`))")
    }

    /** Whether the person still has to learn that the phone has removed this station. */
    private val WAS_REMOVED = object : Migration(6, 7) {
        override fun migrate(db: SupportSQLiteDatabase) =
            db.execSQL("ALTER TABLE `node` ADD COLUMN `wasRemoved` INTEGER NOT NULL DEFAULT 0")
    }

    /** Version 7 knew nothing about the relay. */
    private val CLOUD = object : Migration(7, 8) {
        override fun migrate(db: SupportSQLiteDatabase) = db.execSQL(
            "CREATE TABLE IF NOT EXISTS `cloud` (`id` INTEGER NOT NULL, `route` TEXT NOT NULL, `cursor` INTEGER NOT NULL, " +
                "`losses` INTEGER NOT NULL, `rosterEpoch` INTEGER NOT NULL, `ownerKey` BLOB, PRIMARY KEY(`id`))",
        )
    }

    val ALL: Array<Migration> = arrayOf(MEMBERSHIP, QUEUE, FAREWELL, KEY_CHANGE, NOT_READY, WAS_REMOVED, CLOUD)
}

/** Opens the main database. It never recreates existing data: a failure is reported instead. */
object DatabaseFactory {
    fun open(context: Context, name: String = WakeMeshDatabase.FILE_NAME): WakeMeshDatabase =
        Room.databaseBuilder(context.applicationContext, WakeMeshDatabase::class.java, name)
            .addMigrations(*WakeMeshMigrations.ALL)
            // WAL may lose the last commits on power loss, but a Stop or a new plan must survive it (R1).
            .setJournalMode(RoomDatabase.JournalMode.TRUNCATE)
            .openHelperFactory(PreservingOpenHelperFactory())
            .build()
}

/** The platform deletes a corrupt database file by default. Here it stays for diagnostics and recovery. */
private class PreservingOpenHelperFactory : SupportSQLiteOpenHelper.Factory {
    private val framework = FrameworkSQLiteOpenHelperFactory()

    override fun create(configuration: SupportSQLiteOpenHelper.Configuration): SupportSQLiteOpenHelper =
        framework.create(
            SupportSQLiteOpenHelper.Configuration.builder(configuration.context)
                .name(configuration.name)
                .callback(PreservingCallback(configuration.callback))
                .build(),
        )
}

private class PreservingCallback(
    private val room: SupportSQLiteOpenHelper.Callback,
) : SupportSQLiteOpenHelper.Callback(room.version) {
    override fun onConfigure(db: SupportSQLiteDatabase) = room.onConfigure(db)

    override fun onCreate(db: SupportSQLiteDatabase) = room.onCreate(db)

    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) =
        room.onUpgrade(db, oldVersion, newVersion)

    override fun onDowngrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) =
        room.onDowngrade(db, oldVersion, newVersion)

    override fun onOpen(db: SupportSQLiteDatabase) = room.onOpen(db)

    override fun onCorruption(db: SupportSQLiteDatabase) {
        Log.e("WakeMeshStorage", "The database is corrupt; the file is kept")
    }
}
