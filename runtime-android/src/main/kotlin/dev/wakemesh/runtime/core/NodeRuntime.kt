package dev.wakemesh.runtime.core

import dev.wakemesh.domain.model.State
import dev.wakemesh.domain.model.TriggerKey
import dev.wakemesh.runtime.scheduling.EffectExecutor
import dev.wakemesh.runtime.storage.DirectBootStorage
import dev.wakemesh.runtime.storage.GroupRecord
import dev.wakemesh.runtime.storage.KeyChange
import dev.wakemesh.runtime.storage.LockedEvent
import dev.wakemesh.runtime.storage.LockedJournal
import dev.wakemesh.runtime.storage.StateStore
import dev.wakemesh.runtime.storage.StorageException
import dev.wakemesh.runtime.storage.StoredState

internal enum class StorageMode {
    /** Main database. The only mode in which plans may be edited. */
    FULL,

    /** Before the first unlock: projection and journal. */
    LOCKED,

    /** Unlocked, but the main database cannot be read: the projection keeps the alarms alive. */
    DAMAGED,
}

/** Opened storage with the state of the node. Used only by the serial handler. */
internal class NodeRuntime(
    mode: StorageMode,
    val store: StateStore,
    val executor: EffectExecutor,
    /** Only with the main database. */
    val delivery: NodeDelivery?,
    /** Last state that is really on disk. */
    private var persisted: StoredState,
    /** State to go on with. It may already contain outcomes that the next commit has to save. */
    current: State,
    /** False when neither a database nor a projection gave a plan. */
    private val hasPlan: Boolean,
    private var damaged: Boolean,
    /** Drops the journal of the locked period. Called with a state on disk that contains it. */
    private val forgetJournal: suspend (StoredState) -> Unit = {},
) {
    private var writeFailed = false
    private var journalPending = mode == StorageMode.FULL
    private var journalStuck = false

    var mode = mode
        private set

    var stored = persisted.copy(state = current)
        private set

    /** False when the Direct Boot copy is older than the state. */
    var projectionSaved = true

    val storageOk: Boolean get() = !damaged && !writeFailed && !journalStuck && projectionSaved && mode != StorageMode.DAMAGED

    /** False while the memory knows more than the disk. */
    val isSaved: Boolean get() = stored === persisted

    /** Null-like node before the first unlock without any plan: nothing is known about it. */
    val isUnknown: Boolean get() = mode == StorageMode.LOCKED && !hasPlan && !damaged

    /**
     * Saves [next]. When the disk refuses and [mustPersist] is false, the node goes on in memory: a due
     * alarm must ring and a Stop must silence it even on a full disk (R4). The next successful commit
     * writes everything that is missing, and until then the node reports that it is not ready.
     */
    suspend fun commit(
        next: State,
        mustPersist: Boolean,
        group: GroupRecord? = persisted.group,
        farewells: Map<String, GroupRecord> = persisted.farewells,
        keyChanges: Map<String, KeyChange> = persisted.keyChanges,
        wasRemoved: Boolean = persisted.wasRemoved,
    ) {
        try {
            persisted = store.commit(persisted, next, group, farewells, keyChanges, wasRemoved)
            stored = persisted
            writeFailed = false
            clearJournal()
        } catch (e: StorageException) {
            writeFailed = true
            if (mustPersist) throw e
            stored = persisted.copy(state = next)
        }
    }

    /** The main state is saved with the journal in it, so a failure here loses nothing and is repeated. */
    private suspend fun clearJournal() {
        if (!journalPending) return
        try {
            forgetJournal(persisted)
            journalPending = false
            journalStuck = false
        } catch (_: StorageException) {
            journalStuck = true
        }
    }

    /** Outcomes that only the memory knows. Another runtime must take them over. */
    fun unsaved(): List<LockedEvent> = LockedJournal.between(persisted.state, stored.state)

    /** Unlocked, but the main storage does not open: the same projection goes on with all it knows. */
    fun becomeDamaged() {
        mode = StorageMode.DAMAGED
    }

    /** Without any plan the fired timer itself is the only proof that this node has to ring. */
    suspend fun adoptTimer(key: TriggerKey, directBoot: DirectBootStorage, nowUtcMs: Long) {
        if (hasPlan || mode == StorageMode.FULL || key.occurrenceId in stored.state.occurrences) return
        val emergency = directBoot.emergencyState(key, nowUtcMs)
        fun with(known: State) = StoredState(
            emergency.state.copy(occurrences = emergency.state.occurrences + known.occurrences, bootId = known.bootId),
            emergency.sequence,
        )
        persisted = with(persisted.state)
        stored = with(stored.state)
        damaged = true
    }
}
