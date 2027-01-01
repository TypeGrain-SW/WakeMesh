package dev.wakemesh.delivery

import dev.wakemesh.domain.calendar.AlarmCalendar
import dev.wakemesh.domain.model.DeviceId
import dev.wakemesh.domain.model.Occurrence
import dev.wakemesh.domain.model.Phase
import dev.wakemesh.domain.model.State

/**
 * Until when this node may ring by a plan of [writer] that is no longer in force, or null. A change that came after
 * the start of a date does not touch that date (ADR-002), so a delayed or snoozed ring of the old plan stays here.
 */
internal fun State.outdatedRingUntilUtcMs(writer: DeviceId, nowUtcMs: Long): Long? = occurrences.values
    .filter { alarms[it.id.alarmId]?.writerId == writer }
    .mapNotNull { outdatedUntilUtcMs(it, nowUtcMs) }
    .maxOrNull()

private fun State.outdatedUntilUtcMs(occurrence: Occurrence, nowUtcMs: Long): Long? {
    val trigger = occurrence.targets[self]?.triggerUtcMs ?: return null
    val planned = plannedRingUtcMs(occurrence)
    return when {
        // It may be snoozed again, and nobody knows when it ends.
        occurrence.phase == Phase.RINGING -> (nowUtcMs + RINGING_RECHECK_MS).takeIf { planned == null }
        !occurrence.isWaiting || trigger <= nowUtcMs -> null
        // A snooze has its own time. It is usual while the plan still has this date.
        occurrence.round > 0 -> trigger.takeIf { planned == null }
        else -> trigger.takeIf { it != planned }
    }
}

private fun State.plannedRingUtcMs(occurrence: Occurrence): Long? {
    val (alarmId, date) = occurrence.id
    val record = alarms[alarmId] ?: return null
    val spec = record.spec?.takeIf { it.enabled && AlarmCalendar.isScheduled(it, date) } ?: return null
    val target = spec.target(self) ?: return null
    if (record.isSkipped(date)) return null
    return (record.stamps[date] ?: AlarmCalendar.baseUtcMs(spec, date)) + target.offsetSec * MS_PER_SECOND
}

private const val RINGING_RECHECK_MS = 60_000L
private const val MS_PER_SECOND = 1_000L
