package dev.wakemesh.runtime.storage

import dev.wakemesh.domain.model.ArmState
import dev.wakemesh.domain.model.Delivery
import dev.wakemesh.domain.model.DeviceId
import dev.wakemesh.domain.model.Dismissal
import dev.wakemesh.domain.model.Effect
import dev.wakemesh.domain.model.EffectId
import dev.wakemesh.domain.model.InboxEntry
import dev.wakemesh.domain.model.InboxKey
import dev.wakemesh.domain.model.MessageId
import dev.wakemesh.domain.model.Occurrence
import dev.wakemesh.domain.model.Outbound
import dev.wakemesh.domain.model.Phase
import dev.wakemesh.domain.model.Reply
import dev.wakemesh.domain.model.ResultCode
import dev.wakemesh.domain.model.Ringing
import dev.wakemesh.domain.model.SnoozeVector
import dev.wakemesh.domain.model.State

/**
 * Merges events of the locked period into a state by occurrence, plan revision and round
 * (RFC section 7). Stop and Snooze give the same result in any order; rings and local ends of the
 * final round follow the journal. Merging the same events again changes nothing, so a crash before
 * the journal is cleared is harmless.
 *
 * Events of a time that the author has replaced by a later one do not touch the new ring. Such a Stop is
 * still announced, because another node may play the old one.
 *
 * Messages to other nodes are added as pending effects. Timers and sound are left to the
 * `Reconcile` that must follow.
 */
object LockedMerge {
    fun merge(state: State, events: List<LockedEvent>): State = events
        .groupBy { it.occurrenceId }
        .entries.fold(state) { merged, (id, own) ->
            val occurrence = merged.occurrences[id]
            if (occurrence == null) merged else mergeOccurrence(merged, occurrence, own)
        }

    private fun mergeOccurrence(state: State, before: Occurrence, events: List<LockedEvent>): State {
        val (own, outdated) = events.partition { it.planRevision >= before.movedRevision }
        val snooze = own.filterIsInstance<LockedEvent.Snoozed>().maxByOrNull { it.vector }
        val stop = own.lastStop()
        val oldStop = outdated.lastStop()?.takeIf { InboxKey(state.self, it.messageId) !in state.inbox }

        val postponed = if (snooze == null) before else before.withSnooze(snooze, state.self)
        val played = own.fold(postponed) { occurrence, event -> occurrence.withLocal(event) }
        val after = if (stop == null) played else played.withStop(stop, state.self)

        val changed = if (after == before) before else after.copy(generation = before.generation + 1).unarmed(state.self)
        val merged = state.copy(
            occurrences = state.occurrences + (changed.id to changed),
            inbox = state.inbox + received(state, events),
            pendingEffects = if (changed == before) state.pendingEffects else state.pendingEffects.withoutLocal(before),
        )
        return when {
            stop != null && before.dismissal == null -> {
                merged.announce(changed, stop.messageId, Outbound.Stop(changed.id, stop.planRevision, changed.round))
            }
            oldStop != null && stop == null -> {
                val round = outdated.filterIsInstance<LockedEvent.Snoozed>().maxOfOrNull { it.vector.round } ?: 0
                merged.announce(changed, oldStop.messageId, Outbound.Stop(changed.id, oldStop.planRevision, round))
            }
            snooze != null && stop == null && changed.snooze == snooze.vector && before.snooze != snooze.vector -> {
                val vector = snooze.vector
                val message = Outbound.Snooze(changed.id, changed.planRevision, vector.round, vector.resumeUtcMs)
                merged.announce(changed, vector.messageId, message)
            }
            else -> merged
        }
    }

    private fun List<LockedEvent>.lastStop(): LockedEvent.Stopped? = filterIsInstance<LockedEvent.Stopped>()
        .minWithOrNull(compareBy({ -it.planRevision }, { it.messageId.value }))

    private fun received(state: State, events: List<LockedEvent>): Map<InboxKey, InboxEntry> = events
        .mapNotNull { event ->
            when (event) {
                is LockedEvent.Snoozed -> event.vector.messageId to event.at.utcMs
                is LockedEvent.Stopped -> event.messageId to event.atUtcMs
                is LockedEvent.RingStarted, is LockedEvent.Closed, is LockedEvent.Reopened -> null
            }
        }
        .associate { (id, atUtcMs) -> InboxKey(state.self, id) to InboxEntry(Reply(ResultCode.APPLIED), atUtcMs) }
        .filterKeys { it !in state.inbox }

    /** Results that the locked period has made obsolete must not be replayed. */
    private fun Map<EffectId, Effect>.withoutLocal(occurrence: Occurrence) = filterValues { effect ->
        when (effect) {
            is Effect.ArmTimer -> effect.plan.key.occurrenceId != occurrence.id
            is Effect.StartAudio -> effect.occurrenceId != occurrence.id
            else -> true
        }
    }

    private fun State.announce(occurrence: Occurrence, messageId: MessageId, message: Outbound): State {
        val recipients = occurrence.targets.keys + household.ownerId - self
        if (recipients.isEmpty()) return this
        val effect = Effect.Broadcast(EffectId("send/$messageId"), occurrence.version, messageId, recipients, message)
        return copy(
            occurrences = occurrences + (occurrence.id to occurrence.copy(delivery = Delivery(messageId, recipients))),
            pendingEffects = pendingEffects + (effect.id to effect),
        )
    }
}

private fun Occurrence.withSnooze(event: LockedEvent.Snoozed, self: DeviceId): Occurrence {
    val vector: SnoozeVector = event.vector
    val current = snooze
    // The author has moved this date since the projection was made; the new time wins, as for a remote snooze.
    val movedByEdit = event.planRevision < planRevision && baseUtcMs != firstBaseUtcMs
    if (phase == Phase.DISMISSED || movedByEdit || current != null && vector <= current) return this
    val postponed = copy(
        snooze = vector,
        snoozedAt = event.at,
        targets = targets.mapValues { (_, plan) ->
            plan.copy(triggerUtcMs = vector.resumeUtcMs + plan.offsetSec * MS_PER_SECOND, armState = ArmState.IDLE)
        },
    )
    val silent = phase == Phase.SUPPRESSED || phase == Phase.SKIPPED || phase == Phase.OBSERVED || self !in targets
    return if (silent) postponed else postponed.copy(phase = Phase.SNOOZED, ringing = null, closedUtcMs = null)
}

private fun Occurrence.withLocal(event: LockedEvent): Occurrence = when (event) {
    is LockedEvent.RingStarted -> withRing(event)
    is LockedEvent.Closed -> withEnd(event)
    is LockedEvent.Reopened -> reopened(event)
    is LockedEvent.Snoozed, is LockedEvent.Stopped -> this
}

private fun Occurrence.reopened(event: LockedEvent.Reopened): Occurrence {
    val isOver = phase == Phase.RINGING || phase in LockedEvent.Closed.PHASES
    if (!isOver || event.planRevision != planRevision || event.round != round) return this
    return copy(phase = if (round > 0) Phase.SNOOZED else Phase.PENDING_ARM, ringing = null, closedUtcMs = null)
}

private fun Occurrence.withRing(event: LockedEvent.RingStarted): Occurrence {
    if (!isWaiting || event.planRevision != planRevision || event.round != round) return this
    return copy(phase = Phase.RINGING, ringing = Ringing(event.started), armFailure = null, closedUtcMs = null)
}

private fun Occurrence.withEnd(event: LockedEvent.Closed): Occurrence {
    val active = isWaiting || phase == Phase.RINGING
    if (!active || event.planRevision != planRevision || event.round != round) return this
    return copy(phase = event.phase, ringing = null, armFailure = null, closedUtcMs = event.atUtcMs)
}

/** Stop ends the date whatever else happened to it. Only a move to a later time opens it again. */
private fun Occurrence.withStop(event: LockedEvent.Stopped, self: DeviceId): Occurrence {
    if (phase == Phase.DISMISSED) return this
    return copy(
        phase = Phase.DISMISSED,
        ringing = null,
        armFailure = null,
        dismissal = Dismissal(self, event.messageId, event.planRevision),
        closedUtcMs = event.atUtcMs,
    )
}

private fun Occurrence.unarmed(self: DeviceId): Occurrence {
    val plan = targets[self] ?: return this
    return copy(targets = targets + (self to plan.copy(armState = ArmState.IDLE)))
}

private const val MS_PER_SECOND = 1000L
