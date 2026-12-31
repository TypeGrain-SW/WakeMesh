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

    override suspend fun create(state: State): StoredState = write(expected = null, previous = null, next = state)

    override suspend fun commit(base: StoredState, next: State): StoredState = write(base.sequence, base.state, next)

    override suspend fun countAttempt(id: EffectId) = guarded { dao.countAttempt(id.value) }

    private suspend fun write(expected: Long?, previous: State?, next: State): StoredState {
        val sequence = (expected ?: 0) + 1
        guarded { dao.apply(expected, RowChanges.between(previous, next, sequence)) }
        return StoredState(next, sequence)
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
