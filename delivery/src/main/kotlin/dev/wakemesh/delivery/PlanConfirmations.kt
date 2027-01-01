package dev.wakemesh.delivery

import dev.wakemesh.domain.model.DeviceId
import dev.wakemesh.domain.model.MessageId

/**
 * Which peers are known to have the plans of this node. A plan message that was given up or refused leaves the peer
 * with its old plan, and only a whole snapshot made after that repairs it. A peer that still has a ring of an old plan
 * ahead refuses the snapshot. Volatile: after a restart nothing is known.
 */
class PlanConfirmations {
    private val confirmed = HashSet<DeviceId>()
    private val lost = HashSet<DeviceId>()

    /** Pages of the last snapshot that the peer has not confirmed. */
    private val pages = HashMap<DeviceId, Set<MessageId>>()

    fun isConfirmed(peer: DeviceId) = peer in confirmed

    /** A change did not reach [peer], and nothing has repaired it since. */
    fun isLost(peer: DeviceId) = peer in lost

    internal fun onLost(peer: DeviceId) {
        confirmed -= peer
        lost += peer
        // That snapshot may be older than the change.
        pages -= peer
    }

    internal fun onSnapshot(peer: DeviceId, sent: Set<MessageId>) {
        pages[peer] = sent
    }

    internal fun onPageConfirmed(peer: DeviceId, page: MessageId) {
        val left = pages[peer]?.minus(page) ?: return
        if (left.isNotEmpty()) {
            pages[peer] = left
            return
        }
        pages -= peer
        lost -= peer
        confirmed += peer
    }

    /** A device that comes back later starts without plans. */
    internal fun retain(members: Set<DeviceId>) {
        confirmed.retainAll(members)
        lost.retainAll(members)
        pages.keys.retainAll(members)
    }

    internal fun reset() {
        confirmed.clear()
        lost.clear()
        pages.clear()
    }
}
