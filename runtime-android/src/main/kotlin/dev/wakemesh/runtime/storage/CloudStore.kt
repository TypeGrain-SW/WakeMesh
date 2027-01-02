package dev.wakemesh.runtime.storage

import com.google.protobuf.ByteString
import dev.wakemesh.channel.cloud.CloudPosition

/**
 * What this node knows about the group at the relay under [route]. When the composition has another route or none, the
 * owner still has to delete this one.
 *
 * @property position everything up to it is saved here
 * @property rosterEpoch only the owner: the epoch of the last list of members that the relay has taken, 0 before the first one
 * @property ownerKey only the owner: its signing key in that list. Saved before the first list goes out, null until then
 */
data class CloudRecord(
    val route: String,
    val position: CloudPosition = CloudPosition(),
    val rosterEpoch: Long = 0,
    val ownerKey: ByteString? = null,
)

/** Every function throws a [StorageException] when the disk fails. */
interface CloudStore {
    suspend fun load(): CloudRecord?

    /** Replaces the record of any earlier route. */
    suspend fun save(record: CloudRecord)
}

class RoomCloudStore(database: WakeMeshDatabase) : CloudStore {
    private val dao = database.cloudDao()

    override suspend fun load(): CloudRecord? = guarded { dao.find() }?.run {
        CloudRecord(route, CloudPosition(cursor, losses), rosterEpoch, ownerKey?.let(ByteString::copyFrom))
    }

    override suspend fun save(record: CloudRecord) = guarded {
        dao.put(
            CloudRow(
                route = record.route, cursor = record.position.cursor, losses = record.position.losses,
                rosterEpoch = record.rosterEpoch, ownerKey = record.ownerKey?.toByteArray(),
            ),
        )
    }
}
