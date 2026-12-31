package dev.wakemesh.runtime.scheduling

import dev.wakemesh.domain.engine.Scheduler
import dev.wakemesh.domain.model.AlarmTarget
import dev.wakemesh.domain.model.ArmResult
import dev.wakemesh.domain.model.DeviceId
import dev.wakemesh.domain.model.LocalPlan
import dev.wakemesh.domain.model.Occurrence
import dev.wakemesh.domain.model.OccurrenceId
import dev.wakemesh.domain.model.Phase
import dev.wakemesh.domain.model.State
import dev.wakemesh.domain.model.TriggerKey
import dev.wakemesh.domain.model.TriggerPurpose
import dev.wakemesh.runtime.audio.AlarmAudio

/**
 * Keeps an exact CHECK timer ahead of every ring. Android restarts a killed service later and later, so
 * without it a second or third death could silence the ring for minutes. The timer starts a dead process,
 * and in a living one it repeats a refused or lost sound.
 *
 * One instance for the process: it must know its timers in every storage mode.
 */
class RingWatchdog(
    private val scheduler: Scheduler,
    private val audio: AlarmAudio,
    private val utcNow: () -> Long,
) {
    private val checks = mutableMapOf<OccurrenceId, LocalPlan>()

    /**
     * Call it in every step of the core, before the sound starts: the process may die right there.
     *
     * @param renews set by a fired CHECK, which may come a little before its time.
     */
    suspend fun follow(state: State, renews: Boolean = false) {
        val ringing = state.ringing().associateBy { it.id }
        (checks.keys - ringing.keys).forEach { id -> checks.remove(id)?.let { scheduler.cancel(it.key) } }
        ringing.values.filter { renews || !isAhead(it) }.forEach { arm(state.self, it, PERIOD_MS) }
    }

    /** For a sound that may start only from an exact alarm. */
    suspend fun checkSoon(self: DeviceId, occurrence: Occurrence): Boolean = arm(self, occurrence, SOON_MS)

    /** False when some ring has no sound, or there is nothing to sound. */
    suspend fun allSound(state: State): Boolean {
        val ringing = state.ringing()
        return ringing.isNotEmpty() && ringing.all { audio.holds(it.id) }
    }

    /** A time beyond one period means that the clock was set back. */
    private fun isAhead(ring: Occurrence): Boolean {
        val left = (checks[ring.id]?.triggerUtcMs ?: return false) - utcNow()
        return left in 1..PERIOD_MS
    }

    private suspend fun arm(self: DeviceId, ring: Occurrence, delayMs: Long): Boolean {
        val key = TriggerKey(self, ring.id, ring.planRevision, ring.round, TriggerPurpose.CHECK)
        val plan = LocalPlan(key, utcNow() + delayMs, AlarmTarget.DEFAULT_SOUND)
        if (scheduler.arm(plan) !is ArmResult.Armed) return false
        val replaced = checks.put(ring.id, plan)
        if (replaced != null && replaced.key != key) scheduler.cancel(replaced.key)
        return true
    }

    private fun State.ringing() = occurrences.values.filter { it.phase == Phase.RINGING }

    companion object {
        /** The longest silence after a death of the process, without the time of its start. */
        const val PERIOD_MS = 15_000L
        const val SOON_MS = 1_000L
    }
}
