package dev.wakemesh.domain.engine

import dev.wakemesh.domain.model.PresenceReport
import dev.wakemesh.domain.model.PresenceRule
import dev.wakemesh.domain.model.PresenceState
import dev.wakemesh.domain.model.PresenceStatus
import dev.wakemesh.domain.model.UnknownPolicy

/** Presence rules of RFC section 11. Silence is chosen only on confirmed data. */
object PresenceEvaluator {
    fun evaluate(presence: PresenceState, nowUtcMs: Long): PresenceStatus {
        presence.manual?.takeIf { it.isValid(nowUtcMs) }?.let { return it.status }
        val contact = presence.localContact?.takeIf { it.isFresh(nowUtcMs) }
        val last = presence.automatic
        return when {
            last == null -> if (contact != null) PresenceStatus.HOME_CONFIRMED else PresenceStatus.UNKNOWN
            last.isFresh(nowUtcMs) -> resolveFresh(last, contact)
            contact != null -> PresenceStatus.HOME_CONFIRMED
            last.status in HOME -> PresenceStatus.HOME_PROBABLE
            else -> PresenceStatus.UNKNOWN
        }
    }

    fun shouldRing(rule: PresenceRule, unknownPolicy: UnknownPolicy, status: PresenceStatus): Boolean {
        val whenUnknown = unknownPolicy == UnknownPolicy.RING
        return when (rule) {
            PresenceRule.ALWAYS -> true
            PresenceRule.HOME_ONLY -> when (status) {
                PresenceStatus.HOME_CONFIRMED, PresenceStatus.HOME_PROBABLE -> true
                PresenceStatus.AWAY_CONFIRMED -> false
                else -> whenUnknown
            }
            PresenceRule.AWAY_ONLY -> when (status) {
                PresenceStatus.AWAY_CONFIRMED -> true
                PresenceStatus.HOME_CONFIRMED -> false
                else -> whenUnknown
            }
        }
    }

    /** A home contact seen after the reported exit contradicts it. */
    private fun resolveFresh(last: PresenceReport, contact: PresenceReport?): PresenceStatus {
        val conflict = last.status == PresenceStatus.AWAY_CONFIRMED &&
            contact != null && contact.observedUtcMs > last.observedUtcMs
        return if (conflict) PresenceStatus.UNKNOWN else last.status
    }

    private fun PresenceReport.isValid(nowUtcMs: Long) = nowUtcMs < validUntilUtcMs

    /** An automatic report from the future was made under a wrong clock and would live too long. */
    private fun PresenceReport.isFresh(nowUtcMs: Long) =
        isValid(nowUtcMs) && observedUtcMs <= nowUtcMs + Limits.SKEW_MS

    private val HOME = setOf(PresenceStatus.HOME_CONFIRMED, PresenceStatus.HOME_PROBABLE)
}
