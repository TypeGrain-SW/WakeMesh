package dev.wakemesh.delivery

import dev.wakemesh.domain.calendar.AlarmCalendar
import dev.wakemesh.domain.model.DeviceId
import dev.wakemesh.domain.model.Occurrence
import dev.wakemesh.domain.model.State

/**
 * Last ring ahead on this node that the present plans of [writer] do not contain, or null. A change that came after
 * the start of a date does not touch that date (ADR-002), so a delayed ring of the old plan stays here.
 */
internal fun State.lastOutdatedRingUtcMs(writer: DeviceId, nowUtcMs: Long): Long? = occurrences.values
    .filter { it.isWaiting && it.round == 0 && alarms[it.id.alarmId]?.writerId == writer }
    .mapNotNull { occurrence ->
        val trigger = occurrence.targets[self]?.triggerUtcMs
        trigger?.takeIf { it > nowUtcMs && it != plannedRingUtcMs(occurrence) }
    }
    .maxOrNull()

private fun State.plannedRingUtcMs(occurrence: Occurrence): Long? {
    val (alarmId, date) = occurrence.id
    val record = alarms[alarmId] ?: return null
    val spec = record.spec?.takeIf { it.enabled && AlarmCalendar.isScheduled(it, date) } ?: return null
    val target = spec.target(self) ?: return null
    if (record.isSkipped(date)) return null
    return (record.stamps[date] ?: AlarmCalendar.baseUtcMs(spec, date)) + target.offsetSec * MS_PER_SECOND
}

private const val MS_PER_SECOND = 1_000L
