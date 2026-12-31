package dev.wakemesh.runtime.scheduling

import dev.wakemesh.domain.engine.Scheduler
import dev.wakemesh.domain.model.AlarmTarget
import dev.wakemesh.domain.model.ArmFailure
import dev.wakemesh.domain.model.ArmResult
import dev.wakemesh.domain.model.DeviceId
import dev.wakemesh.domain.model.Effect
import dev.wakemesh.domain.model.EffectId
import dev.wakemesh.domain.model.EffectResult
import dev.wakemesh.domain.model.EffectVersion
import dev.wakemesh.domain.model.Input
import dev.wakemesh.domain.model.LocalPlan
import dev.wakemesh.domain.model.OccurrenceId
import dev.wakemesh.domain.model.Phase
import dev.wakemesh.domain.model.State
import dev.wakemesh.domain.model.TriggerKey
import dev.wakemesh.domain.model.TriggerPurpose
import dev.wakemesh.runtime.audio.AlarmAudio
import dev.wakemesh.runtime.audio.AudioStart
import dev.wakemesh.runtime.audio.SoundRequest
import dev.wakemesh.runtime.receiver.WakeSource
import dev.wakemesh.runtime.storage.Outbox
import dev.wakemesh.runtime.storage.PlanProjection
import dev.wakemesh.runtime.storage.StateStore
import dev.wakemesh.runtime.storage.StorageException
import dev.wakemesh.runtime.storage.StoredState

/** Shows a problem to the user. A repeated call with the same effect ID must not add a second message. */
fun interface NoticeSink {
    suspend fun post(notice: Effect.Notify)
}

fun interface SnapshotRequester {
    suspend fun request(effect: Effect.RequestSnapshot)
}

/** The core handler as the executor sees it. */
interface EffectHost {
    /** Last committed state. */
    val current: StoredState

    /** Reduces and commits the result, then returns the new effects. */
    suspend fun complete(result: Input.EffectCompleted): List<Effect>
}

/**
 * Runs committed effects in the engine order. Every action is idempotent, and an effect leaves the
 * journal only through its result, so replaying [run] after a crash finishes the work without
 * repeating it. Use one instance for the locked and one for the unlocked mode.
 *
 * @param outbox null before the first unlock; messages then stay pending.
 */
class EffectExecutor(
    private val store: StateStore,
    private val projection: PlanProjection,
    private val scheduler: Scheduler,
    private val audio: AlarmAudio,
    private val notices: NoticeSink,
    private val outbox: Outbox? = null,
    private val snapshots: SnapshotRequester? = null,
    private val utcNow: () -> Long,
) {
    /**
     * Call it after every commit, even without effects: it also updates the Direct Boot plan.
     *
     * @return false when that plan could not be saved and is older than the committed state.
     * @throws StorageException when a result cannot be committed; the remaining effects stay pending.
     */
    suspend fun run(effects: List<Effect>, source: WakeSource, host: EffectHost): Boolean {
        var saved = updatePlan(host)
        val queue = ArrayDeque(effects)
        while (queue.isNotEmpty()) {
            val effect = queue.removeFirst()
            if (!host.current.state.isCurrent(effect)) continue
            countAttempt(effect.id)
            val result = execute(effect, source, host) ?: continue
            queue += host.complete(Input.EffectCompleted(effect.id, effect.version, result))
            saved = updatePlan(host)
        }
        return saved
    }

    /** Null means that the result comes later or the effect waits for another moment. */
    private suspend fun execute(effect: Effect, source: WakeSource, host: EffectHost): EffectResult? = when (effect) {
        is Effect.ArmTimer -> EffectResult.Arm(arm(effect.plan, host))
        is Effect.CancelTimer -> attempt { scheduler.cancel(effect.key) }
        is Effect.StartAudio -> startAudio(effect, source, host)
        is Effect.StopAudio -> attempt { audio.stop(effect.occurrenceId) }
        is Effect.Broadcast -> outbox?.let { attempt { it.enqueue(effect, utcNow()) } }
        is Effect.Notify -> attempt { notices.post(effect) }
        is Effect.RequestSnapshot -> snapshots?.let { attempt { it.request(effect) } }
    }

    /** The timer is set even when the plan copy failed, but such a node is not ready for a reboot. */
    private suspend fun arm(plan: LocalPlan, host: EffectHost): ArmResult {
        val saved = updatePlan(host)
        val result = scheduler.arm(plan)
        return if (result is ArmResult.Armed && !saved) ArmResult.Failed(ArmFailure.STORAGE_ERROR) else result
    }

    private suspend fun startAudio(effect: Effect.StartAudio, source: WakeSource, host: EffectHost): EffectResult? =
        when (audio.start(SoundRequest.of(effect), source)) {
            AudioStart.PLAYING -> EffectResult.Done
            AudioStart.ACCEPTED -> null
            AudioStart.FAILED -> {
                armCheck(host.current.state.self, effect.occurrenceId, effect.version, RETRY_DELAY_MS)
                EffectResult.Failed
            }
            // The effect stays pending; the CHECK timer replays it where the service may start.
            AudioStart.NEEDS_EXACT_ALARM -> {
                val result = armCheck(host.current.state.self, effect.occurrenceId, effect.version, RELAUNCH_DELAY_MS)
                if (result is ArmResult.Armed) null else EffectResult.Failed
            }
        }

    /**
     * Plans one more start for every ring that the player does not have, for example after the loss of its
     * service. The CHECK timer reconciles: it starts the sound again, or closes the ring at its limit. So
     * the repetition ends with the ring.
     */
    suspend fun retrySilentRings(state: State) = state.occurrences.values
        .filter { it.phase == Phase.RINGING && !audio.holds(it.id) }
        .forEach { armCheck(state.self, it.id, it.version, RETRY_DELAY_MS) }

    private suspend fun armCheck(self: DeviceId, id: OccurrenceId, version: EffectVersion, delayMs: Long): ArmResult {
        val key = TriggerKey(self, id, version.planRevision, version.round, TriggerPurpose.CHECK)
        return scheduler.arm(LocalPlan(key, utcNow() + delayMs, AlarmTarget.DEFAULT_SOUND))
    }

    private suspend fun updatePlan(host: EffectHost): Boolean = try {
        projection.update(host.current, utcNow())
        true
    } catch (_: StorageException) {
        false
    }

    private suspend fun attempt(action: suspend () -> Unit): EffectResult = try {
        action()
        EffectResult.Done
    } catch (_: StorageException) {
        EffectResult.Failed
    } catch (_: SecurityException) {
        EffectResult.Failed
    }

    private suspend fun countAttempt(id: EffectId) = try {
        store.countAttempt(id)
    } catch (_: StorageException) {
        // Only a diagnostic counter; it must not stop the effect itself.
    }

    companion object {
        const val RELAUNCH_DELAY_MS = 1_000L

        /** Pause between two attempts to start a refused or lost playback service. */
        const val RETRY_DELAY_MS = 15_000L
    }
}
