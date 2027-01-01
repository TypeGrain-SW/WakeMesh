package dev.wakemesh.domain.engine

import dev.wakemesh.domain.calendar.AlarmCalendar
import dev.wakemesh.domain.model.AlarmSpec
import dev.wakemesh.domain.model.ArmState
import dev.wakemesh.domain.model.Delivery
import dev.wakemesh.domain.model.Dismissal
import dev.wakemesh.domain.model.Input
import dev.wakemesh.domain.model.Occurrence
import dev.wakemesh.domain.model.OccurrenceId
import dev.wakemesh.domain.model.Origin
import dev.wakemesh.domain.model.Outbound
import dev.wakemesh.domain.model.Phase
import dev.wakemesh.domain.model.Reason
import dev.wakemesh.domain.model.Reply
import dev.wakemesh.domain.model.ResultCode
import dev.wakemesh.domain.model.SnoozeVector

internal fun Reduction.localStop(input: Input.LocalStop): Reply {
    val known = state.occurrences[input.occurrenceId] ?: return rejected(Reason.UNKNOWN_PLAN)
    val occurrence = heardNow(known)
    refuseLocalAction(input.origin, occurrence)?.let { return it }
    dismiss(occurrence, Dismissal(self, input.origin.messageId, occurrence.planRevision))
    announce(
        input.origin,
        known,
        Outbound.Stop(occurrence.id, occurrence.planRevision, occurrence.round),
    )
    return APPLIED
}

internal fun Reduction.localSnooze(input: Input.LocalSnooze): Reply {
    val known = state.occurrences[input.occurrenceId] ?: return rejected(Reason.UNKNOWN_PLAN)
    val occurrence = heardNow(known)
    refuseLocalAction(input.origin, occurrence)?.let { return it }
    val duration = input.durationSec ?: occurrence.snoozeSec
    if (duration !in 1..AlarmSpec.MAX_SNOOZE_SEC) return rejected(Reason.INVALID_PLAN)
    val round = occurrence.round + 1
    if (round > Limits.MAX_SNOOZE_ROUND) return rejected(Reason.SNOOZE_LIMIT)
    val resume = now.utcMs + duration * 1000L
    // The button promises this delay on this very device. Without an own ring the first target keeps the promise.
    val fromOffset = localPlan(occurrence)?.offsetSec ?: occurrence.targets.values.minOf { it.offsetSec }
    val vector = SnoozeVector(round, resume, self, input.origin.messageId, fromOffset)
    if (!fitsWindow(occurrence, vector)) return rejected(Reason.OUT_OF_WINDOW)
    mergeSnooze(occurrence, vector)
    announce(
        input.origin,
        known,
        Outbound.Snooze(occurrence.id, occurrence.planRevision, round, resume, fromOffset),
    )
    return APPLIED
}

internal fun Reduction.remoteStop(input: Input.RemoteStop): Reply {
    val occurrence = state.occurrences[input.occurrenceId]?.let { addressedBy(input.planRevision, it) }
        ?: return unknownOccurrence(input.occurrenceId, input.planRevision)
    // The date is the same in every revision, so a known sender need not wait for the newer plan.
    val started = occurrence.baseUtcMs - now.utcMs <= Limits.SKEW_MS
    val enough = started && mayControl(input.origin.senderId, occurrence)
    val revision = if (enough) minOf(input.planRevision, occurrence.planRevision) else input.planRevision
    refuseRemoteAction(input.origin, occurrence, revision)?.let { return it }
    dismiss(occurrence, Dismissal(input.origin.senderId, input.origin.messageId, input.planRevision))
    return APPLIED
}

internal fun Reduction.remoteSnooze(input: Input.RemoteSnooze): Reply {
    val occurrence = state.occurrences[input.occurrenceId]?.let { addressedBy(input.planRevision, it) }
        ?: return unknownOccurrence(input.occurrenceId, input.planRevision)
    refuseRemoteAction(input.origin, occurrence, input.planRevision)?.let { return it }
    val movedByEdit = input.planRevision < occurrence.planRevision &&
        occurrence.baseUtcMs != occurrence.firstBaseUtcMs
    val vector = SnoozeVector(
        input.round,
        input.resumeUtcMs,
        input.origin.senderId,
        input.origin.messageId,
        input.fromOffsetSec,
    )
    val latestResume = input.origin.sentUtcMs + Limits.MAX_SNOOZE_MS + Limits.SKEW_MS
    return when {
        input.round !in 1..Limits.MAX_SNOOZE_ROUND -> rejected(Reason.SNOOZE_LIMIT)
        !fitsWindow(occurrence, vector) -> rejected(Reason.OUT_OF_WINDOW)
        input.resumeUtcMs > latestResume -> rejected(Reason.INVALID_PLAN)
        occurrence.phase == Phase.DISMISSED -> stale(Reason.INVALID_STATE)
        // The snooze refers to a start time that the author has already replaced.
        movedByEdit -> stale(Reason.OUTDATED)
        isLeftOut(occurrence) ->
            // The senders no longer count this node, so a Stop of the postponed ring would not come here.
            if (occurrence.phase == Phase.RINGING) {
                close(occurrence, Phase.TIMED_OUT, notice = null)
                APPLIED
            } else {
                stale(Reason.OUTDATED)
            }
        else -> if (mergeSnooze(occurrence, vector)) APPLIED else stale(Reason.OUTDATED)
    }
}

internal fun Reduction.peerArmed(input: Input.PeerArmed): Reply {
    refuseSender(input.origin)?.let { return it }
    val occurrence = state.occurrences[input.occurrenceId] ?: return failed(Reason.UNKNOWN_PLAN)
    val plan = occurrence.targets[input.origin.senderId] ?: return rejected(Reason.FORBIDDEN)
    val matches = input.planRevision == occurrence.planRevision && input.round == occurrence.round &&
        input.triggerUtcMs == plan.triggerUtcMs
    if (!matches) return stale(Reason.OUTDATED)
    put(occurrence.copy(targets = occurrence.targets + (plan.deviceId to plan.copy(armState = ArmState.ARMED))))
    return APPLIED
}

internal fun Reduction.peerAck(input: Input.PeerAck): Reply {
    refuseSender(input.origin)?.let { return it }
    val occurrence = state.occurrences.values.firstOrNull { it.delivery?.messageId == input.inReplyTo }
    val delivery = occurrence?.delivery ?: return stale(Reason.OUTDATED)
    // A refusal means that the peer may still ring, so it stays unconfirmed.
    val verdict = if (input.code == ResultCode.DUPLICATE) input.original else input.code
    if (verdict == null || verdict == ResultCode.REJECTED || verdict == ResultCode.FAILED) return APPLIED
    put(occurrence.copy(delivery = delivery.copy(unconfirmed = delivery.unconfirmed - input.origin.senderId)))
    return APPLIED
}

/** A target acts on its own ringing. Anything else needs an authorized controller and an active occurrence. */
private fun Reduction.refuseLocalAction(origin: Origin.Local, occurrence: Occurrence): Reply? = when {
    occurrence.phase == Phase.RINGING -> null
    occurrence.phase == Phase.DISMISSED -> stale(Reason.INVALID_STATE)
    !isAuthorized(origin) -> rejected(Reason.FORBIDDEN)
    !mayControl(self, occurrence) -> rejected(Reason.FORBIDDEN)
    occurrence.phase == Phase.SKIPPED -> rejected(Reason.INVALID_STATE)
    now.utcMs < occurrence.baseUtcMs -> rejected(Reason.INVALID_STATE)
    now.utcMs > occurrence.baseUtcMs + Limits.WINDOW_MS -> rejected(Reason.OUT_OF_WINDOW)
    else -> null
}

private fun Reduction.refuseRemoteAction(origin: Origin.Remote, occurrence: Occurrence, planRevision: Long): Reply? {
    // The action refers to a plan that is still on its way: its rights and times are unknown here.
    val known = maxOf(occurrence.planRevision, state.alarms[occurrence.id.alarmId]?.revision ?: 0)
    if (planRevision > known) return failed(Reason.UNKNOWN_PLAN)
    if (!mayControl(origin.senderId, occurrence)) return rejected(Reason.FORBIDDEN)
    // The action belongs to an earlier time of this date, which the author has moved since.
    if (planRevision < occurrence.movedRevision) return stale(Reason.OUTDATED)
    val start = if (planRevision < occurrence.planRevision) occurrence.firstBaseUtcMs else occurrence.baseUtcMs
    val early = start - now.utcMs
    return when {
        occurrence.round > 0 || early <= Limits.SKEW_MS -> null
        early <= Limits.EARLY_RETRY_MS -> failed(Reason.CLOCK_SKEW)
        // Final even if the sender's clock was past the start: a retried Stop of a false ring would
        // otherwise be accepted in the morning and silence the real one (R4).
        else -> rejected(Reason.INVALID_STATE)
    }
}

/** An unknown date is never created by an action. FAILED lets the sender retry after the plan arrives. */
private fun Reduction.unknownOccurrence(id: OccurrenceId, planRevision: Long): Reply {
    val record = state.alarms[id.alarmId] ?: return failed(Reason.UNKNOWN_PLAN)
    val spec = record.spec ?: return stale(Reason.OUTDATED)
    return when {
        planRevision > record.revision -> failed(Reason.UNKNOWN_PLAN)
        AlarmCalendar.baseUtcMs(spec, id.date) > now.utcMs -> rejected(Reason.INVALID_STATE)
        else -> stale(Reason.OUTDATED)
    }
}

/** The same rule on every node: no target may be moved outside the occurrence window. */
private fun fitsWindow(occurrence: Occurrence, snooze: SnoozeVector): Boolean {
    val lastRing = snooze.ringUtcMs(occurrence.targets.values.maxOf { it.offsetSec })
    return snooze.resumeUtcMs >= occurrence.firstBaseUtcMs && lastRing <= occurrence.baseUtcMs + Limits.WINDOW_MS
}

/** Also reaches the targets of [before], the plan heard until now: a node that the move left out may still sound. */
private fun Reduction.announce(origin: Origin.Local, before: Occurrence, message: Outbound) {
    val occurrence = state.occurrences.getValue(before.id)
    val recipients = before.targets.keys + occurrence.targets.keys + state.household.ownerId - self
    put(occurrence.copy(delivery = Delivery(origin.messageId, recipients)))
    broadcast(origin.messageId, occurrence.version, recipients, message)
}
