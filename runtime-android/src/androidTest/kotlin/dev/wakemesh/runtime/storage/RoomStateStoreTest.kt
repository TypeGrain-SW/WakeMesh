package dev.wakemesh.runtime.storage

import android.content.Context
import androidx.room.testing.MigrationTestHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.protobuf.ByteString
import dev.wakemesh.channel.cloud.CloudPosition
import dev.wakemesh.delivery.MessageKey
import dev.wakemesh.delivery.QueuedMessage
import dev.wakemesh.domain.engine.WakeEngine
import dev.wakemesh.domain.model.AlarmId
import dev.wakemesh.domain.model.AlarmSpec
import dev.wakemesh.domain.model.AlarmTarget
import dev.wakemesh.domain.model.Authority
import dev.wakemesh.domain.model.DeviceId
import dev.wakemesh.domain.model.Household
import dev.wakemesh.domain.model.Input
import dev.wakemesh.domain.model.MessageId
import dev.wakemesh.domain.model.Origin
import dev.wakemesh.domain.model.State
import dev.wakemesh.domain.model.TimeSample
import dev.wakemesh.protocol.MembershipTrust
import dev.wakemesh.protocol.Payload
import dev.wakemesh.protocol.v1.AlarmDelete
import java.time.DayOfWeek
import java.time.LocalTime
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

private const val NAME = "store-test.db"

@RunWith(AndroidJUnit4::class)
class RoomStateStoreTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val self = DeviceId("B")
    private lateinit var database: WakeMeshDatabase

    @get:Rule
    val migrations = MigrationTestHelper(InstrumentationRegistry.getInstrumentation(), WakeMeshDatabase::class.java)

    @Before
    fun open() {
        context.deleteDatabase(NAME)
        database = DatabaseFactory.open(context, NAME)
    }

    @After
    fun close() {
        database.close()
        context.deleteDatabase(NAME)
    }

    private fun planned(): State {
        val spec = AlarmSpec(
            alarmId = AlarmId("work"), revision = 1, writerId = self, zoneId = ZoneId.of("Asia/Jerusalem"),
            localTime = LocalTime.of(7, 0), targets = listOf(AlarmTarget(self)), weekdays = DayOfWeek.entries.toSet(),
        )
        val input = Input.UpsertAlarm(Origin.Local(Authority.AUTHORIZED, MessageId("m1")), spec)
        val empty = State(self, Household(self, 1, setOf(self)))
        return WakeEngine().reduce(empty, input, TimeSample(1_798_000_000_000, 1, "boot")).state
    }

    @Test
    fun stateInboxAndEffectsSurviveReopening() = runBlocking {
        val store = RoomStateStore(database)
        assertEquals(LoadResult.Empty, store.load())
        val stored = store.commit(store.create(State(self, Household(self, 1, setOf(self)))), planned())
        store.countAttempt(stored.state.pendingEffects.keys.first())
        database.close()
        database = DatabaseFactory.open(context, NAME)
        assertEquals(LoadResult.Loaded(stored), RoomStateStore(database).load())
        assertEquals(1, database.stateDao().effects().first().attempts)
    }

    @Test
    fun outdatedWriterChangesNothing() = runBlocking {
        val store = RoomStateStore(database)
        val first = store.create(planned())
        val second = store.commit(first, first.state.copy(bootId = "a"))
        assertTrue(runCatching { store.commit(first, first.state.copy(bootId = "b")) }.exceptionOrNull() is StaleCommitException)
        assertEquals(LoadResult.Loaded(second), store.load())
    }

    @Test
    fun corruptFileIsReportedAndKept() = runBlocking {
        RoomStateStore(database).create(planned())
        database.close()
        val file = context.getDatabasePath(NAME)
        file.writeBytes(ByteArray(8_192) { 0x5A })
        database = DatabaseFactory.open(context, NAME)
        assertTrue(RoomStateStore(database).load() is LoadResult.Unreadable)
        assertTrue(file.length() >= 8_192)
    }

    private fun message(id: String, recipient: String, sentUtcMs: Long = 10): QueuedMessage {
        val payload = Payload.AlarmDelete(AlarmDelete.newBuilder().setAlarmId("work").setRevision(2).build())
        return QueuedMessage(MessageKey(MessageId(id), DeviceId(recipient)), payload, sentUtcMs, sentUtcMs + 1_000, "corr-$id")
    }

    @Test
    fun outboxKeepsTheOrderAndSurvivesReopening() = runBlocking {
        // The IDs are not in order, so an order by ID would be seen.
        val messages = listOf(message("z", "P"), message("z", "O"), message("a", "P"))
        RoomOutbox(database).add(messages.take(2))
        RoomOutbox(database).add(messages.drop(2))
        database.close()
        database = DatabaseFactory.open(context, NAME)
        val outbox = RoomOutbox(database)
        assertEquals(messages, outbox.load())
        outbox.remove(messages[0].key)
        assertEquals(messages.drop(1), outbox.load())
    }

    @Test
    fun outboxKeepsTheFirstOfRepeatedMessages() = runBlocking {
        val outbox = RoomOutbox(database)
        outbox.add(listOf(message("m", "P")))
        outbox.add(listOf(message("m", "P", sentUtcMs = 99), message("m", "O")))
        assertEquals(listOf(message("m", "P"), message("m", "O")), outbox.load())
    }

    @Test
    fun aDamagedMessageDoesNotHideTheOthers() = runBlocking {
        val outbox = RoomOutbox(database)
        outbox.add(listOf(message("m", "P")))
        val damaged = OutboxRow(messageId = "x", recipientId = "P", kind = "NEW", payload = byteArrayOf(1), sentUtcMs = 1, expiresUtcMs = 2, corr = "")
        database.outboxDao().add(listOf(damaged, damaged.copy(messageId = "y", kind = "ALARM_DELETE")))
        assertEquals(listOf(message("m", "P")), outbox.load())
    }

    @Test
    fun compositionIsSavedWithTheStateAndSurvivesReopening() = runBlocking {
        val store = RoomStateStore(database)
        val trust = MembershipTrust("group", "P", ByteString.copyFromUtf8("key"))
        val group = GroupRecord(trust, ByteString.copyFrom(ByteArray(60_000) { it.toByte() }))
        val alone = store.create(planned())
        assertEquals(null, alone.group)
        val joined = store.commit(alone, alone.state.copy(bootId = "a"), group)
        val next = store.commit(joined, joined.state.copy(bootId = "b"))
        assertEquals(group, next.group)
        database.close()
        database = DatabaseFactory.open(context, NAME)
        val reopened = RoomStateStore(database)
        assertEquals(LoadResult.Loaded(next), reopened.load())
        assertEquals(LoadResult.Loaded(reopened.commit(next, next.state, null)), reopened.load())
        assertEquals(null, database.stateDao().membership())
    }

    @Test
    fun farewellsAreSavedAndForgottenOneByOne() = runBlocking {
        val store = RoomStateStore(database)
        val group = GroupRecord(MembershipTrust("group", "P", ByteString.copyFromUtf8("key")), ByteString.copyFromUtf8("document"))
        val alone = store.create(planned())
        val two = store.commit(alone, alone.state, group, mapOf("B" to group, "O" to group))
        assertEquals(LoadResult.Loaded(two), store.load())
        val one = store.commit(two, two.state, farewells = two.farewells - "B")
        assertEquals(setOf("O"), one.farewells.keys)
        assertEquals(LoadResult.Loaded(one), store.load())
    }

    @Test
    fun keyChangesAreSavedAndForgottenOneByOne() = runBlocking {
        val store = RoomStateStore(database)
        fun record(key: String) = GroupRecord(MembershipTrust("group", "P", ByteString.copyFromUtf8(key)), ByteString.copyFromUtf8("of $key"))
        val change = KeyChange(record("first"), record("second"))
        val alone = store.create(planned())
        val two = store.commit(alone, alone.state, keyChanges = mapOf("B" to change, "O" to change))
        assertEquals(LoadResult.Loaded(two), store.load())
        val other = change.copy(last = record("third"))
        val one = store.commit(two, two.state, keyChanges = mapOf("O" to other))
        assertEquals(mapOf("O" to other), one.keyChanges)
        assertEquals(LoadResult.Loaded(one), store.load())
    }

    /** The rows are written by SQL, because the DAO knows only the last version. */
    @Test
    fun planOfVersion1SurvivesTheMigration() = runBlocking {
        val stored = StoredState(planned(), 3)
        val rows = RowChanges.between(null, stored)
        migrations.createDatabase(NAME, 1).apply {
            execSQL("INSERT INTO node VALUES (0, 3, ?, ?)", arrayOf<Any>(rows.node.deviceId, rows.node.payload))
            rows.alarms.forEach {
                execSQL("INSERT INTO alarm VALUES (?, ?, ?, ?)", arrayOf<Any>(it.alarmId, it.writerId, it.revision, it.payload))
            }
            rows.occurrences.forEach {
                execSQL(
                    "INSERT INTO occurrence VALUES (?, ?, ?, ?, ?, ?)",
                    arrayOf<Any>(it.occurrenceId, it.alarmId, it.planRevision, it.round, it.phase, it.payload),
                )
            }
            close()
        }
        val migrated = DatabaseFactory.open(context, NAME)
        val loaded = RoomStateStore(migrated).load()
        migrated.close()
        val expected = stored.copy(state = stored.state.copy(inbox = emptyMap(), pendingEffects = emptyMap()))
        assertTrue(stored.state.alarms.isNotEmpty() && stored.state.occurrences.isNotEmpty())
        assertEquals(LoadResult.Loaded(expected), loaded)
    }

    @Test
    fun planAndGroupOfVersion2SurviveTheMigration() = runBlocking {
        val group = GroupRecord(MembershipTrust("group", "P", ByteString.copyFromUtf8("key")), ByteString.copyFromUtf8("document"))
        val stored = StoredState(planned(), 3, group)
        val rows = RowChanges.between(null, stored)
        val membership = checkNotNull(rows.membership)
        migrations.createDatabase(NAME, 2).apply {
            execSQL("INSERT INTO node VALUES (0, 3, ?, ?)", arrayOf<Any>(rows.node.deviceId, rows.node.payload))
            rows.alarms.forEach {
                execSQL("INSERT INTO alarm VALUES (?, ?, ?, ?)", arrayOf<Any>(it.alarmId, it.writerId, it.revision, it.payload))
            }
            execSQL(
                "INSERT INTO membership (id, groupId, ownerId, ownerSignKey, message) VALUES (0, ?, ?, ?, ?)",
                arrayOf<Any>(membership.groupId, membership.ownerId, membership.ownerSignKey, membership.message),
            )
            execSQL("INSERT INTO outbox (messageId, recipientId, payload, createdUtcMs, attempts) VALUES ('m', 'P', x'01', 1, 0)")
            close()
        }
        val migrated = DatabaseFactory.open(context, NAME)
        val loaded = RoomStateStore(migrated).load() as LoadResult.Loaded
        val messages = RoomOutbox(migrated).load()
        migrated.close()
        assertEquals(stored.state.alarms, loaded.stored.state.alarms)
        assertEquals(group, loaded.stored.group)
        assertEquals(emptyList<QueuedMessage>(), messages)
    }

    @Test
    fun planGroupAndQueueOfVersion3SurviveTheMigration() = runBlocking {
        val group = GroupRecord(MembershipTrust("group", "P", ByteString.copyFromUtf8("key")), ByteString.copyFromUtf8("document"))
        val rows = RowChanges.between(null, StoredState(planned(), 3, group))
        val membership = checkNotNull(rows.membership)
        migrations.createDatabase(NAME, 3).apply {
            execSQL("INSERT INTO node VALUES (0, 3, ?, ?)", arrayOf<Any>(rows.node.deviceId, rows.node.payload))
            rows.alarms.forEach {
                execSQL("INSERT INTO alarm VALUES (?, ?, ?, ?)", arrayOf<Any>(it.alarmId, it.writerId, it.revision, it.payload))
            }
            execSQL(
                "INSERT INTO membership (id, groupId, ownerId, ownerSignKey, message) VALUES (0, ?, ?, ?, ?)",
                arrayOf<Any>(membership.groupId, membership.ownerId, membership.ownerSignKey, membership.message),
            )
            execSQL(
                "INSERT INTO outbox (messageId, recipientId, kind, payload, sentUtcMs, expiresUtcMs, corr) " +
                    "VALUES ('m', 'P', 'STOP', x'01', 1, 2, 'c')",
            )
            close()
        }
        val migrated = DatabaseFactory.open(context, NAME)
        val loaded = RoomStateStore(migrated).load() as LoadResult.Loaded
        val messages = migrated.outboxDao().all()
        migrated.close()
        assertEquals(planned().alarms, loaded.stored.state.alarms)
        assertEquals(group, loaded.stored.group)
        assertTrue(loaded.stored.farewells.isEmpty())
        assertEquals(listOf("m"), messages.map { it.messageId })
    }

    @Test
    fun planGroupAndFarewellsOfVersion4SurviveTheMigration() = runBlocking {
        val group = GroupRecord(MembershipTrust("group", "P", ByteString.copyFromUtf8("key")), ByteString.copyFromUtf8("document"))
        val rows = RowChanges.between(null, StoredState(planned(), 3, group, mapOf("B" to group)))
        val membership = checkNotNull(rows.membership)
        migrations.createDatabase(NAME, 4).apply {
            execSQL("INSERT INTO node VALUES (0, 3, ?, ?)", arrayOf<Any>(rows.node.deviceId, rows.node.payload))
            rows.alarms.forEach {
                execSQL("INSERT INTO alarm VALUES (?, ?, ?, ?)", arrayOf<Any>(it.alarmId, it.writerId, it.revision, it.payload))
            }
            execSQL(
                "INSERT INTO membership (id, groupId, ownerId, ownerSignKey, message) VALUES (0, ?, ?, ?, ?)",
                arrayOf<Any>(membership.groupId, membership.ownerId, membership.ownerSignKey, membership.message),
            )
            execSQL(
                "INSERT INTO farewell (deviceId, groupId, ownerId, ownerSignKey, message) VALUES ('B', ?, ?, ?, ?)",
                arrayOf<Any>(membership.groupId, membership.ownerId, membership.ownerSignKey, membership.message),
            )
            close()
        }
        val migrated = DatabaseFactory.open(context, NAME)
        val loaded = RoomStateStore(migrated).load() as LoadResult.Loaded
        migrated.close()
        assertEquals(planned().alarms, loaded.stored.state.alarms)
        assertEquals(group, loaded.stored.group)
        assertEquals(mapOf("B" to group), loaded.stored.farewells)
        assertTrue(loaded.stored.keyChanges.isEmpty())
    }

    @Test
    fun planAndKeyChangesOfVersion5SurviveTheMigration() = runBlocking {
        val group = GroupRecord(MembershipTrust("group", "P", ByteString.copyFromUtf8("key")), ByteString.copyFromUtf8("document"))
        val next = GroupRecord(MembershipTrust("group", "P", ByteString.copyFromUtf8("key")), ByteString.copyFromUtf8("next"))
        val change = KeyChange(group, next)
        val rows = RowChanges.between(null, StoredState(planned(), 3, group, keyChanges = mapOf("B" to change)))
        val (membership, row) = checkNotNull(rows.membership) to rows.keyChanges.single()
        migrations.createDatabase(NAME, 5).apply {
            execSQL("INSERT INTO node VALUES (0, 3, ?, ?)", arrayOf<Any>(rows.node.deviceId, rows.node.payload))
            rows.alarms.forEach {
                execSQL("INSERT INTO alarm VALUES (?, ?, ?, ?)", arrayOf<Any>(it.alarmId, it.writerId, it.revision, it.payload))
            }
            execSQL(
                "INSERT INTO membership (id, groupId, ownerId, ownerSignKey, message) VALUES (0, ?, ?, ?, ?)",
                arrayOf<Any>(membership.groupId, membership.ownerId, membership.ownerSignKey, membership.message),
            )
            execSQL(
                "INSERT INTO key_change (deviceId, groupId, ownerId, lastSignKey, lastMessage, nextSignKey, nextMessage) " +
                    "VALUES ('B', ?, ?, ?, ?, ?, ?)",
                arrayOf<Any>(row.groupId, row.ownerId, row.lastSignKey, row.lastMessage, row.nextSignKey, row.nextMessage),
            )
            close()
        }
        val migrated = DatabaseFactory.open(context, NAME)
        val loaded = RoomStateStore(migrated).load() as LoadResult.Loaded
        val notReady = RoomNotReadyStore(migrated).load()
        migrated.close()
        assertEquals(planned().alarms, loaded.stored.state.alarms)
        assertEquals(group, loaded.stored.group)
        assertEquals(mapOf("B" to change), loaded.stored.keyChanges)
        assertTrue(notReady.isEmpty())
    }

    @Test
    fun planOfVersion6SurvivesTheMigration() = runBlocking {
        val rows = RowChanges.between(null, StoredState(planned(), 3))
        migrations.createDatabase(NAME, 6).apply {
            execSQL("INSERT INTO node VALUES (0, 3, ?, ?)", arrayOf<Any>(rows.node.deviceId, rows.node.payload))
            rows.alarms.forEach {
                execSQL("INSERT INTO alarm VALUES (?, ?, ?, ?)", arrayOf<Any>(it.alarmId, it.writerId, it.revision, it.payload))
            }
            execSQL("INSERT INTO not_ready VALUES ('B')")
            close()
        }
        val migrated = DatabaseFactory.open(context, NAME)
        val store = RoomStateStore(migrated)
        val loaded = store.load() as LoadResult.Loaded
        store.commit(loaded.stored, loaded.stored.state, wasRemoved = true)
        val removed = store.load() as LoadResult.Loaded
        val notReady = RoomNotReadyStore(migrated).load()
        migrated.close()
        assertEquals(planned().alarms, loaded.stored.state.alarms)
        assertEquals(false, loaded.stored.wasRemoved)
        assertEquals(true, removed.stored.wasRemoved)
        assertEquals(setOf("B"), notReady)
    }

    @Test
    fun planOfVersion7SurvivesTheMigration() = runBlocking {
        val rows = RowChanges.between(null, StoredState(planned(), 3))
        migrations.createDatabase(NAME, 7).apply {
            execSQL("INSERT INTO node VALUES (0, 3, ?, ?, 0)", arrayOf<Any>(rows.node.deviceId, rows.node.payload))
            rows.alarms.forEach {
                execSQL("INSERT INTO alarm VALUES (?, ?, ?, ?)", arrayOf<Any>(it.alarmId, it.writerId, it.revision, it.payload))
            }
            close()
        }
        val migrated = DatabaseFactory.open(context, NAME)
        val loaded = RoomStateStore(migrated).load() as LoadResult.Loaded
        val cloud = RoomCloudStore(migrated)
        val before = cloud.load()
        val first = CloudRecord("one")
        cloud.save(first)
        val afterFirst = cloud.load()
        val second = CloudRecord("two", CloudPosition(7, 2), 5, ByteString.copyFromUtf8("key"))
        cloud.save(second)
        val afterSecond = cloud.load()
        migrated.close()
        assertEquals(planned().alarms, loaded.stored.state.alarms)
        assertEquals(null, before)
        assertEquals(first, afterFirst)
        assertEquals(second, afterSecond)
    }

    @Test
    fun devicesThatMayNotRingSurviveReopening() = runBlocking {
        RoomNotReadyStore(database).run {
            add("B")
            add("B")
            add("O")
            remove("O")
        }
        database.close()
        database = DatabaseFactory.open(context, NAME)
        assertEquals(setOf("B"), RoomNotReadyStore(database).load())
    }

    /** Every version step also needs a test with a plan, see above. */
    @Test
    fun everyExportedVersionOpensWithAllMigrations() = runBlocking {
        for (version in 1..WakeMeshDatabase.VERSION) {
            context.deleteDatabase(NAME)
            migrations.createDatabase(NAME, version).close()
            val migrated = DatabaseFactory.open(context, NAME)
            assertEquals(LoadResult.Empty, RoomStateStore(migrated).load())
            migrated.close()
        }
    }

    @Test
    fun directBootFilesAreInDeviceProtectedStorage() = runBlocking {
        val storage = DirectBootStorage.open(context)
        storage.update(StoredState(planned(), 1), 1_798_000_000_000)
        val directory = context.createDeviceProtectedStorageContext().filesDir.resolve("direct-boot")
        assertTrue(directory.resolve("plan").exists())
        assertTrue(storage.lockedStore().load() is LoadResult.Loaded)
        assertTrue(directory.deleteRecursively())
    }
}
