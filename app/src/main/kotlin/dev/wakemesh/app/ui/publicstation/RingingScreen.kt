package dev.wakemesh.app.ui.publicstation

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonColors
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.wakemesh.app.R
import dev.wakemesh.app.ui.common.ClockTick
import dev.wakemesh.app.ui.common.FittingText
import dev.wakemesh.app.ui.common.splitSeconds
import dev.wakemesh.domain.publicapi.PublicAction

private val ButtonGap = 32.dp
private const val ACTION_MAX_SP = 44

@Composable
internal fun RingingScreen(ui: PublicStationUi.Ringing, tick: ClockTick, actions: PublicStationActions) {
    BoxWithConstraints(Modifier.fillMaxSize().padding(16.dp)) {
        val isWide = maxWidth > maxHeight
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            BigClock(tick, Modifier.weight(if (isWide) 0.8f else 0.6f))
            RingingNotice(ui, actions.onUnlock, Modifier.weight(0.6f))
            if (isWide) {
                Row(Modifier.weight(1.4f).fillMaxWidth(), Arrangement.spacedBy(ButtonGap)) {
                    ActionButtons(ui, actions) { Modifier.weight(1f).fillMaxHeight() }
                }
            } else {
                Column(Modifier.weight(2.2f).fillMaxWidth(), Arrangement.spacedBy(ButtonGap)) {
                    ActionButtons(ui, actions) { Modifier.weight(1f).fillMaxWidth() }
                }
            }
        }
    }
}

/** Snooze always comes first and Stop last. Colour, label and position all tell them apart. */
@Composable
private fun ActionButtons(ui: PublicStationUi.Ringing, actions: PublicStationActions, slot: () -> Modifier) {
    val colors = MaterialTheme.colorScheme
    if (PublicAction.SNOOZE in ui.allowedActions) {
        ActionButton(
            label = if (ui.pending == PublicAction.SNOOZE) stringResource(R.string.ring_snoozing) else snoozeLabel(ui.snoozeSec),
            enabled = PublicAction.SNOOZE !in ui.blocked,
            colors = ButtonDefaults.buttonColors(colors.secondaryContainer, colors.onSecondaryContainer),
            onClick = { actions.onSnooze(ui.token) },
            modifier = slot().testTag(PublicTestTags.SNOOZE),
        )
    }
    if (PublicAction.STOP in ui.allowedActions) {
        ActionButton(
            label = stringResource(if (ui.pending == PublicAction.STOP) R.string.ring_stopping else R.string.ring_stop),
            enabled = PublicAction.STOP !in ui.blocked,
            colors = ButtonDefaults.buttonColors(colors.primary, colors.onPrimary),
            onClick = { actions.onStop(ui.token) },
            modifier = slot().testTag(PublicTestTags.STOP),
        )
    }
}

@Composable
private fun ActionButton(
    label: String,
    enabled: Boolean,
    colors: ButtonColors,
    onClick: () -> Unit,
    modifier: Modifier,
) {
    Button(
        onClick = onClick,
        enabled = enabled,
        colors = colors,
        shape = RoundedCornerShape(28.dp),
        contentPadding = PaddingValues(12.dp),
        modifier = modifier,
    ) { FittingText(label, ACTION_MAX_SP, fontWeight = FontWeight.Bold) }
}

@Composable
private fun snoozeLabel(snoozeSec: Int): String {
    val (minutes, seconds) = splitSeconds(snoozeSec)
    return when {
        seconds == 0 -> pluralStringResource(R.plurals.ring_snooze_minutes, minutes, minutes)
        else -> stringResource(R.string.ring_snooze_minutes_seconds, minutes, seconds)
    }
}

@Composable
private fun RingingNotice(ui: PublicStationUi.Ringing, onUnlock: () -> Unit, modifier: Modifier) {
    val isActionHidden = ui.allowedActions.size < PublicAction.entries.size
    val needsUnlock = isActionHidden || ui.notice == PublicNotice.UNLOCK_REQUIRED
    val notice = ui.notice ?: PublicNotice.UNLOCK_REQUIRED.takeIf { ui.allowedActions.isEmpty() }
    Row(
        modifier = modifier.fillMaxWidth().heightIn(min = MinTouch),
        horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (notice != null) NoticeText(notice, Modifier.weight(1f))
        if (needsUnlock) {
            OutlinedButton(onUnlock, Modifier.heightIn(min = MinTouch).testTag(PublicTestTags.UNLOCK)) {
                Text(stringResource(R.string.public_unlock))
            }
        }
    }
}
