package dev.wakemesh.runtime.storage

import android.content.Context
import androidx.room.testing.MigrationTestHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.wakemesh.domain.engine.WakeEngine
import dev.wakemesh.domain.model.AlarmId
import dev.wakemesh.domain.model.AlarmSpec
import dev.wakemesh.domain.model.AlarmTarget
import dev.wakemesh.domain.model.Authority
import dev.wakemesh.domain.model.DeviceId
import dev.wakemesh.domain.model.Effect
import dev.wakemesh.domain.model.EffectId
import dev.wakemesh.domain.model.EffectVersion
import dev.wakemesh.domain.model.Household
import dev.wakemesh.domain.model.Input
import dev.wakemesh.domain.model.MessageId
import dev.wakemesh.domain.model.Origin
import dev.wakemesh.domain.model.Outbound
import dev.wakemesh.domain.model.State
import dev.wakemesh.domain.model.TimeSample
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

    @Test
    fun outboxIgnoresRepeatedEnqueue() = runBlocking {
        val outbox = RoomOutbox(database)
        val peers = setOf(DeviceId("P"), DeviceId("O"))
        val effect = Effect.Broadcast(
            EffectId("e"), EffectVersion(1, 0, 0), MessageId("m"), peers, Outbound.Delete(AlarmId("work"), 2),
        )
        outbox.enqueue(effect, 10)
        outbox.countAttempt(MessageId("m"), DeviceId("P"), 11)
        outbox.enqueue(effect, 20)
        assertEquals(peers, outbox.entries().map { it.recipient }.toSet())
        assertEquals(1, outbox.entries().single { it.recipient.value == "P" }.attempts)
    }

    /** For a new version: create every older version here, insert a plan and check it after the migration. */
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
