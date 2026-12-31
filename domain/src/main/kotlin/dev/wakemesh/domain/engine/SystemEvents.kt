package dev.wakemesh.domain.engine

import dev.wakemesh.domain.model.ArmFailure
import dev.wakemesh.domain.model.ArmResult
import dev.wakemesh.domain.model.ArmState
import dev.wakemesh.domain.model.Effect
import dev.wakemesh.domain.model.EffectResult
import dev.wakemesh.domain.model.EffectVersion
import dev.wakemesh.domain.model.Input
import dev.wakemesh.domain.model.MessageId
import dev.wakemesh.domain.model.Notice
import dev.wakemesh.domain.model.Occurrence
import dev.wakemesh.domain.model.Origin
import dev.wakemesh.domain.model.Outbound
import dev.wakemesh.domain.model.Phase
import dev.wakemesh.domain.model.PresenceSource
import dev.wakemesh.domain.model.PresenceReport
import dev.wakemesh.domain.model.PresenceState
import dev.wakemesh.domain.model.PresenceStatus
import dev.wakemesh.domain.model.Reason
import dev.wakemesh.domain.model.Reply
import dev.wakemesh.domain.model.TriggerPurpose
import java.util.UUID

/** Checks the callback against the current plan; an outdated one makes no sound and re-arms the plan. */
internal fun Reduction.timerFired(input: Input.TimerFired): Reply {
    val key = input.key
    val occurrence = state.occurrences[key.occurrenceId] ?: return stale(Reason.OUTDATED)
    val plan = localPlan(occurrence) ?: return stale(Reason.OUTDATED)
    if (key.deviceId != self || key.purpose != TriggerPurpose.RING || !occurrence.isWaiting) return stale(Reason.OUTDATED)
    val outdated = key != currentKey(occurrence)
    if (outdated || plan.triggerUtcMs - now.utcMs > Limits.SKEW_MS) {
        settle(release(occurrence))
        return stale(if (outdated) Reason.OUTDATED else Reason.NOT_DUE)
    }
    drop { it is Effect.ArmTimer && it.plan.key == key }
    val fired = withArmState(occurrence, ArmState.IDLE)
    if (plan.triggerUtcMs > now.utcMs) due(fired) else settle(fired)
    return APPLIED
}

internal fun Reduction.ringTimeout(input: Input.RingTimeout): Reply {
    val occurrence = state.occurrences[input.occurrenceId] ?: return stale(Reason.OUTDATED)
    val ringing = occurrence.ringing ?: return stale(Reason.OUTDATED)
    if (ringElapsedMs(ringing.started) < Limits.RING_MS) return stale(Reason.NOT_DUE)
    close(occurrence, Phase.TIMED_OUT, Notice.TIMED_OUT)
    return APPLIED
}

internal fun Reduction.effectCompleted(input: Input.EffectCompleted): Reply {
    val effect = state.pendingEffects[input.effectId] ?: return stale(Reason.OUTDATED)
    if (effect.version != input.version) return stale(Reason.OUTDATED)
    val result = input.result
    if (effect is Effect.ArmTimer) {
        return when (result) {
            is EffectResult.Arm -> armCompleted(effect, result.result)
            EffectResult.Failed -> armCompleted(effect, ArmResult.Failed(ArmFailure.SCHEDULER_ERROR))
            // "Done" without a time is not a confirmation.
            EffectResult.Done -> rejected(Reason.INVALID_STATE)
        }
    }
    when (result) {
        is EffectResult.Arm -> return rejected(Reason.INVALID_STATE)
        EffectResult.Failed ->
            if (effect is Effect.StartAudio) state.occurrences[effect.occurrenceId]?.let { notify(Notice.AUDIO_FAILED, it) }
        EffectResult.Done -> {
            drop { it.id == effect.id }
            if (effect is Effect.StartAudio) state.occurrences[effect.occurrenceId]?.let(::announceTriggered)
        }
    }
    return APPLIED
}

/** Rebuilds everything that a reboot, a process loss or a clock change may have broken. */
internal fun Reduction.reconcile(processLost: Boolean, prunes: Boolean) {
    replayPending()
    orderedAlarms().forEach(::materialize)
    for (occurrence in orderedOccurrences()) {
        val ringing = occurrence.ringing
        when {
            ringing != null && ringElapsedMs(ringing.started) >= Limits.RING_MS ->
                close(occurrence, Phase.TIMED_OUT, Notice.TIMED_OUT)
            ringing != null && processLost -> startSound(occurrence, ringing.started)
            occurrence.isWaiting && localPlan(occurrence)?.armState != ArmState.IDLE -> settle(release(occurrence))
        }
    }
    // After a clock change the time may be wrong, and forgotten outcomes would ring again.
    if (prunes) prune()
}

internal fun Reduction.updateHousehold(input: Input.UpdateHousehold): Reply {
    val current = state.household
    val sameOwner = input.household.ownerId == current.ownerId
    // Every owner counts its own epochs. The first group of a new phone may be smaller than the last one here.
    if (sameOwner && input.household.membershipEpoch <= current.membershipEpoch) return stale(Reason.OUTDATED)
    state = state.copy(
        household = input.household,
        presence = if (sameOwner) state.presence else PresenceState(),
    )
    return APPLIED
}

internal fun Reduction.presenceUpdate(input: Input.PresenceUpdate): Reply {
    refuseSender(input.origin)?.let { return it }
    val sender = senderOf(input.origin)
    if (sender != state.household.ownerId || !isAuthorized(input.origin)) return rejected(Reason.FORBIDDEN)
    val presence = state.presence
    val manual = input.source == PresenceSource.MANUAL
    if (input.seq <= (if (manual) presence.manualSeq else presence.automaticSeq)) return stale(Reason.OUTDATED)
    val observed = minOf(input.report.observedUtcMs, now.utcMs)
    val report = if (manual) {
        input.report.copy(observedUtcMs = observed)
    } else {
        val until = minOf(input.report.validUntilUtcMs, observed + Limits.AUTO_PRESENCE_MS)
        input.report.copy(observedUtcMs = observed, validUntilUtcMs = until)
    }
    state = state.copy(
        presence = if (manual) {
            presence.copy(manual = report, manualSeq = input.seq)
        } else {
            presence.copy(automatic = report, automaticSeq = input.seq)
        },
    )
    if (sender == self) {
        val message = Outbound.Presence(input.seq, input.source, input.report)
        broadcast(input.origin.messageId, EffectVersion(0, 0, input.seq), state.household.members, message)
    }
    return APPLIED
}

internal fun Reduction.homeContact(input: Input.LocalHomeContact): Reply {
    val observed = minOf(input.observedUtcMs, now.utcMs)
    val until = minOf(input.validUntilUtcMs, observed + Limits.AUTO_PRESENCE_MS)
    val known = state.presence.localContact
    if (known != null && known.observedUtcMs in observed..now.utcMs) return stale(Reason.OUTDATED)
    val report = PresenceReport(PresenceStatus.HOME_CONFIRMED, observed, until)
    state = state.copy(presence = state.presence.copy(localContact = report))
    return APPLIED
}

private fun Reduction.armCompleted(effect: Effect.ArmTimer, result: ArmResult): Reply {
    val occurrence = state.occurrences[effect.plan.key.occurrenceId]
    drop { it.id == effect.id }
    if (occurrence == null || occurrence.version != effect.version || !occurrence.isWaiting) return stale(Reason.OUTDATED)
    if (result is ArmResult.Armed && result.triggerUtcMs == effect.plan.triggerUtcMs) {
        val phase = if (occurrence.round > 0) Phase.SNOOZED else Phase.ARMED
        put(withArmState(occurrence, ArmState.ARMED).copy(phase = phase, armFailure = null))
        val message = Outbound.Armed(occurrence.id, occurrence.planRevision, occurrence.round, effect.plan.triggerUtcMs)
        broadcast(receiptId("armed", effect), effect.version, receiversOf(occurrence), message)
        return APPLIED
    }
    val failure = (result as? ArmResult.Failed)?.failure ?: ArmFailure.SCHEDULER_ERROR
    val degraded = withArmState(occurrence, ArmState.FAILED).copy(phase = Phase.DEGRADED, armFailure = failure)
    put(degraded)
    notify(Notice.ARM_FAILED, degraded)
    return APPLIED
}

private fun Reduction.announceTriggered(occurrence: Occurrence) {
    if (occurrence.phase != Phase.RINGING) return
    val message = Outbound.Triggered(occurrence.id, occurrence.planRevision, occurrence.round)
    val id = MessageId(UUID.nameUUIDFromBytes("triggered|$self|${occurrence.id}|${occurrence.version}".toByteArray()).toString())
    broadcast(id, occurrence.version, receiversOf(occurrence), message)
}

private fun Reduction.receiversOf(occurrence: Occurrence) = occurrence.targets.keys + state.household.ownerId

/** Derived from the content, so a replay after a crash sends the same message ID. */
private fun Reduction.receiptId(kind: String, effect: Effect.ArmTimer) =
    MessageId(UUID.nameUUIDFromBytes("$kind|$self|${effect.id}|${effect.plan.triggerUtcMs}".toByteArray()).toString())
