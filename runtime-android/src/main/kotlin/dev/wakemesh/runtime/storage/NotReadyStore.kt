package dev.wakemesh.runtime.storage

/**
 * Devices that have told that an alarm may not ring there. Without this a restart would show their old receipts again
 * until the next connection. Every function throws a [StorageException] when the disk fails.
 */
interface NotReadyStore {
    suspend fun load(): Set<String>

    suspend fun add(deviceId: String)

    suspend fun remove(deviceId: String)
}

class RoomNotReadyStore(database: WakeMeshDatabase) : NotReadyStore {
    private val dao = database.notReadyDao()

    override suspend fun load(): Set<String> = guarded { dao.all() }.toSet()

    override suspend fun add(deviceId: String) = guarded { dao.add(NotReadyRow(deviceId)) }

    override suspend fun remove(deviceId: String) = guarded { dao.delete(deviceId) }
}
