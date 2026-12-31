package dev.wakemesh.domain.engine

import dev.wakemesh.domain.calendar.AlarmCalendar
import dev.wakemesh.domain.model.AlarmRecord
import dev.wakemesh.domain.model.AlarmSpec
import dev.wakemesh.domain.model.Occurrence
import dev.wakemesh.domain.model.Phase
import java.time.LocalDate

/*
 * A date that has already started may be moved to a later time of the same day. The author marks such an edit
 * with AlarmSpec.movedRevision, so every node decides in the same way, whatever it has seen before.
 */

/** Only the author compares the times: other nodes may have missed the previous revision. */
internal fun Reduction.withMovedRevision(spec: AlarmSpec, known: AlarmSpec?): AlarmSpec {
    if (known == null) return spec.copy(movedRevision = 0)
    val moved = spec.revision > known.revision && isMovedLater(known, spec)
    return spec.copy(movedRevision = if (moved) spec.revision else minOf(known.movedRevision, spec.revision))
}

private fun Reduction.isMovedLater(known: AlarmSpec, spec: AlarmSpec): Boolean {
    val today = AlarmCalendar.localDate(now.utcMs, spec.zoneId)
    val dates = (-1L until Limits.HORIZON_DAYS).map { today.plusDays(it) } + listOfNotNull(spec.oneShotDate)
    return dates.any { AlarmCalendar.baseUtcMs(spec, it) > AlarmCalendar.baseUtcMs(known, it) }
}

/**
 * New ring of a started date that a newer plan has moved to a later time, or null. A Stop of the newer
 * plan may have come first; then the date stays closed.
 */
private fun Reduction.movedRing(old: Occurrence): Occurrence? {
    val record = state.alarms[old.id.alarmId] ?: return null
    val spec = record.spec ?: return null
    if (spec.movedRevision <= maxOf(old.planRevision, old.dismissal?.planRevision ?: 0)) return null
    val base = plannedDates(record)[old.id.date] ?: labelled(record, spec, old.id.date) ?: return null
    return if (base > old.baseUtcMs) newOccurrence(record, spec, old.id.date, base, old) else null
}

/**
 * The author's own label of a date that a late plan does not cover any more, for example because the new time
 * has been skipped since. It still tells that the old time is over.
 */
private fun Reduction.labelled(record: AlarmRecord, spec: AlarmSpec, date: LocalDate): Long? =
    record.stamps[date]?.takeIf { spec.enabled && spec.target(self) != null && it >= now.utcMs - Limits.WINDOW_MS }

/** Everything but an audible ring gives way to the new time. The sound goes on until Stop or its limit. */
internal fun Reduction.replaceMoved() {
    for (old in orderedOccurrences().filter { it.phase != Phase.RINGING }) {
        val next = movedRing(old) ?: continue
        release(old)
        put(next)
    }
}

/** The user acts on the sound. Once the new time has come, that sound is the new ring. */
internal fun Reduction.heardNow(occurrence: Occurrence): Occurrence {
    val next = asMovedRing(occurrence) ?: return occurrence
    return if (next.targets.getValue(self).triggerUtcMs <= now.utcMs) next else occurrence
}

/** The occurrence that an action of [planRevision] is about: the audible ring or the one that follows it. */
internal fun Reduction.addressedBy(planRevision: Long, occurrence: Occurrence): Occurrence {
    val next = asMovedRing(occurrence) ?: return occurrence
    return if (planRevision >= next.movedRevision) next else heardNow(occurrence)
}

/** The new ring that takes over the sound of the old one. It is not stored here: the action may be refused. */
private fun Reduction.asMovedRing(old: Occurrence): Occurrence? =
    if (old.phase != Phase.RINGING) {
        null
    } else {
        movedRing(old)?.takeIf { it.isWaiting }?.copy(phase = Phase.RINGING, ringing = old.ringing)
    }

/** The author has moved the date to a later time and taken this node out of the targets: only the old ring is left here. */
internal fun Reduction.isLeftOut(occurrence: Occurrence): Boolean {
    val spec = state.alarms[occurrence.id.alarmId]?.spec ?: return false
    return spec.movedRevision > occurrence.planRevision && spec.target(self) == null && localPlan(occurrence) != null
}
