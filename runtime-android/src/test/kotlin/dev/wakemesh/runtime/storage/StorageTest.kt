package dev.wakemesh.runtime.storage

import dev.wakemesh.domain.engine.WakeEngine
import dev.wakemesh.domain.model.Input
import dev.wakemesh.domain.model.ReconcileReason
import dev.wakemesh.domain.model.State
import dev.wakemesh.domain.model.TriggerKey
import java.io.File
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class StorageTest {
    @TempDir
    lateinit var directory: File

    private val file by lazy {
        DurableFile(directory, "data", { text: String -> text.toByteArray() }, { it.toString(Charsets.UTF_8) })
    }
    private val main get() = File(directory, "data")

    @Test
    fun `rows of consecutive commits rebuild the exact engine state`() = runTest {
        val clock = FakeClock(at("2027-01-03T22:00"))
        val engine = WakeEngine()
        val store = MemoryStore()
        var stored = store.create(emptyState())
        val inputs = listOf<Pair<String, (State) -> Input>>(
            "2027-01-03T22:00" to { upsert(alarm(), clock.utcMs) },
            "2027-01-03T22:01" to { upsert(alarm("gym", "07:00", 1), clock.utcMs) },
            "2027-01-04T07:00" to { Input.TimerFired(TriggerKey(B, occ("2027-01-04"), 42, 0)) },
            "2027-01-04T07:01" to { Input.LocalSnooze(tap("s1"), occ("2027-01-04")) },
            "2027-01-04T07:11" to { Input.TimerFired(TriggerKey(B, occ("2027-01-04"), 42, 1)) },
            "2027-01-04T07:12" to { Input.LocalStop(tap("s2"), occ("2027-01-04")) },
            "2027-01-04T08:00" to { upsert(alarm(revision = 43, time = "06:30"), clock.utcMs) },
            "2027-02-20T08:00" to { Input.Reconcile(ReconcileReason.PERIODIC) },
        )
        inputs.forEach { (time, input) ->
            clock.advanceTo(at(time))
            val next = engine.reduce(stored.state, input(stored.state), clock.now()).state
            stored = store.commit(stored, next)
            assertEquals(LoadResult.Loaded(stored), store.load(), time)
        }
        // The last reconcile is later than the retention time, so deleted rows are covered too.
        assertTrue(stored.state.inbox.isEmpty())
    }

    @Test
    fun `effects keep their order after a reload`() = runTest {
        val state = WakeEngine().reduce(
            emptyState(), upsert(alarm(), at("2027-01-03T22:00")), FakeClock(at("2027-01-03T22:00")).now(),
        ).state
        val store = MemoryStore()
        store.create(state)
        val loaded = (store.load() as LoadResult.Loaded).stored.state
        assertEquals(state.pendingEffects.keys.toList(), loaded.pendingEffects.keys.toList())
    }

    /** An update of the app must keep the plans: tables stay, rows of the first payload version are read as they are. */
    @Test
    fun `rows of payload version 1 keep the plan and are rewritten with their next change`() {
        val old = File("src/test/resources/dev/wakemesh/runtime/storage/payloads-v1.txt").readLines()
            .filter { it.isNotBlank() }.associate { line ->
                line.substringBefore(' ') to line.substringAfter(' ').chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            }
        val rows = StateRows(
            node = NodeRow(sequence = 5, deviceId = B.value, payload = old.getValue("node")),
            alarms = listOf(AlarmRow("work", P.value, 42, old.getValue("alarm"))),
            occurrences = listOf(
                OccurrenceRow("work/2027-01-04", "work", 42, 1, "DISMISSED", old.getValue("occurrence-dismissed")),
            ),
            inbox = emptyList(),
            effects = emptyList(),
        )
        val stored = rows.toStored()
        val record = stored.state.alarms.values.single()
        val occurrence = stored.state.occurrences.values.single()
        assertEquals(alarm().localTime to 0L, record.spec?.localTime to record.spec?.movedRevision)
        assertEquals(42L to 0L, occurrence.dismissal?.planRevision to occurrence.movedRevision)

        val unchanged = RowChanges.between(stored, stored.copy(sequence = 6))
        assertTrue(unchanged.alarms.isEmpty() && unchanged.occurrences.isEmpty())
        val next = record.copy(spec = record.spec?.copy(revision = 43, movedRevision = 43), revision = 43)
        val changed = RowChanges.between(stored, StoredState(stored.state.copy(alarms = mapOf(next.alarmId to next)), 6))
        assertEquals(StateCodec.VERSION, changed.alarms.single().payload.first().toInt())
        assertEquals(next, StateCodec.decodeAlarm(changed.alarms.single().payload))
    }

    @Test
    fun `an outdated writer is refused`() = runTest {
        val store = MemoryStore()
        val first = store.create(emptyState())
        store.commit(first, first.state.copy(bootId = "a"))
        val error = runCatching { store.commit(first, first.state.copy(bootId = "b")) }.exceptionOrNull()
        assertInstanceOf(StaleCommitException::class.java, error)
    }

    @Test
    fun `file is missing, then valid, then deleted`() {
        assertEquals(FileContent.Missing, file.read())
        file.write("one")
        assertEquals(FileContent.Valid("one"), file.read())
        file.write("two")
        assertEquals(FileContent.Valid("two"), file.read())
        file.delete()
        assertEquals(FileContent.Missing, file.read())
    }

    @Test
    fun `every damaged byte is detected and the previous version is used`() {
        file.write("one")
        file.write("two")
        val good = main.readBytes()
        for (index in good.indices) {
            main.writeBytes(good.copyOf().also { it[index] = (it[index] + 1).toByte() })
            val content = assertInstanceOf(FileContent.Valid::class.java, file.read())
            assertEquals("one", content.value)
            assertTrue(content.damage != null)
        }
    }

    @Test
    fun `a write after damage keeps the valid fallback`() {
        file.write("one")
        file.write("two")
        main.writeBytes(byteArrayOf(1, 2, 3))
        file.write("three")
        main.delete()
        assertEquals("one", (file.read() as FileContent.Valid).value)
    }

    @Test
    fun `an interrupted write leaves the old version`() {
        file.write("one")
        File(directory, "data.tmp").writeBytes(byteArrayOf(9))
        assertEquals(FileContent.Valid("one"), file.read())
    }

    @Test
    fun `damage without a fallback is corrupt, not missing`() {
        file.write("one")
        main.writeBytes(ByteArray(0))
        assertInstanceOf(FileContent.Corrupt::class.java, file.read())
    }

    @Test
    fun `a failed write is reported`() {
        val blocked = File(directory, "blocked").also { it.writeText("not a directory") }
        val broken = DurableFile(blocked, "data", { text: String -> text.toByteArray() }, { it.decodeToString() })
        assertThrows(StorageException::class.java) { broken.write("one") }
        assertArrayEquals("not a directory".toByteArray(), blocked.readBytes())
    }

    @Test
    fun `every database version has an exported schema and a migration step`() {
        val schemas = File("schemas/${WakeMeshDatabase::class.java.name}")
        assertEquals((1..WakeMeshDatabase.VERSION).map { "$it.json" }.toSet(), schemas.list()!!.toSet())
        assertEquals(
            (1 until WakeMeshDatabase.VERSION).map { it to it + 1 },
            WakeMeshMigrations.ALL.map { it.startVersion to it.endVersion },
        )
    }
}
