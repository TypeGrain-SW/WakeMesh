package dev.wakemesh.runtime.diary

import dev.wakemesh.domain.model.ArmState
import dev.wakemesh.domain.model.Dismissal
import dev.wakemesh.domain.model.Effect
import dev.wakemesh.domain.model.EffectResult
import dev.wakemesh.domain.model.Input
import dev.wakemesh.domain.model.Occurrence
import dev.wakemesh.domain.model.OccurrenceId
import dev.wakemesh.domain.model.Phase
import dev.wakemesh.domain.model.State
import dev.wakemesh.runtime.storage.LockedEvent
import dev.wakemesh.runtime.storage.LockedJournal
import java.security.MessageDigest

/**
 * What one step of the engine means for the diary, as `event key=value ...`. Only names of events, numbers and
 * pseudonyms get here: a label, a name or an address has no way into the text.
 */
internal object DiaryEvents {
    fun between(before: State, after: State, input: Input? = null): List<String> =
        armed(before, after) + off(before, after) +
            LockedJournal.between(before, after).map { line(it, after.occurrences.getValue(it.occurrenceId), after) } +
            listOfNotNull((input as? Input.EffectCompleted)?.let { sound(before, it) })

    private fun armed(before: State, after: State): List<String> = after.occurrences.values.mapNotNull { new ->
        val plan = new.targets[after.self] ?: return@mapNotNull null
        val old = before.occurrences[new.id]
        val last = old?.targets?.get(after.self)
        val isSame = last?.armState == plan.armState && last.triggerUtcMs == plan.triggerUtcMs && old.round == new.round
        if (isSame) return@mapNotNull null
        when (plan.armState) {
            ArmState.ARMED -> "armed ${new.place()} due=${plan.triggerUtcMs}"
            ArmState.FAILED -> "arm-failed ${new.place()} due=${plan.triggerUtcMs}"
            ArmState.IDLE, ArmState.PENDING -> null
        }
    }

    /** A timer, also a refused one, that is no longer needed: the date was skipped, or the alarm was deleted or moved to other devices. */
    private fun off(before: State, after: State): List<String> = before.occurrences.values.mapNotNull { old ->
        val wasWanted = old.isWaiting && (old.targets[before.self]?.armState ?: ArmState.IDLE) != ArmState.IDLE
        val new = after.occurrences[old.id]?.takeIf { after.self in it.targets && it.phase != Phase.SKIPPED }
        if (wasWanted && new == null) "off ${old.place()}" else null
    }

    private fun line(event: LockedEvent, occurrence: Occurrence, after: State): String {
        val place = occurrence.place()
        return when (event) {
            is LockedEvent.RingStarted -> "ring $place due=${occurrence.targets[after.self]?.triggerUtcMs}"
            is LockedEvent.Snoozed ->
                "snooze $place resume=${event.vector.resumeUtcMs} by=${alias(event.vector.senderId.value)} msg=${alias(event.vector.messageId.value)}"
            is LockedEvent.Stopped -> "stop $place ${occurrence.dismissal?.author().orEmpty()}"
            is LockedEvent.Closed -> "closed $place phase=${event.phase}"
            is LockedEvent.Reopened -> "reopened $place"
        }
    }

    private fun Dismissal.author() = "by=${alias(senderId.value)} msg=${alias(messageId.value)}"

    /** The player has moved or stopped. This does not prove that anybody could hear it (R5). */
    private fun sound(before: State, input: Input.EffectCompleted): String? {
        val effect = before.pendingEffects[input.effectId]?.takeIf { it.version == input.version }
        val isDone = input.result == EffectResult.Done
        return when (effect) {
            is Effect.StartAudio -> "${if (isDone) "sound" else "sound-failed"} ${before.place(effect.occurrenceId)}"
            is Effect.StopAudio -> if (isDone) silent(before, effect.occurrenceId) else "silence-failed ${before.place(effect.occurrenceId)}"
            else -> null
        }
    }

    /** The core has ended a sound that the engine no longer knows. */
    fun silent(state: State, id: OccurrenceId): String = "silent ${state.place(id)}"

    private fun State.place(id: OccurrenceId) = occurrences[id]?.place() ?: "occ=${alias(id.toString())}"

    private fun Occurrence.place() = "occ=${alias(id.toString())} round=$round rev=$planRevision"

    /**
     * A short digest of a random UUID. It is the same on every device, so that their diaries can be compared, and
     * nobody can get the UUID back from it.
     */
    fun alias(id: String): String =
        MessageDigest.getInstance("SHA-256").digest(id.toByteArray()).take(ALIAS_BYTES).joinToString("") { "%02x".format(it) }

    private const val ALIAS_BYTES = 5
}
