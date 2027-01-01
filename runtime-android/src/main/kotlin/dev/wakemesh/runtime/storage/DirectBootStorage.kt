package dev.wakemesh.runtime.storage

import android.content.Context
import dev.wakemesh.domain.model.EffectId
import dev.wakemesh.domain.model.InboxEntry
import dev.wakemesh.domain.model.InboxKey
import dev.wakemesh.domain.model.MessageId
import dev.wakemesh.domain.model.Reply
import dev.wakemesh.domain.model.ResultCode
import dev.wakemesh.domain.model.State
import dev.wakemesh.domain.model.TriggerKey
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Copy of the local plan that must be current before a timer may be reported as ARMED. */
interface PlanProjection {
    /** Returns only after the plan of [stored] is on disk. @throws StorageException otherwise. */
    suspend fun update(stored: StoredState, nowUtcMs: Long)
}

/** Before the first unlock the journal of [DirectBootStorage.lockedStore] already holds every change. */
object LockedProjection : PlanProjection {
    override suspend fun update(stored: StoredState, nowUtcMs: Long) = Unit
}

/**
 * Files in device-protected storage: the plan for Direct Boot and the journal of the locked period.
 * Call it only from the single Core handler.
 */
class DirectBootStorage(directory: File, private val io: CoroutineDispatcher = Dispatchers.IO) : PlanProjection {
    private val plan = DurableFile(directory, "plan", DirectBootPlan::encode, DirectBootPlan::decode)
    private val journal = DurableFile(directory, "journal", LockedJournal::encode, LockedJournal::decode)

    override suspend fun update(stored: StoredState, nowUtcMs: Long) = withContext(io) {
        val next = DirectBootPlan.of(stored, nowUtcMs)
        val current = plan.read()
        val upToDate = current is FileContent.Valid && current.damage == null &&
            current.value.copy(sequence = next.sequence) == next
        if (!upToDate) plan.write(next)
    }

    suspend fun readPlan(): FileContent<DirectBootPlan> = withContext(io) { plan.read() }

    suspend fun readJournal(): FileContent<List<LockedEvent>> = withContext(io) { journal.read() }

    /** Store for the engine until the first unlock. */
    fun lockedStore(): StateStore = LockedStateStore()

    /**
     * [state] of the main store with the events of the locked period and then the [unsaved] ones, which
     * only the memory knew. Nothing is written: commit the result, then call [forgetJournal]. Use it after
     * the first unlock and on every start, before any input is handled; then reduce `Reconcile`.
     *
     * The state remembers in its Inbox how much of the journal it contains. Repeating the merge is
     * therefore safe even when the journal has outlived later outcomes.
     */
    suspend fun merge(state: State, nowUtcMs: Long, unsaved: List<LockedEvent> = emptyList()): State {
        val events = (readJournal() as? FileContent.Valid)?.value.orEmpty()
        val known = (events.size downTo 1).firstOrNull { marker(state, events.take(it)) in state.inbox } ?: 0
        val merged = LockedMerge.merge(state, events.drop(known) + unsaved)
        if (known == events.size) return merged
        val entry = InboxEntry(Reply(ResultCode.APPLIED), nowUtcMs)
        return merged.copy(inbox = merged.inbox + (marker(state, events) to entry))
    }

    /** Call it only when [saved], which contains the merged journal, is on disk. */
    suspend fun forgetJournal(saved: StoredState, nowUtcMs: Long) {
        // An unreadable journal stays for diagnostics.
        val events = (readJournal() as? FileContent.Valid)?.value ?: return
        // The merge may have failed to read what is readable now. Such a journal waits for the next start.
        if (events.isNotEmpty() && marker(saved.state, events) !in saved.state.inbox) return
        // The plan must know the outcome before the journal forgets it.
        update(saved, nowUtcMs)
        withContext(io) { journal.delete() }
    }

    private fun marker(state: State, events: List<LockedEvent>) =
        InboxKey(state.self, MessageId("journal-${UUID.nameUUIDFromBytes(LockedJournal.identity(events))}"))

    /**
     * State for [EmergencyPlan]; a Stop that is still readable in the journal keeps the node silent.
     * A Snooze of the journal counts from the delay of the emergency plan: the real one is lost with the plan,
     * and the difference would postpone this ring.
     */
    suspend fun emergencyState(key: TriggerKey, nowUtcMs: Long): StoredState {
        val events = (readJournal() as? FileContent.Valid)?.value.orEmpty()
        val counted = events.map {
            if (it is LockedEvent.Snoozed) it.copy(vector = it.vector.copy(fromOffsetSec = EmergencyPlan.OFFSET_SEC)) else it
        }
        return StoredState(LockedMerge.merge(EmergencyPlan.stateFor(key, nowUtcMs), counted), events.size.toLong())
    }

    private inner class LockedStateStore : StateStore {
        override suspend fun load(): LoadResult = withContext(io) {
            when (val content = plan.read()) {
                FileContent.Missing -> LoadResult.Empty
                is FileContent.Corrupt -> LoadResult.Unreadable(content.cause)
                is FileContent.Valid -> {
                    val events = journal.read()
                    val known = (events as? FileContent.Valid)?.value.orEmpty()
                    val damage = content.damage
                        ?: (events as? FileContent.Valid)?.damage
                        ?: (events as? FileContent.Corrupt)?.cause
                    val state = LockedMerge.merge(content.value.toState(), known)
                    LoadResult.Loaded(StoredState(state, known.size.toLong()), damage)
                }
            }
        }

        override suspend fun create(state: State): StoredState =
            throw StorageException("A node cannot be set up before the first unlock")

        /** Only outcomes are saved: timers and sound are rebuilt from the plan and the journal. */
        override suspend fun commit(
            base: StoredState,
            next: State,
            group: GroupRecord?,
            farewells: Map<String, GroupRecord>,
            keyChanges: Map<String, KeyChange>,
            wasRemoved: Boolean,
        ): StoredState = withContext(io) {
            val events = LockedJournal.between(base.state, next)
            if (events.isEmpty()) return@withContext base.copy(state = next)
            val known = (journal.read() as? FileContent.Valid)?.value.orEmpty()
            if (known.size.toLong() != base.sequence) throw StaleCommitException(base.sequence, known.size.toLong())
            val all = known + events
            journal.write(all)
            StoredState(next, all.size.toLong())
        }

        override suspend fun countAttempt(id: EffectId) = Unit
    }

    companion object {
        fun open(context: Context): DirectBootStorage =
            DirectBootStorage(File(context.createDeviceProtectedStorageContext().filesDir, "direct-boot"))
    }
}
