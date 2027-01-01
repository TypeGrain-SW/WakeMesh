package dev.wakemesh.domain.engine

import dev.wakemesh.domain.model.AlarmRecord
import dev.wakemesh.domain.model.AlarmTarget
import dev.wakemesh.domain.model.ArmState
import dev.wakemesh.domain.model.Authority
import dev.wakemesh.domain.model.DeviceId
import dev.wakemesh.domain.model.Effect
import dev.wakemesh.domain.model.Household
import dev.wakemesh.domain.model.Input
import dev.wakemesh.domain.model.MessageId
import dev.wakemesh.domain.model.Occurrence
import dev.wakemesh.domain.model.Origin
import dev.wakemesh.domain.model.Phase
import dev.wakemesh.domain.model.PresenceRule
import dev.wakemesh.domain.model.PresenceState
import dev.wakemesh.domain.model.Reason
import dev.wakemesh.domain.model.Reply
import java.util.UUID

internal fun Reduction.updateHousehold(input: Input.UpdateHousehold): Reply {
    val current = state.household
    val sameOwner = input.household.ownerId == current.ownerId
    // Every owner counts its own epochs. The first group of a new phone may be smaller than the last one here.
    if (sameOwner && input.household.membershipEpoch <= current.membershipEpoch) return stale(Reason.OUTDATED)
    state = state.copy(
        household = input.household,
        presence = if (sameOwner) state.presence else PresenceState(),
    )
    val removed = current.members - input.household.members
    if (sameOwner && self == current.ownerId && removed.isNotEmpty()) {
        val own = orderedAlarms().filter { it.writerId == self }
        own.forEach { planWithout(removed, it) }
        // The new revision does not touch a date that has already started, but its ring may still be ahead.
        own.flatMap { occurrencesOf(it.alarmId) }.forEach { takeOver(it) }
    }
    return APPLIED
}

/** A new revision like any other edit of the author, so that the remaining targets learn it too. */
private fun Reduction.planWithout(removed: Set<DeviceId>, record: AlarmRecord) {
    val spec = record.spec ?: return
    val (gone, rest) = spec.targets.partition { it.deviceId in removed }
    if (gone.isEmpty()) return
    val lost = uncovered(gone.map { it.presence to it.offsetSec }, rest.map { it.presence })
    val own = spec.target(self)
    val targets = if (lost == null) {
        rest
    } else {
        val standIn = (own ?: AlarmTarget(self)).copy(offsetSec = minOf(lost, own?.offsetSec ?: lost), presence = PresenceRule.ALWAYS)
        rest.filter { it.deviceId != self } + standIn
    }
    val id = "without|$self|${state.household.membershipEpoch}|${record.alarmId}"
    val origin = Origin.Local(Authority.AUTHORIZED, MessageId(UUID.nameUUIDFromBytes(id.toByteArray()).toString()))
    // Refused only for a single date that has started: takeOver keeps its ring.
    val _ = once(origin) { upsert(Input.UpsertAlarm(origin, spec.copy(revision = record.latestRevision + 1, targets = targets))) }
}

/**
 * This node rings in a started occurrence instead of the removed targets that nobody else stands in for. The
 * removed ones leave its targets.
 */
private fun Reduction.takeOver(occurrence: Occurrence) {
    if (!occurrence.isWaiting && occurrence.phase != Phase.OBSERVED && occurrence.phase != Phase.SUPPRESSED) return
    val members = state.household.members
    val (gone, rest) = occurrence.targets.values.partition { it.deviceId !in members }
    // Older rings are over. Taking them over would only report a missed alarm.
    val ahead = gone.filter { now.utcMs - it.triggerUtcMs <= Limits.LATE_MS }
    val lost = uncovered(ahead.map { it.presenceRule to it.offsetSec }, rest.map { it.presenceRule })
    if (lost == null) {
        // A device that is paired again has forgotten this ring, so it must not count as a target any more.
        if (gone.isNotEmpty() && rest.isNotEmpty()) put(occurrence.copy(targets = occurrence.targets.filterKeys { it in members }))
        return
    }
    val own = localPlan(occurrence)
    val offsetSec = if (own != null && occurrence.isWaiting) minOf(lost, own.offsetSec) else lost
    val standIn = (own ?: ahead.first()).copy(
        deviceId = self,
        offsetSec = offsetSec,
        presenceRule = PresenceRule.ALWAYS,
        soundProfile = own?.soundProfile ?: AlarmTarget.DEFAULT_SOUND,
        triggerUtcMs = occurrence.snooze?.ringUtcMs(offsetSec) ?: (occurrence.baseUtcMs + offsetSec * 1000L),
        armState = ArmState.IDLE,
    )
    val released = release(occurrence)
    put(
        released.copy(
            targets = released.targets.filterKeys { it in members } + (self to standIn),
            phase = if (occurrence.round > 0) Phase.SNOOZED else Phase.PENDING_ARM,
            generation = occurrence.generation + 1,
            closedUtcMs = null,
        ),
    )
}

/**
 * Smallest offset of the [gone] targets whose ring is lost, or null. A remaining target covers another one when it
 * always rings or rings under the same presence rule.
 */
private fun uncovered(gone: List<Pair<PresenceRule, Int>>, rest: List<PresenceRule>): Int? =
    if (PresenceRule.ALWAYS in rest) null else gone.filter { (rule, _) -> rule !in rest }.minOfOrNull { (_, offsetSec) -> offsetSec }

internal fun Reduction.leaveGroup(): Reply {
    val household = state.household
    if (household.ownerId == self) return rejected(Reason.INVALID_STATE)
    val foreign = state.alarms.values.filter { it.writerId != self }.map { it.alarmId }.toSet()
    for (occurrence in orderedOccurrences()) {
        // Without a record its author is unknown, and it cannot be an alarm of this node.
        if (occurrence.id.alarmId !in foreign && occurrence.id.alarmId in state.alarms) continue
        release(stopSound(occurrence))
        remove(occurrence.id)
    }
    drop { it is Effect.Broadcast || it is Effect.RequestSnapshot || it is Effect.Notify && it.alarmId in foreign }
    state = state.copy(
        household = Household(ownerId = self, membershipEpoch = household.membershipEpoch, members = setOf(self)),
        alarms = state.alarms - foreign,
        // A repeated message must be applied anew and not be taken for a copy.
        inbox = state.inbox.filterKeys { it.senderId == self },
        presence = PresenceState(),
    )
    return APPLIED
}
