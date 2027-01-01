package dev.wakemesh.runtime.storage

import dev.wakemesh.domain.engine.WakeEngine
import dev.wakemesh.domain.model.Authority
import dev.wakemesh.domain.model.Effect
import dev.wakemesh.domain.model.InboxEntry
import dev.wakemesh.domain.model.InboxKey
import dev.wakemesh.domain.model.Input
import dev.wakemesh.domain.model.MessageId
import dev.wakemesh.domain.model.Origin
import dev.wakemesh.domain.model.Outbound
import dev.wakemesh.domain.model.Phase
import dev.wakemesh.domain.model.PresenceReport
import dev.wakemesh.domain.model.PresenceRule
import dev.wakemesh.domain.model.PresenceState
import dev.wakemesh.domain.model.PresenceStatus
import dev.wakemesh.domain.model.ReconcileReason
import dev.wakemesh.domain.model.Reply
import dev.wakemesh.domain.model.ResultCode
import dev.wakemesh.domain.model.SnoozeVector
import dev.wakemesh.domain.model.State
import dev.wakemesh.domain.model.TimeSample
import dev.wakemesh.domain.model.TriggerKey
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class LockedMergeTest {
    @TempDir
    lateinit var root: File

    private val today = occ("2027-01-04")
    private val evening = at("2027-01-03T22:00")
    private val base = at("2027-01-04T07:00")
    private val planned = WakeEngine().reduce(emptyState(), upsert(alarm(), evening), FakeClock(evening).now()).state

    private val ring = LockedEvent.RingStarted(today, 42, 0, TimeSample(base, 1, "boot-2"))
    private val snooze = snoozed(1, base + 600_000, "s1")
    private val stop = LockedEvent.Stopped(today, 42, MessageId("x1"), base + 60_000)

    private fun snoozed(round: Int, resume: Long, message: String, revision: Long = 42) =
        LockedEvent.Snoozed(today, revision, SnoozeVector(round, resume, B, MessageId(message)), TimeSample(resume - 600_000, 1, "boot-2"))

    private fun merge(vararg events: LockedEvent, state: State = planned) = LockedMerge.merge(state, events.toList())

    private fun State.today() = occurrences.getValue(today)

    @Test
    fun `stop wins over any snooze in every order`() {
        val events = listOf(ring, snooze, stop, snoozed(3, base + 900_000, "s3"))
        val results = permutations(events).map { LockedMerge.merge(planned, it) }
        assertEquals(1, results.toSet().size)
        assertEquals(Phase.DISMISSED, results.first().today().phase)
    }

    @Test
    fun `a journal that was unreadable during the merge is not deleted`(@TempDir directory: File) = runTest {
        val storage = DirectBootStorage(directory, Dispatchers.Unconfined)
        storage.update(StoredState(planned, 1), evening)
        val locked = (storage.lockedStore().load() as LoadResult.Loaded).stored
        storage.lockedStore().commit(locked, LockedMerge.merge(locked.state, listOf(ring, stop)))
        val journal = File(directory, "journal")
        val written = journal.readBytes()

        journal.writeBytes(ByteArray(3))
        val without = storage.merge(planned, base)
        journal.writeBytes(written)
        storage.forgetJournal(StoredState(without, 2), base)
        assertTrue(journal.exists())

        val merged = storage.merge(without, base)
        assertEquals(Phase.DISMISSED, merged.today().phase)
        storage.forgetJournal(StoredState(merged, 3), base)
        assertFalse(journal.exists())
    }

    @Test
    fun `merging twice changes nothing`() {
        listOf(listOf(ring), listOf(ring, snooze), listOf(ring, snooze, stop)).forEach { events ->
            val once = LockedMerge.merge(planned, events)
            assertEquals(once, LockedMerge.merge(once, events))
        }
    }

    @Test
    fun `stop is announced to the other nodes and kept for duplicates`() {
        val merged = merge(ring, stop)
        val sent = merged.pendingEffects.values.filterIsInstance<Effect.Broadcast>().single { it.messageId.value == "x1" }
        assertEquals(setOf(P, O), sent.recipients)
        assertEquals(Outbound.Stop(today, 42, 0), sent.message)
        assertEquals(setOf(P, O), merged.today().delivery?.unconfirmed)
        assertTrue(merged.inbox.keys.any { it.senderId == B && it.messageId.value == "x1" })
        assertTrue(merged.pendingEffects.values.none { it is Effect.ArmTimer && it.plan.key.occurrenceId == today })
    }

    @Test
    fun `snooze moves all targets and only the last one is sent`() {
        val merged = merge(ring, snooze, snoozed(2, base + 1_200_000, "s2"))
        assertEquals(Phase.SNOOZED, merged.today().phase)
        assertEquals(base + 1_200_000, merged.today().targets.getValue(B).triggerUtcMs)
        assertEquals(base + 1_500_000, merged.today().targets.getValue(O).triggerUtcMs)
        val sent = merged.pendingEffects.values.filterIsInstance<Effect.Broadcast>().filter { it.message is Outbound.Snooze }
        assertEquals(listOf("s2"), sent.map { it.messageId.value })
    }

    @Test
    fun `a snooze on a delayed station keeps its time and its delay for the others`() {
        val vector = SnoozeVector(1, base + 900_000, B, MessageId("s1"), fromOffsetSec = 120)
        val merged = merge(ring, LockedEvent.Snoozed(today, 42, vector, TimeSample(base + 300_000, 1, "boot-2")))
        assertEquals(base + 900_000, merged.today().targets.getValue(B).triggerUtcMs)
        assertEquals(base + 900_000 + 180_000, merged.today().targets.getValue(O).triggerUtcMs)
        val sent = merged.pendingEffects.values.filterIsInstance<Effect.Broadcast>().single { it.message is Outbound.Snooze }
        assertEquals(Outbound.Snooze(today, 42, 1, base + 900_000, 120), sent.message)
    }

    @Test
    fun `a snooze of an emergency ring keeps the chosen time when the plan is readable again`() {
        val station = planned.copy(self = O)
        val key = TriggerKey(O, today, 42, 0)
        val clock = FakeClock(base + 300_000)
        val engine = WakeEngine()
        val before = EmergencyPlan.stateFor(key, clock.now().utcMs)
        val ringing = engine.reduce(before, Input.Reconcile(ReconcileReason.BOOT), clock.now()).state
        assertEquals(Phase.RINGING, ringing.today().phase)
        val origin = Origin.Local(Authority.PUBLIC, MessageId("s1"))
        val snoozed = engine.reduce(ringing, Input.LocalSnooze(origin, today, 600), clock.now()).state
        assertEquals(base + 900_000, snoozed.today().targets.getValue(O).triggerUtcMs)

        val merged = LockedMerge.merge(station, LockedJournal.between(before, snoozed))
        assertEquals(base + 900_000, merged.today().targets.getValue(O).triggerUtcMs)
    }

    /** The timer may come a little early; it must not wait for the delay that only the lost plan knew. */
    @Test
    fun `a snooze from the journal rings on time when the plan is lost`() = runTest {
        listOf(0, 300).forEach { offset ->
            listOf(-3_000L, -200L, 50L).forEach { shift ->
                val directory = File(root, "$offset$shift")
                val storage = DirectBootStorage(directory, Dispatchers.Unconfined)
                storage.update(StoredState(planned.copy(self = O), 1), evening)
                val locked = (storage.lockedStore().load() as LoadResult.Loaded).stored
                val resume = base + 900_000
                val vector = SnoozeVector(1, resume, O, MessageId("s1"), fromOffsetSec = offset)
                val event = LockedEvent.Snoozed(today, 42, vector, TimeSample(base + 300_000, 1, "boot-2"))
                storage.lockedStore().commit(locked, LockedMerge.merge(locked.state, listOf(event)))

                val key = TriggerKey(O, today, 42, 1)
                val clock = FakeClock(resume + shift)
                val emergency = storage.emergencyState(key, clock.now().utcMs).state
                val fired = WakeEngine().reduce(emergency, Input.TimerFired(key), clock.now()).state
                assertEquals(Phase.RINGING, fired.today().phase, "offset $offset, $shift ms")
            }
        }
    }

    /** The app was updated while the journal could not be deleted: its mark was made from the old bytes. */
    @Test
    fun `a journal of version 1 that is already merged stays recognised`() = runTest {
        val bytes = File("src/test/resources/dev/wakemesh/runtime/storage/payloads-v1.txt").readLines()
            .single { it.startsWith("journal ") }.substringAfter(' ').chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        DurableFile(root, "journal", { raw: ByteArray -> raw }, { it }).write(bytes)
        val storage = DirectBootStorage(root, Dispatchers.Unconfined)
        assertEquals(Phase.DISMISSED, storage.merge(planned, base).today().phase, "an unknown journal is merged")

        val mark = InboxKey(planned.self, MessageId("journal-${UUID.nameUUIDFromBytes(bytes)}"))
        val known = planned.copy(inbox = planned.inbox + (mark to InboxEntry(Reply(ResultCode.APPLIED), base)))
        assertEquals(known, storage.merge(known, base))
        storage.forgetJournal(StoredState(known, 2), base)
        assertEquals(FileContent.Missing, storage.readJournal())
    }

    @Test
    fun `a date moved to a later time is not touched by the journal of the old time`() {
        val moved = edited("08:00", movedRevision = 43)
        val events = listOf(ring, snooze, stop)
        permutations(events).forEach { order ->
            val merged = LockedMerge.merge(moved, order)
            val today = merged.today()
            assertEquals(moved.today(), today.copy(delivery = null))
            // Another node may still play the old time.
            val sent = merged.pendingEffects.values.filterIsInstance<Effect.Broadcast>().map { it.message }
            assertEquals(listOf(Outbound.Stop(this.today, 42, 1)), sent.filter { it !is Outbound.Armed })
            assertEquals(merged, LockedMerge.merge(merged, order))
        }
        val clock = FakeClock(base + 1_000_000).also { it.reboot() }
        val next = WakeEngine().reduce(merge(ring, stop, state = moved), Input.Reconcile(ReconcileReason.BOOT), clock.now()).state
        assertEquals(at("2027-01-04T08:00"), next.today().targets.getValue(B).triggerUtcMs)
        assertEquals(Phase.PENDING_ARM, next.today().phase)
    }

    @Test
    fun `an old stop ends a date that was edited but not moved later`() {
        listOf("07:00", "06:30").forEach { time ->
            val merged = merge(ring, stop, state = edited(time, movedRevision = 0))
            assertEquals(Phase.DISMISSED, merged.today().phase)
            assertEquals(42, merged.today().dismissal?.planRevision)
        }
    }

    @Test
    fun `a stop merged after the edit lets the later time ring`() {
        val clock = FakeClock(base).also { it.reboot() }
        val engine = WakeEngine()
        val ringing = engine.reduce(planned, Input.Reconcile(ReconcileReason.BOOT), clock.now()).state
        val plan = upsert(alarm(time = "08:00", revision = 43).copy(movedRevision = 43), base + 1_000)
        val pending = engine.reduce(ringing, plan, clock.now()).state
        assertEquals(42, pending.today().planRevision)
        val merged = merge(stop, state = pending)
        assertEquals(Phase.DISMISSED, merged.today().phase)
        val next = engine.reduce(merged, Input.Reconcile(ReconcileReason.PROCESS_RESTART), clock.now()).state
        assertEquals(43, next.today().planRevision)
        assertEquals(Phase.PENDING_ARM, next.today().phase)
        assertNull(next.today().dismissal)
    }

    private fun edited(time: String, movedRevision: Long): State {
        val spec = alarm(time = time, revision = 43).copy(movedRevision = movedRevision)
        return WakeEngine().reduce(planned, upsert(spec, evening + 1), FakeClock(evening + 1).now()).state
    }

    @Test
    fun `a removed alarm is not revived`() {
        val state = planned.copy(occurrences = planned.occurrences - today)
        assertEquals(state, merge(ring, snooze, stop, state = state))
    }

    @Test
    fun `an outcome of an old round does not end a newer one`() {
        val merged = merge(ring, LockedEvent.Closed(today, 42, 0, Phase.TIMED_OUT, base + 600_000), snooze)
        assertEquals(Phase.SNOOZED, merged.today().phase)
    }

    /** After a full discharge the clock may be wrong until the network corrects it. */
    @Test
    fun `a false end of the locked period does not cancel the real ring`() {
        val missed = LockedEvent.Closed(today, 42, 0, Phase.MISSED, base + 86_400_000)
        val reopened = LockedEvent.Reopened(today, 42, 0)
        assertEquals(Phase.PENDING_ARM, merge(missed, reopened).today().phase)
        val ringing = merge(missed, reopened, ring)
        assertEquals(Phase.RINGING, ringing.today().phase)
        assertEquals(ringing, merge(missed, reopened, ring, state = ringing))
    }

    @Test
    fun `the journal records every local change of the engine`() {
        val clock = FakeClock(base + 86_400_000).also { it.reboot() }
        val engine = WakeEngine()
        val plan = DirectBootPlan.of(StoredState(planned, 1), evening).toState()
        val boot = Input.Reconcile(ReconcileReason.BOOT)
        val wrong = engine.reduce(plan, boot, clock.now()).state
        assertEquals(Phase.MISSED, wrong.today().phase)
        clock.utcMs = base - 60_000
        val corrected = engine.reduce(wrong, Input.Reconcile(ReconcileReason.TIME_SET), clock.now()).state
        val journal = LockedJournal.between(plan, wrong) + LockedJournal.between(wrong, corrected)
        assertEquals(Phase.PENDING_ARM, LockedMerge.merge(plan, journal).today().phase)
    }

    @Test
    fun `reconcile after a merge neither repeats a finished ring nor touches tomorrow`() {
        val clock = FakeClock(base + 300_000).also { it.reboot() }
        val merged = merge(ring, stop)
        val next = WakeEngine().reduce(merged, Input.Reconcile(ReconcileReason.BOOT), clock.now())
        assertTrue(next.effects.none { it is Effect.StartAudio })
        val armed = next.effects.filterIsInstance<Effect.ArmTimer>().map { it.plan.key.occurrenceId }
        assertEquals(listOf(occ("2027-01-05")), armed)
    }

    @Test
    fun `the plan holds nothing private`() {
        val plan = DirectBootPlan.of(StoredState(planned, 3), evening)
        val text = DirectBootPlan.encode(plan).toString(Charsets.ISO_8859_1)
        assertFalse(text.contains(SECRET_LABEL))
        assertFalse(text.contains(ZONE.id))
        assertTrue(plan.occurrences.all { it.targets.keys == setOf(B) && it.delivery == null })
        assertTrue(plan.toState().alarms.isEmpty())
    }

    @Test
    fun `a sound name that is not technical is replaced`() {
        val spec = alarm().let { it.copy(targets = it.targets.map { t -> t.copy(soundProfile = "Songs/Anna.mp3") }) }
        val state = WakeEngine().reduce(emptyState(), upsert(spec, evening), FakeClock(evening).now()).state
        val plan = DirectBootPlan.of(StoredState(state, 1), evening)
        assertTrue(plan.occurrences.all { it.targets.getValue(B).soundProfile == "default" })
    }

    @Test
    fun `confirmed absence stays silent before unlock and doubt rings`() {
        val away = PresenceReport(PresenceStatus.AWAY_CONFIRMED, evening, base + 1)
        fun phaseAtRing(presence: PresenceState): Phase {
            val state = WakeEngine().reduce(
                emptyState().copy(presence = presence), upsert(alarm(presence = PresenceRule.HOME_ONLY), evening), FakeClock(evening).now(),
            ).state
            val clock = FakeClock(base).also { it.reboot() }
            val locked = DirectBootPlan.of(StoredState(state, 1), evening).toState()
            return WakeEngine().reduce(locked, Input.Reconcile(ReconcileReason.BOOT), clock.now()).state.today().phase
        }
        assertEquals(Phase.SUPPRESSED, phaseAtRing(PresenceState(automatic = away)))
        assertEquals(Phase.RINGING, phaseAtRing(PresenceState(automatic = away.copy(validUntilUtcMs = base - 1))))
    }

    private fun <T> permutations(items: List<T>): List<List<T>> =
        if (items.isEmpty()) listOf(emptyList()) else items.flatMap { item -> permutations(items - item).map { listOf(item) + it } }
}
