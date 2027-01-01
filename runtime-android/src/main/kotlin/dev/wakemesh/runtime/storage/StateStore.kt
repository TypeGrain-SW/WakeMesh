package dev.wakemesh.runtime.storage

import dev.wakemesh.domain.model.EffectId
import dev.wakemesh.domain.model.State

/** State together with the number of the commit that produced it. [group] is null while the node is alone. */
/**
 * @property farewells removed devices that have not confirmed it yet, by device ID. Each with the last composition
 * that it was in: only with that one it still understands this node.
 * @property keyChanges devices that may not know the present signing key of this owner, by device ID
 * @property wasRemoved the owner has taken this station out of the group, and the person has not seen that yet
 */
data class StoredState(
    val state: State,
    val sequence: Long,
    val group: GroupRecord? = null,
    val farewells: Map<String, GroupRecord> = emptyMap(),
    val keyChanges: Map<String, KeyChange> = emptyMap(),
    val wasRemoved: Boolean = false,
)

sealed interface LoadResult {
    /** [damage] is set when a part of the data was lost and an older version is used. */
    data class Loaded(val stored: StoredState, val damage: Exception? = null) : LoadResult

    /** Nothing was ever saved: the node is not set up. */
    data object Empty : LoadResult

    /** Data exists but cannot be read. It is kept on disk; it must not be treated as [Empty]. */
    data class Unreadable(val cause: Exception) : LoadResult
}

/**
 * Durable state of one node for the single Core handler:
 * [load] once, then for every input `reduce` -> [commit] -> run the effects.
 */
interface StateStore {
    suspend fun load(): LoadResult

    /** Saves the first state of a new node. */
    suspend fun create(state: State): StoredState

    /**
     * Atomically replaces [base] by [next] together with its Inbox, pending effects, [group], [farewells],
     * [keyChanges] and [wasRemoved].
     *
     * @throws StaleCommitException when [base] is not the last commit.
     * @throws StorageException when nothing was saved; the effects must not run then.
     */
    suspend fun commit(
        base: StoredState,
        next: State,
        group: GroupRecord? = base.group,
        farewells: Map<String, GroupRecord> = base.farewells,
        keyChanges: Map<String, KeyChange> = base.keyChanges,
        wasRemoved: Boolean = base.wasRemoved,
    ): StoredState

    /** Diagnostic counter of executions of a pending effect. */
    suspend fun countAttempt(id: EffectId)
}

open class StorageException(message: String, cause: Throwable? = null) : Exception(message, cause)

class StaleCommitException(expected: Long?, actual: Long?) :
    StorageException("Expected commit $expected, but the last one is $actual")
