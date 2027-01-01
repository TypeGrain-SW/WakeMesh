package dev.wakemesh.runtime.storage

import dev.wakemesh.domain.model.AlarmId
import dev.wakemesh.domain.model.AlarmRecord
import dev.wakemesh.domain.model.AlarmSpec
import dev.wakemesh.domain.model.ArmFailure
import dev.wakemesh.domain.model.ArmState
import dev.wakemesh.domain.model.Delivery
import dev.wakemesh.domain.model.Effect
import dev.wakemesh.domain.model.EffectId
import dev.wakemesh.domain.model.EffectVersion
import dev.wakemesh.domain.model.LocalPlan
import dev.wakemesh.domain.model.MessageId
import dev.wakemesh.domain.model.Notice
import dev.wakemesh.domain.model.Occurrence
import dev.wakemesh.domain.model.OccurrenceStamp
import dev.wakemesh.domain.model.Outbound
import dev.wakemesh.domain.model.Phase
import dev.wakemesh.domain.model.PresenceReport
import dev.wakemesh.domain.model.PresenceRule
import dev.wakemesh.domain.model.PresenceSource
import dev.wakemesh.domain.model.PresenceState
import dev.wakemesh.domain.model.PresenceStatus
import dev.wakemesh.domain.model.Ringing
import dev.wakemesh.domain.model.SkipMark
import dev.wakemesh.domain.model.SnoozeVector
import dev.wakemesh.domain.model.TargetPlan
import dev.wakemesh.domain.model.TimeSample
import dev.wakemesh.domain.model.TriggerKey
import dev.wakemesh.domain.model.TriggerPurpose
import dev.wakemesh.domain.model.UnknownPolicy
import dev.wakemesh.domain.model.Dismissal
import java.io.File
import java.time.LocalDate
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

class CodecTest {
    private val day = LocalDate.parse("2027-01-04")
    private val id = occ("2027-01-04")
    private val version = EffectVersion(42, 1, 7)
    private val report = PresenceReport(PresenceStatus.AWAY_CONFIRMED, 10, 20)

    private val header = NodeHeader(
        HOUSEHOLD.copy(controllers = setOf(O)),
        PresenceState(3, 4, report, null, report.copy(status = PresenceStatus.HOME_CONFIRMED)),
        "boot-1",
    )
    private val record = AlarmRecord(
        AlarmId("work"), P, 42, alarm(presence = PresenceRule.HOME_ONLY).copy(unknownPolicy = UnknownPolicy.SILENT, movedRevision = 41),
        stamps = mapOf(day to 1L), skips = mapOf(day to SkipMark(43, true)), effectiveFromUtcMs = 5, materializedOn = day,
        authoredUtcMs = 6, lastGeneration = 8, moves = mapOf(day to 0L, day.plusDays(1) to 40L),
    )
    private val oneShot = alarm().copy(weekdays = emptySet(), oneShotDate = day, privateLabel = null, enabled = false)
    private val occurrence = Occurrence(
        id = id, planRevision = 42, baseUtcMs = 100, firstBaseUtcMs = 90, snoozeSec = 300,
        targets = mapOf(B to TargetPlan(B, 0, PresenceRule.AWAY_ONLY, UnknownPolicy.SILENT, "soft", 110, ArmState.ARMED)),
        phase = Phase.RINGING, tzMismatch = true, generation = 9,
        snooze = SnoozeVector(1, 110, O, MessageId("m1"), 300), ringing = Ringing(TimeSample(111, 5, "boot-1")),
        armFailure = ArmFailure.STORAGE_ERROR, delivery = Delivery(MessageId("m1"), setOf(P, O)), closedUtcMs = 120,
        snoozedAt = TimeSample(109, 4, "boot-1"), movedRevision = 40,
    )
    private val dismissed = occurrence.copy(
        phase = Phase.DISMISSED, ringing = null, dismissal = Dismissal(O, MessageId("m2"), 43),
    )
    private val messages = listOf(
        Outbound.Upsert(alarm().copy(movedRevision = 39), listOf(OccurrenceStamp(day, 7, true, 43), OccurrenceStamp(day.plusDays(1), 8, movedRevision = 38))),
        Outbound.Delete(AlarmId("work"), 44),
        Outbound.Skip(id, 45, true),
        Outbound.Stop(id, 42, 1),
        Outbound.Snooze(id, 42, 1, 110, 300),
        Outbound.Armed(id, 42, 1, 110),
        Outbound.Triggered(id, 42, 1),
        Outbound.Presence(8, PresenceSource.MANUAL, report),
    )
    private val key = TriggerKey(B, id, 42, 1, TriggerPurpose.CHECK)
    private val effects = listOf(
        Effect.ArmTimer(EffectId("e"), version, LocalPlan(key, 110, "soft")),
        Effect.CancelTimer(EffectId("e"), version, key),
        Effect.StartAudio(EffectId("e"), version, id, "soft", 600),
        Effect.StopAudio(EffectId("e"), version, id),
        Effect.Notify(EffectId("e"), version, Notice.MISSED, id.alarmId, id),
        Effect.Notify(EffectId("e"), version, Notice.TZDATA_MISMATCH, id.alarmId, null),
        Effect.RequestSnapshot(EffectId("e"), version, O),
    ) + messages.map { Effect.Broadcast(EffectId("e"), version, MessageId("m"), setOf(P, O), it) }

    private val events = listOf(
        LockedEvent.Snoozed(id, 42, SnoozeVector(1, 110, B, MessageId("m1"), 600), TimeSample(100, 3, "boot-1")),
        LockedEvent.RingStarted(id, 42, 1, TimeSample(111, 5, "boot-1")),
        LockedEvent.Closed(id, 42, 1, Phase.TIMED_OUT, 130),
        LockedEvent.Reopened(id, 42, 1),
        LockedEvent.Stopped(id, 42, MessageId("m2"), 140),
    )

    /** Every stored format with a value that uses all of its fields. */
    private val payloads: Map<String, Pair<ByteArray, (ByteArray) -> Any>> = buildMap {
        put("node", StateCodec.encode(header) to { StateCodec.decodeHeader(it) })
        put("alarm", StateCodec.encode(record) to { StateCodec.decodeAlarm(it) })
        put("alarm-one-shot", StateCodec.encode(record.copy(spec = oneShot)) to { StateCodec.decodeAlarm(it) })
        put("alarm-deleted", StateCodec.encode(record.copy(spec = null)) to { StateCodec.decodeAlarm(it) })
        put("occurrence", StateCodec.encode(occurrence) to { StateCodec.decodeOccurrence(it) })
        put("occurrence-dismissed", StateCodec.encode(dismissed) to { StateCodec.decodeOccurrence(it) })
        effects.forEachIndexed { i, effect -> put("effect-$i", EffectCodec.encode(effect) to { EffectCodec.decodeEffect(it) }) }
        put("journal", LockedJournal.encode(events) to { LockedJournal.decode(it) })
        put("plan", DirectBootPlan.encode(DirectBootPlan(B, 5, listOf(occurrence))) to { DirectBootPlan.decode(it) })
    }

    @Test
    fun `values survive a round trip`() {
        assertEquals(header, StateCodec.decodeHeader(StateCodec.encode(header)))
        listOf(record, record.copy(spec = oneShot), record.copy(spec = null))
            .forEach { assertEquals(it, StateCodec.decodeAlarm(StateCodec.encode(it))) }
        listOf(occurrence, dismissed).forEach { assertEquals(it, StateCodec.decodeOccurrence(StateCodec.encode(it))) }
        effects.forEach { assertEquals(it, EffectCodec.decodeEffect(EffectCodec.encode(it))) }
        assertEquals(events, LockedJournal.decode(LockedJournal.encode(events)))
    }

    /** The same values as they were known to [version] 1, 2 or 3. */
    private fun known(version: Int): Map<String, Any> = buildMap {
        val isFirst = version == 1
        fun AlarmSpec.old() = if (isFirst) copy(movedRevision = 0) else this
        val hasMoves = version >= 3
        val old = if (hasMoves) record else record.copy(moves = emptyMap())
        fun Occurrence.old() = copy(snooze = snooze?.copy(fromOffsetSec = 0))
        put("alarm", old.copy(spec = old.spec?.old()))
        put("alarm-one-shot", old.copy(spec = oneShot))
        put("alarm-deleted", old.copy(spec = null))
        val ringing = (if (isFirst) occurrence.copy(movedRevision = 0) else occurrence).old()
        put("occurrence", ringing)
        // The Stop belonged to the plan that the occurrence had.
        put("occurrence-dismissed", if (isFirst) dismissed.copy(movedRevision = 0, dismissal = Dismissal(O, MessageId("m2"), 42)).old() else dismissed.old())
        put("node", header)
        val oldMessages = messages.map { message ->
            when (message) {
                is Outbound.Upsert ->
                    Outbound.Upsert(message.spec.old(), if (hasMoves) message.stamps else message.stamps.map { it.copy(movedRevision = null) })
                is Outbound.Snooze -> message.copy(fromOffsetSec = 0)
                else -> message
            }
        }
        effects.forEachIndexed { i, effect ->
            put("effect-$i", if (effect is Effect.Broadcast) effect.copy(message = oldMessages[messages.indexOf(effect.message)]) else effect)
        }
        put("journal", events.map { if (it is LockedEvent.Snoozed) it.copy(vector = it.vector.copy(fromOffsetSec = 0)) else it })
        put("plan", DirectBootPlan(B, 5, listOf(ringing)))
    }

    private fun golden(version: Int) = File("src/test/resources/dev/wakemesh/runtime/storage/payloads-v$version.txt")

    @ParameterizedTest
    @ValueSource(ints = [1, 2, 3])
    fun `payloads of older versions are still readable`(version: Int) {
        val expected = known(version)
        val stored = golden(version).readLines().filter { it.isNotBlank() }.associate { line ->
            line.substringBefore(' ') to line.substringAfter(' ').chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        }
        assertEquals(expected.keys, stored.keys)
        stored.forEach { (name, bytes) -> assertEquals(expected[name], payloads.getValue(name).second(bytes), name) }
    }

    /** Set WM_UPDATE_GOLDEN=1 only together with a new payload version. */
    @Test
    fun `bytes of the current version are frozen`() {
        val file = golden(StateCodec.VERSION)
        val actual = payloads.entries.joinToString("") { (name, value) -> "$name ${value.first.toHex()}\n" }
        if (System.getenv("WM_UPDATE_GOLDEN") == "1") {
            file.parentFile?.mkdirs()
            file.writeText(actual)
        }
        assertEquals(file.readText().replace("\r\n", "\n"), actual)
    }

    @Test
    fun `any truncation or unknown version is reported as corrupt data`() {
        payloads.forEach { (name, value) ->
            val (bytes, decode) = value
            for (size in bytes.indices) {
                assertThrows(CorruptDataException::class.java, { decode(bytes.copyOf(size)) }, "$name cut to $size")
            }
            assertThrows(CorruptDataException::class.java) { decode(bytes + 0) }
            assertThrows(CorruptDataException::class.java) { decode(byteArrayOf(9) + bytes.drop(1)) }
        }
    }

    @Test
    fun `damaged bytes never escape as another exception`() {
        payloads.values.forEach { (bytes, decode) ->
            for (index in bytes.indices) {
                val damaged = bytes.copyOf().also { it[index] = (it[index].toInt() xor 0x81).toByte() }
                try {
                    decode(damaged)
                } catch (_: CorruptDataException) {
                    // Expected; some changes still give a valid value and are caught by the checksum of files.
                }
            }
        }
    }

    private fun ByteArray.toHex() = joinToString("") { "%02x".format(it) }
}
