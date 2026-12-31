package dev.wakemesh.app.ui.publicstation

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.wakemesh.app.R
import dev.wakemesh.app.ui.common.ClockTick
import dev.wakemesh.app.ui.common.FittingText
import dev.wakemesh.app.ui.common.MAX_SHIFT_DP
import dev.wakemesh.app.ui.common.burnInShift
import dev.wakemesh.app.ui.common.formatFullDate
import dev.wakemesh.app.ui.common.formatMoment
import dev.wakemesh.app.ui.common.formatTime
import dev.wakemesh.app.ui.common.isolateLtr
import dev.wakemesh.domain.publicapi.PublicReadiness
import java.time.Instant

internal val MinTouch = 56.dp
private const val CLOCK_MAX_SP = 220
private const val DATE_MAX_SP = 28
private const val STATUS_MAX_SP = 24

@Composable
internal fun ClockScreen(ui: PublicStationUi, tick: ClockTick, onUnlock: () -> Unit) {
    val shift = burnInShift(tick.nowUtcMs)
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding((MAX_SHIFT_DP + 4).dp)
            .absoluteOffset(shift.xDp.dp, shift.yDp.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        BigClock(tick, Modifier.weight(3f))
        val date = Instant.ofEpochMilli(tick.nowUtcMs).atZone(tick.style.zone).toLocalDate()
        Slot(0.7f) { FittingText(formatFullDate(date, tick.style.locale), DATE_MAX_SP) }
        StatusLines(ui, tick)
        OutlinedButton(onUnlock, Modifier.heightIn(min = MinTouch).testTag(PublicTestTags.UNLOCK)) {
            Text(stringResource(R.string.public_unlock))
        }
    }
}

@Composable
internal fun BigClock(tick: ClockTick, modifier: Modifier = Modifier) {
    val now = Instant.ofEpochMilli(tick.nowUtcMs).atZone(tick.style.zone).toLocalTime()
    val time = formatTime(now, tick.style)
    val description = stringResource(R.string.public_clock_description, time)
    Box(modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        FittingText(
            text = time,
            maxSp = CLOCK_MAX_SP,
            maxLines = 1,
            modifier = Modifier.testTag(PublicTestTags.CLOCK).semantics { contentDescription = description },
        )
    }
}

@Composable
private fun ColumnScope.StatusLines(ui: PublicStationUi, tick: ClockTick) {
    val errorColor = MaterialTheme.colorScheme.error
    when (ui) {
        PublicStationUi.Disconnected ->
            Slot(1.4f) { FittingText(stringResource(R.string.public_core_disconnected), STATUS_MAX_SP, color = errorColor) }

        is PublicStationUi.Ambient -> {
            ui.notice?.let { Slot(1.4f) { NoticeText(it) } }
            Slot(0.9f) { Readiness(ui.readiness, errorColor) }
            ui.nextAlarmUtcMs?.let {
                val moment = formatMoment(it, tick.nowUtcMs, tick.style)
                Slot(0.7f) { FittingText(stringResource(R.string.public_next_alarm, moment), STATUS_MAX_SP) }
            }
            powerText(ui.batteryPercent, ui.externalPower)?.let { Slot(0.7f) { FittingText(it, STATUS_MAX_SP) } }
        }

        is PublicStationUi.Snoozed -> {
            val until = formatMoment(ui.untilUtcMs, tick.nowUtcMs, tick.style)
            Slot(1.2f) {
                FittingText(
                    text = stringResource(R.string.public_snoozed_until, until),
                    maxSp = 48,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
            ui.notice?.let { Slot(1.4f) { NoticeText(it) } }
        }

        is PublicStationUi.Ringing -> Unit
    }
}

@Composable
private fun Readiness(readiness: PublicReadiness, errorColor: Color) {
    val (text, color) = when (readiness) {
        PublicReadiness.READY -> R.string.public_ready to MaterialTheme.colorScheme.onBackground
        PublicReadiness.NOT_READY -> R.string.public_not_ready to errorColor
        PublicReadiness.NOTHING_PLANNED -> R.string.public_nothing_planned to MaterialTheme.colorScheme.onBackground
        PublicReadiness.UNKNOWN -> R.string.public_readiness_unknown to MaterialTheme.colorScheme.onSurfaceVariant
    }
    FittingText(stringResource(text), STATUS_MAX_SP, color = color)
}

@Composable
private fun powerText(batteryPercent: Int?, externalPower: Boolean?): String? {
    val battery = batteryPercent?.let { stringResource(R.string.public_battery, isolateLtr("$it%")) }
    val power = externalPower?.let {
        stringResource(if (it) R.string.public_power_external else R.string.public_power_battery)
    }
    return listOfNotNull(battery, power).joinToString(" · ").ifEmpty { null }
}

@Composable
internal fun NoticeText(notice: PublicNotice, modifier: Modifier = Modifier) {
    val text = when (notice) {
        PublicNotice.STOPPED -> R.string.notice_stopped
        PublicNotice.OTHER_STATION_MAY_RING -> R.string.notice_other_station_may_ring
        PublicNotice.ALREADY_ENDED -> R.string.notice_already_ended
        PublicNotice.UNLOCK_REQUIRED -> R.string.notice_unlock_required
        PublicNotice.FAILED -> R.string.notice_failed
        PublicNotice.NOT_CONFIRMED -> R.string.notice_not_confirmed
    }
    val isCalm = notice == PublicNotice.STOPPED || notice == PublicNotice.ALREADY_ENDED
    FittingText(
        text = stringResource(text),
        maxSp = STATUS_MAX_SP,
        color = if (isCalm) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error,
        modifier = modifier.testTag(PublicTestTags.NOTICE).semantics { liveRegion = LiveRegionMode.Assertive },
    )
}

/** A share of the height. The text inside shrinks to fit, so the screen never scrolls. */
@Composable
private fun ColumnScope.Slot(weight: Float, content: @Composable () -> Unit) {
    Box(Modifier.weight(weight).fillMaxWidth(), contentAlignment = Alignment.Center) { content() }
}
