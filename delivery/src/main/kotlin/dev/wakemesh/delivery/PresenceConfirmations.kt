package dev.wakemesh.delivery

import dev.wakemesh.domain.model.DeviceId

/**
 * Which peers are known to have the manual presence of the owner. A peer without the last one may stay silent after
 * the owner has come back early, or ring after the owner has left. Volatile: after a restart nothing is known, and
 * the next connection sends the present one again.
 */
class PresenceConfirmations {
    private val confirmed = HashMap<DeviceId, Long>()
    private val changed = HashMap<DeviceId, Long>()

    fun isConfirmed(peer: DeviceId, seq: Long) = (confirmed[peer] ?: 0) >= seq

    /** A change made since the start of the process did not reach [peer] yet. */
    fun isWaiting(peer: DeviceId) = changed[peer]?.let { !isConfirmed(peer, it) } == true

    internal fun onChanged(peers: Set<DeviceId>, seq: Long) = peers.forEach { changed[it] = seq }

    internal fun onConfirmed(peer: DeviceId, seq: Long) {
        confirmed[peer] = maxOf(confirmed[peer] ?: 0, seq)
    }

    /** A device that comes back later starts without it. */
    internal fun retain(members: Set<DeviceId>) {
        confirmed.keys.retainAll(members)
        changed.keys.retainAll(members)
    }

    internal fun reset() {
        confirmed.clear()
        changed.clear()
    }
}
