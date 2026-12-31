package dev.wakemesh.domain.engine

import dev.wakemesh.domain.model.AlarmRecord
import dev.wakemesh.domain.model.AlarmTarget
import dev.wakemesh.domain.model.Authority
import dev.wakemesh.domain.model.DeviceId
import dev.wakemesh.domain.model.Effect
import dev.wakemesh.domain.model.Household
import dev.wakemesh.domain.model.Input
import dev.wakemesh.domain.model.MessageId
import dev.wakemesh.domain.model.Origin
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
        orderedAlarms().filter { it.writerId == self }.forEach { planWithout(removed, it) }
    }
    return APPLIED
}

/** A new revision like any other edit of the author, so that the remaining targets learn it too. */
private fun Reduction.planWithout(removed: Set<DeviceId>, record: AlarmRecord) {
    val spec = record.spec ?: return
    val remaining = spec.targets.filter { it.deviceId !in removed }
    if (remaining.size == spec.targets.size) return
    val targets = remaining.ifEmpty { listOf(AlarmTarget(self, spec.targets.minOf { it.offsetSec })) }
    val id = "without|$self|${state.household.membershipEpoch}|${record.alarmId}"
    val origin = Origin.Local(Authority.AUTHORIZED, MessageId(UUID.nameUUIDFromBytes(id.toByteArray()).toString()))
    // Refused only for a date in the past, where the targets do not matter any more.
    val _ = once(origin) { upsert(Input.UpsertAlarm(origin, spec.copy(revision = record.latestRevision + 1, targets = targets))) }
}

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
