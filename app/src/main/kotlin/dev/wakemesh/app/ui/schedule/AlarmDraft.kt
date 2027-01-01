package dev.wakemesh.app.ui.schedule

import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

const val MAX_DELAY_SEC = 60 * 60
const val MIN_SNOOZE_SEC = 60
const val MAX_SNOOZE_SEC = 15 * 60
const val STEP_SEC = 60
const val MAX_LABEL_LENGTH = 80

enum class RepeatMode { WEEKLY, ONCE }

/** Editor values. Seconds are kept as received, so opening and saving never rounds a stored delay. */
data class AlarmDraft(
    val alarmId: String? = null,
    /** The revision being edited. Core rejects the save if the alarm has changed since then. */
    val baseRevision: Long? = null,
    val enabled: Boolean = true,
    val time: LocalTime = LocalTime.of(7, 0),
    /** Zone of a saved alarm. Null takes the zone of the station. */
    val zone: ZoneId? = null,
    val repeat: RepeatMode = RepeatMode.WEEKLY,
    val isoDays: Set<Int> = emptySet(),
    val oneShotDate: LocalDate? = null,
    /** Station ID to delay in seconds. */
    val targets: Map<String, Int> = emptyMap(),
    /** Those of the [targets] that stay silent while the owner is away. */
    val homeOnly: Set<String> = emptySet(),
    val snoozeSec: Int = 10 * 60,
    val label: String = "",
)

enum class DraftError {
    NO_DAYS, INVALID_DAY, NO_DATE, IN_PAST, NO_TARGETS, UNKNOWN_TARGET, DELAY_RANGE, SNOOZE_RANGE, LABEL_TOO_LONG,
}

fun validateDraft(draft: AlarmDraft, stationIds: Set<String>, now: ZonedDateTime): Set<DraftError> = buildSet {
    when (draft.repeat) {
        RepeatMode.WEEKLY -> {
            if (draft.isoDays.isEmpty()) add(DraftError.NO_DAYS)
            if (draft.isoDays.any { it !in 1..7 }) add(DraftError.INVALID_DAY)
        }

        RepeatMode.ONCE -> when {
            draft.oneShotDate == null -> add(DraftError.NO_DATE)
            draft.enabled && !isInFuture(draft.oneShotDate, draft.time, now) -> add(DraftError.IN_PAST)
        }
    }
    if (draft.targets.isEmpty()) add(DraftError.NO_TARGETS)
    if (!stationIds.containsAll(draft.targets.keys)) add(DraftError.UNKNOWN_TARGET)
    if (draft.targets.values.any { it !in 0..MAX_DELAY_SEC }) add(DraftError.DELAY_RANGE)
    if (draft.snoozeSec !in MIN_SNOOZE_SEC..MAX_SNOOZE_SEC) add(DraftError.SNOOZE_RANGE)
    if (draft.label.length > MAX_LABEL_LENGTH) add(DraftError.LABEL_TOO_LONG)
}

private fun isInFuture(date: LocalDate, time: LocalTime, now: ZonedDateTime): Boolean {
    val zone: ZoneId = now.zone
    return ZonedDateTime.of(date, time, zone).toInstant() > now.toInstant()
}

/** The other repeat mode stays in the editor for switching back, but it must not reach Core. */
fun AlarmDraft.normalized(): AlarmDraft {
    val common = copy(label = label.trim(), homeOnly = homeOnly intersect targets.keys)
    return when (repeat) {
        RepeatMode.WEEKLY -> common.copy(oneShotDate = null)
        RepeatMode.ONCE -> common.copy(isoDays = emptySet())
    }
}

/** While the owner is away this alarm rings nowhere. */
val AlarmDraft.isSilentWhenAway: Boolean get() = targets.isNotEmpty() && homeOnly.containsAll(targets.keys)

/** Moves by one step and lands on whole minutes, inside [range]. */
fun stepSeconds(currentSec: Int, up: Boolean, range: IntRange): Int {
    val next = if (up) {
        Math.floorDiv(currentSec, STEP_SEC) * STEP_SEC + STEP_SEC
    } else {
        -Math.floorDiv(-currentSec, STEP_SEC) * STEP_SEC - STEP_SEC
    }
    return next.coerceIn(range)
}
