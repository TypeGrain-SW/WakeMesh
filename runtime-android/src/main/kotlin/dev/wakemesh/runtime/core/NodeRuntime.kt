package dev.wakemesh.runtime.core

import dev.wakemesh.domain.model.State
import dev.wakemesh.domain.model.TriggerKey
import dev.wakemesh.runtime.scheduling.EffectExecutor
import dev.wakemesh.runtime.storage.DirectBootStorage
import dev.wakemesh.runtime.storage.Outbox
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
    val mode: StorageMode,
    val store: StateStore,
    val executor: EffectExecutor,
    val outbox: Outbox?,
    loaded: StoredState,
    /** False when neither a database nor a projection gave a plan. */
    private val hasPlan: Boolean,
    private var damaged: Boolean,
) {
    /** Last state that is really on disk; differs from [stored] only while writes fail. */
    private var persisted = loaded
    private var writeFailed = false

    var stored = loaded
        private set

    /** False when the Direct Boot copy is older than the state. */
    var projectionSaved = true

    val storageOk: Boolean get() = !damaged && !writeFailed && projectionSaved && mode != StorageMode.DAMAGED

    /** Null-like node before the first unlock without any plan: nothing is known about it. */
    val isUnknown: Boolean get() = mode == StorageMode.LOCKED && !hasPlan && !damaged

    /**
     * Saves [next]. When the disk refuses and [mustPersist] is false, the node goes on in memory: a due
     * alarm must ring and a Stop must silence it even on a full disk (R4). The next successful commit
     * writes everything that is missing, and until then the node reports that it is not ready.
     */
    suspend fun commit(next: State, mustPersist: Boolean) {
        try {
            persisted = store.commit(persisted, next)
            stored = persisted
            writeFailed = false
        } catch (e: StorageException) {
            writeFailed = true
            if (mustPersist) throw e
            stored = StoredState(next, persisted.sequence)
        }
    }

    /** Without any plan the fired timer itself is the only proof that this node has to ring. */
    suspend fun adoptTimer(key: TriggerKey, directBoot: DirectBootStorage, nowUtcMs: Long) {
        if (hasPlan || mode == StorageMode.FULL || key.occurrenceId in stored.state.occurrences) return
        val emergency = directBoot.emergencyState(key, nowUtcMs)
        val known = stored.state.occurrences
        val state = emergency.state.copy(occurrences = emergency.state.occurrences + known, bootId = stored.state.bootId)
        stored = StoredState(state, emergency.sequence)
        persisted = stored
        damaged = true
    }
}
