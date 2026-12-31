package dev.wakemesh.domain.engine

import dev.wakemesh.domain.model.ArmState
import dev.wakemesh.domain.model.Dismissal
import dev.wakemesh.domain.model.Effect
import dev.wakemesh.domain.model.EffectId
import dev.wakemesh.domain.model.LocalPlan
import dev.wakemesh.domain.model.Notice
import dev.wakemesh.domain.model.Occurrence
import dev.wakemesh.domain.model.Phase
import dev.wakemesh.domain.model.Ringing
import dev.wakemesh.domain.model.SnoozeVector
import dev.wakemesh.domain.model.TargetPlan
import dev.wakemesh.domain.model.TimeSample
import dev.wakemesh.domain.model.TriggerKey

/** Local plan of this node; null when it is not a target. */
internal fun Reduction.localPlan(occurrence: Occurrence): TargetPlan? = occurrence.targets[self]

internal fun Reduction.currentKey(occurrence: Occurrence) =
    TriggerKey(self, occurrence.id, occurrence.planRevision, occurrence.round)

/**
 * True once the occurrence belongs to the past or the present: a schedule edit no longer touches it.
 * The phase check keeps this true after the clock is moved back.
 */
internal fun Occurrence.isStarted(nowUtcMs: Long): Boolean = nowUtcMs >= baseUtcMs || round > 0 || when (phase) {
    Phase.RINGING, Phase.SNOOZED, Phase.SUPPRESSED, Phase.DISMISSED, Phase.TIMED_OUT, Phase.MISSED -> true
    Phase.PENDING_ARM, Phase.ARMED, Phase.DEGRADED, Phase.SKIPPED, Phase.OBSERVED -> false
}

internal fun Reduction.withArmState(occurrence: Occurrence, armState: ArmState): Occurrence {
    val plan = localPlan(occurrence) ?: return occurrence
    return occurrence.copy(targets = occurrence.targets + (self to plan.copy(armState = armState)))
}

/** Requests the timer of the current round. ARMED comes only with a successful result. */
internal fun Reduction.arm(occurrence: Occurrence) {
    val plan = localPlan(occurrence) ?: return
    val key = currentKey(occurrence)
    val next = withArmState(occurrence, ArmState.PENDING).copy(
        phase = if (occurrence.round > 0) Phase.SNOOZED else Phase.PENDING_ARM,
        generation = occurrence.generation + 1,
        armFailure = null,
    )
    drop { it is Effect.ArmTimer && it.plan.key.occurrenceId == occurrence.id || it is Effect.CancelTimer && it.key == key }
    put(next)
    emit(
        Effect.ArmTimer(
            EffectId("arm/${key.toUri()}#${next.generation}"),
            next.version,
            LocalPlan(key, plan.triggerUtcMs, plan.soundProfile),
        ),
    )
}

/** Cancels the timer if one may exist and returns the occurrence without it. */
internal fun Reduction.release(occurrence: Occurrence): Occurrence {
    val plan = localPlan(occurrence) ?: return occurrence
    if (plan.armState == ArmState.IDLE) return occurrence
    val key = currentKey(occurrence)
    drop { it is Effect.ArmTimer && it.plan.key.occurrenceId == occurrence.id }
    emit(Effect.CancelTimer(EffectId("cancel/${key.toUri()}#${occurrence.generation}"), occurrence.version, key))
    return withArmState(occurrence, ArmState.IDLE)
}

/** Decides by the clock what a waiting occurrence without a timer must do now. */
internal fun Reduction.settle(occurrence: Occurrence) {
    val trigger = localPlan(occurrence)?.triggerUtcMs ?: return
    when {
        trigger > now.utcMs -> arm(occurrence)
        now.utcMs - trigger <= Limits.LATE_MS || isSnoozeCutShort(occurrence, trigger) -> due(occurrence)
        else -> close(occurrence, Phase.MISSED, Notice.MISSED)
    }
}

/** The trigger time has come: rings, or is suppressed by presence for good. */
internal fun Reduction.due(occurrence: Occurrence) {
    val plan = localPlan(occurrence) ?: return
    val status = PresenceEvaluator.evaluate(state.presence, now.utcMs)
    if (PresenceEvaluator.shouldRing(plan.presenceRule, plan.unknownPolicy, status)) {
        startSound(occurrence, now)
    } else {
        close(occurrence, Phase.SUPPRESSED, notice = null)
    }
}

/** Also used after a process loss, then [started] keeps the original start of the ring limit. */
internal fun Reduction.startSound(occurrence: Occurrence, started: TimeSample) {
    val plan = localPlan(occurrence) ?: return
    val next = withArmState(occurrence, ArmState.IDLE).copy(
        phase = Phase.RINGING,
        ringing = Ringing(started),
        generation = occurrence.generation + 1,
        armFailure = null,
        closedUtcMs = null,
    )
    // Silence requested in this very step comes first: the player must forget the limit of the previous ring.
    drop { it.isSoundOf(occurrence) && !(it is Effect.StopAudio && isEmitted(it)) }
    put(next)
    emit(
        Effect.StartAudio(
            EffectId("play/${occurrence.id}#${next.generation}"),
            next.version,
            occurrence.id,
            plan.soundProfile,
            Limits.RING_MS - ringElapsedMs(started),
        ),
    )
}

internal fun Reduction.stopSound(occurrence: Occurrence): Occurrence {
    if (occurrence.phase != Phase.RINGING) return occurrence
    drop { it.isSoundOf(occurrence) }
    emit(Effect.StopAudio(EffectId("stop/${occurrence.id}#${occurrence.generation}"), occurrence.version, occurrence.id))
    return occurrence.copy(phase = Phase.PENDING_ARM, ringing = null)
}

/** Ends the local part of the occurrence. A later valid snooze may still re-open it. */
internal fun Reduction.close(occurrence: Occurrence, phase: Phase, notice: Notice?) {
    val silent = release(stopSound(occurrence))
    val closed = silent.copy(phase = phase, generation = silent.generation + 1, closedUtcMs = now.utcMs)
    put(closed)
    if (notice != null) notify(notice, closed)
}

/** Terminal Stop of this ring. The same one of several Stops is kept, so the delivery order does not matter. */
internal fun Reduction.dismiss(occurrence: Occurrence, by: Dismissal) {
    val known = occurrence.dismissal
    if (known != null) {
        if (by < known) put(occurrence.copy(dismissal = by))
        return
    }
    val silent = release(stopSound(occurrence))
    put(
        silent.copy(
            phase = Phase.DISMISSED,
            dismissal = by,
            generation = silent.generation + 1,
            armFailure = null,
            closedUtcMs = now.utcMs,
        ),
    )
}

/** Merges a validated snooze. Returns false when the current vector is greater or equal. */
internal fun Reduction.mergeSnooze(occurrence: Occurrence, vector: SnoozeVector): Boolean {
    val current = occurrence.snooze
    if (current != null && vector <= current) return false
    if (current != null && vector.round == current.round && vector.resumeUtcMs == current.resumeUtcMs) {
        // The same snooze under another author, for example after a snapshot: its round must not ring again.
        put(occurrence.copy(snooze = vector))
        return true
    }
    val trigger = localPlan(occurrence)?.let { vector.resumeUtcMs + it.offsetSec * 1000L }
    val live = trigger != null && now.utcMs - trigger <= Limits.LATE_MS
    when {
        occurrence.isWaiting -> settle(release(occurrence).postponed(vector, now))
        occurrence.phase == Phase.RINGING ->
            // The new time has already passed: the sound that is on now is that ring.
            if (trigger != null && trigger <= now.utcMs) {
                put(occurrence.postponed(vector, now))
            } else {
                settle(stopSound(occurrence).postponed(vector, now))
            }
        occurrence.phase in REOPENABLE && live ->
            settle(occurrence.postponed(vector, now).copy(phase = Phase.SNOOZED, closedUtcMs = null))
        else -> put(occurrence.postponed(vector, now))
    }
    return true
}

/** The wall clock jumped over the end of a snooze that has not really ended: ring now, do not miss it. */
private fun Reduction.isSnoozeCutShort(occurrence: Occurrence, triggerUtcMs: Long): Boolean {
    val accepted = occurrence.snoozedAt ?: return false
    if (accepted.bootId != now.bootId || now.utcMs > occurrence.baseUtcMs + Limits.WINDOW_MS) return false
    return now.monotonicMs - accepted.monotonicMs <= triggerUtcMs - accepted.utcMs + Limits.LATE_MS
}

internal fun Reduction.ringElapsedMs(started: TimeSample): Long {
    val sameBoot = started.bootId == now.bootId
    val elapsed = if (sameBoot) now.monotonicMs - started.monotonicMs else now.utcMs - started.utcMs
    return elapsed.coerceIn(0, Limits.RING_MS)
}

private fun Occurrence.postponed(vector: SnoozeVector, now: TimeSample): Occurrence = copy(
    snooze = vector,
    snoozedAt = now,
    targets = targets.mapValues { (_, plan) ->
        plan.copy(triggerUtcMs = vector.resumeUtcMs + plan.offsetSec * 1000L, armState = ArmState.IDLE)
    },
)

private fun Effect.isSoundOf(occurrence: Occurrence): Boolean =
    this is Effect.StartAudio && occurrenceId == occurrence.id ||
        this is Effect.StopAudio && occurrenceId == occurrence.id

private val REOPENABLE = setOf(Phase.TIMED_OUT, Phase.MISSED)
