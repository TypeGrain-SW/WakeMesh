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
 * @param saved what [store] had at the start
 */
internal class PeerReadiness(private val store: NotReadyStore, saved: Set<String>, private val log: (String) -> Unit) {
    private class Known(val seq: Long, val isReady: Boolean?, val isOfThisLink: Boolean)

    private val known = saved.associateTo(HashMap()) { DeviceId(it) to Known(seq = 0, isReady = false, isOfThisLink = false) }
    private val onDisk = saved.toMutableSet()
    private val unclear = HashSet<DeviceId>()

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
        known.keys.retainAll(members)
        unclear.retainAll(members)
        save()
    }

    /** A full disk must not hold up the messages of the peer: the next check tries again. */
    private suspend fun save() {
        val wanted = known.filterValues { it.isReady == false }.keys.map { it.value }.toSet()
        try {
            (wanted - onDisk).forEach {
                store.add(it)
                onDisk += it
            }
            (onDisk - wanted).forEach {
                store.remove(it)
                onDisk -= it
            }
        } catch (_: StorageException) {
            log("The readiness of a device was not saved")
        }
    }

    fun notReady(members: Set<DeviceId>): Set<String> =
        known.filter { (peer, last) -> peer in members && last.isReady == false }.map { it.key.value }.toSet()

    fun unclear(members: Set<DeviceId>): Set<String> = unclear.filter { it in members }.map { it.value }.toSet()
}
