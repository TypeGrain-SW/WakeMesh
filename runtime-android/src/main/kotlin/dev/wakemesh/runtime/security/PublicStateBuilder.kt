package dev.wakemesh.runtime.security

import dev.wakemesh.domain.engine.Limits
import dev.wakemesh.domain.model.ArmState
import dev.wakemesh.domain.model.Occurrence
import dev.wakemesh.domain.model.Phase
import dev.wakemesh.domain.model.State
import dev.wakemesh.domain.publicapi.PublicAction
import dev.wakemesh.domain.publicapi.PublicMode
import dev.wakemesh.domain.publicapi.PublicReadiness
import dev.wakemesh.domain.publicapi.PublicRinging
import dev.wakemesh.domain.publicapi.PublicStationState

/** Owner's choice for the locked screen. The defaults are the private ones (RFC 13, 23). */
data class PublicSettings(
    val actionPolicy: AlarmActionPolicy = AlarmActionPolicy.NORMAL,
    val showNextAlarm: Boolean = false,
)

/** Platform facts. Null means that the value is not known. */
data class StationObservations(
    val batteryPercent: Int? = null,
    val externalPower: Boolean? = null,

    /** Whether the platform currently lets this station schedule and play an alarm. */
    val canRing: Boolean? = null,
)

/** The only producer of [PublicStationState]. It copies allowed values one by one and never passes a domain object. */
class PublicStateBuilder(private val ringTokens: RingTokens) {
    fun build(
        state: State,
        settings: PublicSettings,
        observations: StationObservations,
        nowUtcMs: Long,
    ): PublicStationState {
        val ringing = currentRinging(state)
        val snoozedUntil = if (ringing == null) snoozedUntil(state, settings) else null
        return PublicStationState(
            mode = when {
                ringing != null -> PublicMode.RINGING
                snoozedUntil != null -> PublicMode.SNOOZED
                else -> PublicMode.AMBIENT
            },
            readiness = readiness(state, observations),
            batteryPercent = observations.batteryPercent?.takeIf { it in 0..100 },
            externalPower = observations.externalPower,
            ringing = ringing?.let { publicRinging(it, settings.actionPolicy) },
            snoozedUntilUtcMs = snoozedUntil,
            nextAlarmUtcMs = if (settings.showNextAlarm) nextAlarm(state, nowUtcMs) else null,
        )
    }

    private fun publicRinging(occurrence: Occurrence, policy: AlarmActionPolicy): PublicRinging {
        val exhausted = occurrence.round >= Limits.MAX_SNOOZE_ROUND
        val actions = if (exhausted) policy.publicActions - PublicAction.SNOOZE else policy.publicActions
        return PublicRinging(ringTokens.tokenFor(occurrence), actions, occurrence.snoozeSec)
    }

    /**
     * A snooze pressed on another device moves even a backup that has not rung here. Showing it would reveal the
     * next alarm time, so without the owner's permission only a snooze made on this station is public.
     */
    private fun snoozedUntil(state: State, settings: PublicSettings): Long? = localWaiting(state)
        .filter { it.phase == Phase.SNOOZED }
        .filter { settings.showNextAlarm || it.snooze?.senderId == state.self }
        .mapNotNull { triggerOf(it, state) }
        .minOrNull()

    private fun nextAlarm(state: State, nowUtcMs: Long): Long? =
        localWaiting(state).mapNotNull { triggerOf(it, state) }.filter { it > nowUtcMs }.minOrNull()

    /** The Engine arms only the nearest date of each schedule; the later ones stay IDLE and say nothing. */
    private fun readiness(state: State, observations: StationObservations): PublicReadiness {
        val waiting = localWaiting(state)
        val armStates = waiting.mapNotNull { it.targets[state.self]?.armState }.filter { it != ArmState.IDLE }
        return when {
            observations.canRing == false -> PublicReadiness.NOT_READY
            waiting.any { it.phase == Phase.DEGRADED || it.armFailure != null } -> PublicReadiness.NOT_READY
            ArmState.FAILED in armStates -> PublicReadiness.NOT_READY
            observations.canRing == null -> PublicReadiness.UNKNOWN
            waiting.isEmpty() -> PublicReadiness.NOTHING_PLANNED
            armStates.isEmpty() -> PublicReadiness.UNKNOWN
            armStates.all { it == ArmState.ARMED } -> PublicReadiness.READY
            else -> PublicReadiness.UNKNOWN
        }
    }

    private fun localWaiting(state: State): List<Occurrence> =
        state.occurrences.values.filter { it.isWaiting && state.self in it.targets }

    private fun triggerOf(occurrence: Occurrence, state: State): Long? = occurrence.targets[state.self]?.triggerUtcMs
}
