package dev.wakemesh.protocol

import dev.wakemesh.protocol.v1.AlarmSpec
import dev.wakemesh.protocol.v1.AlarmTarget
import dev.wakemesh.protocol.v1.AlarmUpsert
import dev.wakemesh.protocol.v1.Occurrence
import java.time.LocalDate

private const val HOUR_MS = 3_600_000L
private const val DAY_MS = 24 * HOUR_MS
private const val MAX_SOUND_PROFILE_CHARS = 64

// Local time of a date relative to its UTC midnight, for zone offsets from +14 to -12 hours.
private val BASE_TIME_SPREAD = -14 * HOUR_MS..36 * HOUR_MS

internal class AlarmValidator(private val supportedCapabilities: Set<String>) {
    fun upsert(upsert: AlarmUpsert, prefix: String): WireError? =
        ensure(upsert.hasSpec(), "${prefix}spec", "is missing")
            ?: spec(upsert.spec, "${prefix}spec.")
            ?: occurrences(upsert, "${prefix}occurrences")

    private fun spec(spec: AlarmSpec, prefix: String): WireError? =
        checkRequired(spec.requiredCapabilitiesList, supportedCapabilities, "${prefix}required_capabilities")
            ?: checkUuid(spec.alarmId, "${prefix}alarm_id")
            ?: checkPositive(spec.revision, "${prefix}revision")
            ?: movedRevision(spec, "${prefix}moved_revision")
            ?: checkUuid(spec.writerId, "${prefix}writer_id")
            ?: ensure(spec.hasEnabled(), "${prefix}enabled", "is missing")
            ?: checkZone(spec.zoneId, "${prefix}zone_id")
            ?: checkLocalTime(spec.localTime, "${prefix}local_time")
            ?: schedule(spec, prefix)
            ?: checkKnown<UnknownPolicy>(spec.unknownPolicy, "${prefix}unknown_policy")
            ?: checkRange(spec.snoozeSec, 1..Wm1.MAX_SNOOZE_SEC, "${prefix}snooze_sec")
            ?: checkRange(spec.targetsCount, 1..Wm1.MAX_TARGETS, "${prefix}targets")
            ?: firstError(spec.targetsList, "${prefix}targets", ::target)
            ?: checkUnique(spec.targetsList.map { it.deviceId }, "${prefix}targets")

    private fun movedRevision(spec: AlarmSpec, field: String): WireError? {
        if (!spec.hasMovedRevision()) return null
        return checkPositive(spec.movedRevision, field)
            ?: ensure(spec.movedRevision <= spec.revision, field, "is newer than the plan")
    }

    private fun schedule(spec: AlarmSpec, prefix: String): WireError? {
        val weekdays = spec.weekdaysList
        if (weekdays.isEmpty()) {
            return ensure(parseDate(spec.oneShotDate) != null, "${prefix}one_shot_date", "must be a date when weekdays are empty")
        }
        return ensure(spec.oneShotDate.isEmpty(), "${prefix}one_shot_date", "contradicts weekdays")
            ?: ensure(weekdays.all { it in 1..7 }, "${prefix}weekdays", "must be in 1..7")
            ?: checkUnique(weekdays, "${prefix}weekdays")
    }

    private fun target(target: AlarmTarget, field: String): WireError? =
        checkUuid(target.deviceId, "$field.device_id")
            ?: checkRange(target.offsetSec, 0..Wm1.MAX_OFFSET_SEC, "$field.offset_sec")
            ?: checkKnown<TargetPresence>(target.presence, "$field.presence")
            ?: ensure(target.soundProfile.length <= MAX_SOUND_PROFILE_CHARS, "$field.sound_profile", "is too long")

    private fun occurrences(upsert: AlarmUpsert, field: String): WireError? =
        ensure(upsert.occurrencesCount <= Wm1.MAX_OCCURRENCES, field, "has too many items")
            ?: firstError(upsert.occurrencesList, field) { item, path -> occurrence(item, upsert.spec, path) }
            ?: ensure(
                upsert.occurrencesList.zipWithNext().all { (a, b) ->
                    a.occurrenceId < b.occurrenceId && a.baseUtcMs < b.baseUtcMs
                },
                field,
                "must be strictly ascending",
            )

    private fun occurrence(occurrence: Occurrence, spec: AlarmSpec, field: String): WireError? {
        val id = parseOccurrenceId(occurrence.occurrenceId)
            ?: return checkOccurrenceId(occurrence.occurrenceId, "$field.occurrence_id")
        return ensure(id.alarmId == spec.alarmId, "$field.occurrence_id", "belongs to another alarm")
            ?: ensure(isScheduled(id.localDate, spec), "$field.occurrence_id", "is not in the schedule")
            ?: checkUtcMs(occurrence.baseUtcMs, "$field.base_utc_ms")
            ?: (if (occurrence.hasSkipRevision()) checkPositive(occurrence.skipRevision, "$field.skip_revision") else null)
            ?: ensure(
                !occurrence.hasMovedRevision() || occurrence.movedRevision in 0..spec.movedRevision,
                "$field.moved_revision",
                "is newer than the last move of the alarm",
            )
            // Only a plausibility check: the author's UTC wins over a different local tzdata.
            ?: ensure(
                occurrence.baseUtcMs - id.localDate.toEpochDay() * DAY_MS in BASE_TIME_SPREAD,
                "$field.base_utc_ms",
                "does not match the date",
            )
    }

    private fun isScheduled(date: LocalDate, spec: AlarmSpec): Boolean =
        if (spec.weekdaysCount > 0) {
            date.dayOfWeek.value in spec.weekdaysList
        } else {
            date.toString() == spec.oneShotDate
        }
}
