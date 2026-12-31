package dev.wakemesh.domain.calendar

import dev.wakemesh.domain.model.AlarmSpec
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** One scheduled date with its UTC start. */
data class PlannedDate(val date: LocalDate, val baseUtcMs: Long)

/** Calendar rules of RFC section 6. The result depends only on the arguments and the JVM tzdata. */
object AlarmCalendar {
    /** Longest search for the next date when many dates are skipped. */
    private const val NEXT_SEARCH_DAYS = 400L

    /** UTC start on [date]: a DST gap moves to its end, an overlap uses the earlier instant. */
    fun baseUtcMs(spec: AlarmSpec, date: LocalDate): Long {
        val local = date.atTime(spec.localTime)
        val rules = spec.zoneId.rules
        val offsets = rules.getValidOffsets(local)
        val instant = if (offsets.isEmpty()) {
            rules.getTransition(local).instant
        } else {
            offsets.minOf { local.toInstant(it) }
        }
        return instant.toEpochMilli()
    }

    fun isScheduled(spec: AlarmSpec, date: LocalDate): Boolean =
        spec.oneShotDate?.let { it == date } ?: (date.dayOfWeek in spec.weekdays)

    fun localDate(utcMs: Long, zone: ZoneId): LocalDate = Instant.ofEpochMilli(utcMs).atZone(zone).toLocalDate()

    /** Scheduled dates of [days] local days, starting with the date of [fromUtcMs], not earlier than it. */
    fun materialize(spec: AlarmSpec, fromUtcMs: Long, days: Int): List<PlannedDate> {
        val first = localDate(fromUtcMs, spec.zoneId)
        return (0L until days)
            .map { first.plusDays(it) }
            .filter { isScheduled(spec, it) }
            .map { PlannedDate(it, baseUtcMs(spec, it)) }
            .filter { it.baseUtcMs >= fromUtcMs }
    }

    /** First scheduled date strictly after [afterUtcMs] that is not [excluded]. */
    fun next(spec: AlarmSpec, afterUtcMs: Long, excluded: (LocalDate) -> Boolean): PlannedDate? {
        val oneShot = spec.oneShotDate
        val first = localDate(afterUtcMs, spec.zoneId)
        val dates = if (oneShot != null) {
            sequenceOf(oneShot)
        } else {
            (0L..NEXT_SEARCH_DAYS).asSequence().map { first.plusDays(it) }.filter { isScheduled(spec, it) }
        }
        return dates
            .filterNot(excluded)
            .map { PlannedDate(it, baseUtcMs(spec, it)) }
            .firstOrNull { it.baseUtcMs > afterUtcMs }
    }
}
