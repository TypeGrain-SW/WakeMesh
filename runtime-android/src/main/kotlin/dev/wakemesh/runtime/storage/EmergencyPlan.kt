package dev.wakemesh.runtime.storage

import dev.wakemesh.domain.model.AlarmTarget
import dev.wakemesh.domain.model.Household
import dev.wakemesh.domain.model.MessageId
import dev.wakemesh.domain.model.Occurrence
import dev.wakemesh.domain.model.Phase
import dev.wakemesh.domain.model.PresenceRule
import dev.wakemesh.domain.model.SnoozeVector
import dev.wakemesh.domain.model.State
import dev.wakemesh.domain.model.TargetPlan
import dev.wakemesh.domain.model.TriggerKey
import dev.wakemesh.domain.model.UnknownPolicy

/**
 * Last resort for a timer that fires when no plan can be read ([LoadResult.Unreadable]). The timer
 * itself proves that this node armed the occurrence, so it rings with the default sound instead of
 * staying silent (R4). Never use it while a plan is readable: then an unknown key is an outdated one.
 */
object EmergencyPlan {
    private const val SNOOZE_SEC = 600

    /**
     * The real delay is unknown. With the largest one a Snooze counts nobody's delay, so this device rings
     * exactly after the chosen time also when the journal meets the readable plan.
     */
    const val OFFSET_SEC = AlarmTarget.MAX_OFFSET_SEC

    fun stateFor(key: TriggerKey, nowUtcMs: Long): State {
        val self = key.deviceId
        val target = TargetPlan(
            deviceId = self,
            offsetSec = OFFSET_SEC,
            presenceRule = PresenceRule.ALWAYS,
            unknownPolicy = UnknownPolicy.RING,
            soundProfile = AlarmTarget.DEFAULT_SOUND,
            triggerUtcMs = nowUtcMs,
        )
        val occurrence = Occurrence(
            id = key.occurrenceId,
            planRevision = key.planRevision,
            baseUtcMs = nowUtcMs,
            firstBaseUtcMs = nowUtcMs,
            snoozeSec = SNOOZE_SEC,
            targets = mapOf(self to target),
            phase = if (key.round > 0) Phase.SNOOZED else Phase.PENDING_ARM,
            snooze = if (key.round > 0) SnoozeVector(key.round, nowUtcMs, self, MessageId("emergency")) else null,
        )
        return State(self, Household(self, 0, setOf(self)), occurrences = mapOf(occurrence.id to occurrence))
    }
}
