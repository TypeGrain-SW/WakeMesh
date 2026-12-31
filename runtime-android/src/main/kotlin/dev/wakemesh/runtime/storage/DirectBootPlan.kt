package dev.wakemesh.runtime.storage

import dev.wakemesh.domain.engine.Limits
import dev.wakemesh.domain.engine.PresenceEvaluator
import dev.wakemesh.domain.model.AlarmTarget
import dev.wakemesh.domain.model.ArmState
import dev.wakemesh.domain.model.DeviceId
import dev.wakemesh.domain.model.Household
import dev.wakemesh.domain.model.Occurrence
import dev.wakemesh.domain.model.Phase
import dev.wakemesh.domain.model.PresenceRule
import dev.wakemesh.domain.model.PresenceState
import dev.wakemesh.domain.model.State
import dev.wakemesh.domain.model.TargetPlan
import dev.wakemesh.domain.model.UnknownPolicy

/**
 * Minimal plan readable before the first unlock (RFC section 12). Every occurrence is reduced to
 * opaque IDs, times, round, sound profile, admissibility and outcome of this node. The schedule,
 * labels, other targets and presence observations are left out.
 *
 * @property sequence commit of the main store that this projection was made from.
 */
data class DirectBootPlan(val self: DeviceId, val sequence: Long, val occurrences: List<Occurrence>) {

    /** State for the ordinary engine while the main store is locked. */
    fun toState(): State = State(
        self = self,
        household = Household(ownerId = self, membershipEpoch = 0, members = setOf(self)),
        occurrences = occurrences.associateBy { it.id },
    )

    companion object {
        fun of(stored: StoredState, nowUtcMs: Long): DirectBootPlan {
            val state = stored.state
            val occurrences = state.occurrences.values.filter { it.isNeeded(nowUtcMs) }.mapNotNull { occurrence ->
                occurrence.targets[state.self]?.let { occurrence.reduced(it, state.presence) }
            }
            return DirectBootPlan(state.self, stored.sequence, occurrences.sortedBy { it.id.toString() })
        }

        fun encode(plan: DirectBootPlan): ByteArray = encodePayload(VERSION) {
            text(plan.self.value)
            long(plan.sequence)
            list(plan.occurrences) { bytes(StateCodec.encode(it)) }
        }

        fun decode(bytes: ByteArray): DirectBootPlan = decodePayload(bytes) { version ->
            if (version != VERSION) unsupportedVersion(version)
            DirectBootPlan(deviceId(), long(), list { StateCodec.decodeOccurrence(bytes()) })
        }

        private const val VERSION = 1
    }
}

private fun Occurrence.isNeeded(nowUtcMs: Long): Boolean = when (phase) {
    Phase.OBSERVED, Phase.SKIPPED -> false
    Phase.PENDING_ARM, Phase.ARMED, Phase.DEGRADED, Phase.SNOOZED, Phase.RINGING -> true
    Phase.SUPPRESSED, Phase.DISMISSED, Phase.TIMED_OUT, Phase.MISSED -> nowUtcMs - baseUtcMs <= Limits.WINDOW_MS
}

/** Values that change without a change of the plan are cleared, so that they do not cause writes. */
private fun Occurrence.reduced(plan: TargetPlan, presence: PresenceState): Occurrence {
    val status = PresenceEvaluator.evaluate(presence, plan.triggerUtcMs)
    val admitted = PresenceEvaluator.shouldRing(plan.presenceRule, plan.unknownPolicy, status)
    val waiting = if (round > 0) Phase.SNOOZED else Phase.PENDING_ARM
    return copy(
        targets = mapOf(
            plan.deviceId to plan.copy(
                // Presence is unknown before unlock, so the second pair always means silence.
                presenceRule = if (admitted) PresenceRule.ALWAYS else PresenceRule.HOME_ONLY,
                unknownPolicy = if (admitted) UnknownPolicy.RING else UnknownPolicy.SILENT,
                soundProfile = plan.soundProfile.takeIf(TECHNICAL_NAME::matches) ?: AlarmTarget.DEFAULT_SOUND,
                armState = ArmState.IDLE,
            ),
        ),
        phase = if (isWaiting) waiting else phase,
        tzMismatch = false,
        generation = 0,
        armFailure = null,
        delivery = null,
    )
}

private val TECHNICAL_NAME = Regex("[a-z0-9_-]{1,32}")
