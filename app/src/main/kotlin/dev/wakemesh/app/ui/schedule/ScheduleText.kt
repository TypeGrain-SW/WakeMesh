package dev.wakemesh.app.ui.schedule

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import dev.wakemesh.app.R
import dev.wakemesh.app.ui.common.formatDate
import dev.wakemesh.app.ui.common.orderedIsoDays
import dev.wakemesh.app.ui.common.splitSeconds
import dev.wakemesh.app.ui.common.dayName
import dev.wakemesh.runtime.core.EditResult
import dev.wakemesh.runtime.core.ReadinessIssue
import java.time.DayOfWeek
import java.time.format.TextStyle
import java.util.Locale

@Composable
internal fun durationText(totalSec: Int): String {
    val (minutes, seconds) = splitSeconds(totalSec)
    if (seconds == 0) return pluralStringResource(R.plurals.duration_minutes, minutes, minutes)
    return stringResource(R.string.duration_minutes_seconds, minutes, seconds)
}

@Composable
internal fun delayText(delaySec: Int): String =
    if (delaySec == 0) stringResource(R.string.delay_none) else stringResource(R.string.delay_after, durationText(delaySec))

@Composable
internal fun repeatText(draft: AlarmDraft, locale: Locale): String = when {
    draft.repeat == RepeatMode.ONCE -> draft.oneShotDate?.let { formatDate(it, locale) }.orEmpty()
    draft.isoDays.size == DayOfWeek.entries.size -> stringResource(R.string.repeat_every_day)
    else -> orderedIsoDays(locale).filter { it in draft.isoDays }
        .joinToString(" ") { dayName(DayOfWeek.of(it), locale, TextStyle.SHORT_STANDALONE) }
}

@StringRes
internal fun DraftError.message(): Int = when (this) {
    DraftError.NO_DAYS, DraftError.INVALID_DAY -> R.string.error_no_days
    DraftError.NO_DATE -> R.string.error_no_date
    DraftError.IN_PAST -> R.string.error_in_past
    DraftError.NO_TARGETS -> R.string.error_no_targets
    DraftError.UNKNOWN_TARGET -> R.string.error_unknown_target
    DraftError.DELAY_RANGE -> R.string.error_delay_range
    DraftError.SNOOZE_RANGE -> R.string.error_snooze_range
    DraftError.LABEL_TOO_LONG -> R.string.error_label_too_long
}

@StringRes
internal fun EditResult.message(): Int = when (this) {
    EditResult.CONFLICT -> R.string.save_conflict
    EditResult.SESSION_ENDED -> R.string.save_session_ended
    EditResult.ADMIN_REQUIRED -> R.string.schedule_station
    EditResult.IN_PAST -> R.string.error_in_past
    EditResult.SKIP_LIMIT -> R.string.save_skip_limit
    EditResult.INVALID -> R.string.save_invalid
    EditResult.SAVED, EditResult.FAILED -> R.string.save_failed
}

@StringRes
internal fun ReadinessIssue.message(): Int = when (this) {
    ReadinessIssue.STORAGE_FAILED -> R.string.issue_storage
    ReadinessIssue.EXACT_ALARMS_OFF -> R.string.issue_exact_alarms
    ReadinessIssue.ALARMS_MUTED -> R.string.issue_muted
    ReadinessIssue.NOTIFICATIONS_OFF -> R.string.issue_notifications
    ReadinessIssue.FULL_SCREEN_OFF -> R.string.issue_full_screen
    ReadinessIssue.OVER_APPS_OFF -> R.string.issue_over_apps
}

@StringRes
internal fun ArmedState.message(): Int = when (this) {
    ArmedState.ARMED -> R.string.armed_yes
    ArmedState.OLDER_REVISION -> R.string.armed_older
    ArmedState.FAILED -> R.string.armed_failed
    ArmedState.UNKNOWN -> R.string.armed_unknown
}

@StringRes
internal fun RiskState.message(): Int = when (this) {
    RiskState.NONE -> R.string.risk_none
    RiskState.MAY_NOT_RING -> R.string.risk_may_not_ring
    RiskState.MAY_RING_EXTRA -> R.string.risk_may_ring_extra
    RiskState.UNKNOWN -> R.string.risk_unknown
}
