package dev.wakemesh.runtime.core

import dev.wakemesh.domain.model.DeviceId
import dev.wakemesh.protocol.Readiness
import dev.wakemesh.protocol.v1.DeviceStatus

/**
 * What the peers have last told about their ability to ring. A receipt of a timer stays true when the timer is lost
 * later or when "Do not disturb" mutes it, so the peer tells that itself. Volatile: every connection brings it again.
 */
internal class PeerReadiness {
    private class Known(val seq: Long, val isReady: Boolean?, val isOfThisLink: Boolean)

    private val known = HashMap<DeviceId, Known>()

    /** The peer may have started again with a smaller number. What it has told stays true until it tells something else. */
    fun onLinkUp(peer: DeviceId) {
        known[peer]?.let { known[peer] = Known(it.seq, it.isReady, isOfThisLink = false) }
    }

    fun onStatus(peer: DeviceId, status: DeviceStatus) {
        val last = known[peer]
        if (last != null && last.isOfThisLink && status.seq < last.seq) return
        val isReady = when (status.readiness) {
            Readiness.READY.name -> true
            Readiness.NOT_READY.name -> false
            else -> null
        }
        known[peer] = Known(status.seq, isReady, isOfThisLink = true)
    }

    fun notReady(members: Set<DeviceId>): Set<String> =
        known.filter { (peer, last) -> peer in members && last.isReady == false }.map { it.key.value }.toSet()
}
