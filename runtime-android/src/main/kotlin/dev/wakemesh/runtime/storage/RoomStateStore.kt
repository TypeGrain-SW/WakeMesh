package dev.wakemesh.runtime.storage

import android.database.SQLException
import dev.wakemesh.domain.model.EffectId
import dev.wakemesh.domain.model.State

/** [StateStore] in credential-protected storage. Usable only after the first unlock. */
class RoomStateStore(database: WakeMeshDatabase) : StateStore {
    private val dao = database.stateDao()

    override suspend fun load(): LoadResult = try {
        dao.readAll()?.let { LoadResult.Loaded(it.toStored()) } ?: LoadResult.Empty
    } catch (e: SQLException) {
        LoadResult.Unreadable(e)
    } catch (e: IllegalStateException) {
        // Room reports a missing migration or a schema mismatch this way.
        LoadResult.Unreadable(e)
    } catch (e: StorageException) {
        LoadResult.Unreadable(e)
    }

    override suspend fun create(state: State): StoredState = write(null, StoredState(state, 1))

    override suspend fun commit(
        base: StoredState,
        next: State,
        group: GroupRecord?,
        farewells: Map<String, GroupRecord>,
        keyChanges: Map<String, KeyChange>,
        wasRemoved: Boolean,
    ): StoredState = write(base, StoredState(next, base.sequence + 1, group, farewells, keyChanges, wasRemoved))

    override suspend fun countAttempt(id: EffectId) = guarded { dao.countAttempt(id.value) }

    private suspend fun write(base: StoredState?, next: StoredState): StoredState {
        guarded { dao.apply(base?.sequence, RowChanges.between(base, next)) }
        return next
    }
}

/** Turns database failures into the platform-neutral [StorageException]. */
internal inline fun <T> guarded(block: () -> T): T = try {
    block()
} catch (e: SQLException) {
    throw StorageException("Database operation failed", e)
} catch (e: IllegalStateException) {
    throw StorageException("Database is not usable", e)
}
