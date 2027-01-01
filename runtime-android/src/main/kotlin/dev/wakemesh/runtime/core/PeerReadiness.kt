package dev.wakemesh.runtime.core

import dev.wakemesh.domain.model.DeviceId
import dev.wakemesh.protocol.Readiness
import dev.wakemesh.protocol.v1.DeviceStatus
import dev.wakemesh.runtime.storage.NotReadyStore
import dev.wakemesh.runtime.storage.StorageException

/**
 * What the peers have last told about their ability to ring. A receipt of a timer stays true when the timer is lost
 * later or when "Do not disturb" mutes it, so the peer tells that itself. Every connection brings it again, and only
 * the bad news is also in [store]: until the next connection nothing else would take back the receipts.
 *
 * @param saved what [store] had at the start, null if it could not be read
 */
internal class PeerReadiness(private val store: NotReadyStore, saved: Set<String>?, private val log: (String) -> Unit) {
    private class Known(val seq: Long, val isReady: Boolean?, val isOfThisLink: Boolean)

    private val known = HashMap<DeviceId, Known>()
    private val unclear = HashSet<DeviceId>()

    /** Null until the disk could be read: nobody knows then which rows are out of date. */
    private var onDisk: MutableSet<String>? = saved?.let(::withSaved)

    /** What a device has told meanwhile is newer than its row. */
    private fun withSaved(rows: Set<String>): MutableSet<String> {
        rows.forEach { known.putIfAbsent(DeviceId(it), Known(seq = 0, isReady = false, isOfThisLink = false)) }
        return rows.toMutableSet()
    }

    /** The peer may have started again with a smaller number. What it has told stays true until it tells something else. */
    fun onLinkUp(peer: DeviceId) {
        known[peer]?.let { known[peer] = Known(it.seq, it.isReady, isOfThisLink = false) }
    }

    suspend fun onStatus(peer: DeviceId, status: DeviceStatus) {
        unclear -= peer
        val last = known[peer]
        if (last != null && last.isOfThisLink && status.seq < last.seq) return
        val isReady = when (status.readiness) {
            Readiness.READY.name -> true
            Readiness.NOT_READY.name -> false
            else -> null
        }
        known[peer] = Known(status.seq, isReady, isOfThisLink = true)
        save()
    }

    /** By the clock here the status of [peer] is too old, so one of the two clocks is wrong. */
    fun onExpired(peer: DeviceId) {
        unclear += peer
    }

    /** Forgets everybody else and repeats what the disk has refused. */
    suspend fun retain(members: Set<DeviceId>) {
        rows()
        known.keys.retainAll(members)
        unclear.retainAll(members)
        save()
    }

    private suspend fun rows(): MutableSet<String>? = onDisk ?: try {
        withSaved(store.load()).also { onDisk = it }
    } catch (_: StorageException) {
        log("The readiness of the devices is still unreadable")
        null
    }

    /** A full disk must not hold up the messages of the peer: the next check tries again. */
    private suspend fun save() {
        val rows = rows() ?: return
        val wanted = known.filterValues { it.isReady == false }.keys.map { it.value }.toSet()
        try {
            (wanted - rows).forEach {
                store.add(it)
                rows += it
            }
            (rows - wanted).forEach {
                store.remove(it)
                rows -= it
            }
        } catch (_: StorageException) {
            log("The readiness of a device was not saved")
        }
    }

    fun notReady(members: Set<DeviceId>): Set<String> =
        known.filter { (peer, last) -> peer in members && last.isReady == false }.map { it.key.value }.toSet()

    /** While the disk is unreadable, also everybody who has not told anything since the start. */
    fun unclear(members: Set<DeviceId>): Set<String> =
        members.filter { it in unclear || onDisk == null && it !in known }.map { it.value }.toSet()
}
