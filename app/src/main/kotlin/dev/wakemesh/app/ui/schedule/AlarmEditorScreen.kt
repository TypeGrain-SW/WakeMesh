package dev.wakemesh.app.ui.schedule

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.wakemesh.app.R
import dev.wakemesh.app.ui.common.ClockTick
import dev.wakemesh.app.ui.common.LocalUserActivity
import dev.wakemesh.app.ui.common.dayName
import dev.wakemesh.app.ui.common.formatDate
import dev.wakemesh.app.ui.common.formatMoment
import dev.wakemesh.app.ui.common.formatTime
import dev.wakemesh.app.ui.common.isolateLtr
import dev.wakemesh.app.ui.common.orderedIsoDays
import dev.wakemesh.app.ui.common.reportsUserActivity
import java.time.DayOfWeek
import java.time.Instant
import java.time.format.TextStyle
import java.util.Locale

class EditorActions(
    val onChange: ((AlarmDraft) -> AlarmDraft) -> Unit,
    val onSave: () -> Unit,
    val onDelete: () -> Unit,
    val onDeleteConfirmed: () -> Unit,
    val onClose: () -> Unit,
    val onDiscard: () -> Unit,
    val onKeepEditing: () -> Unit,
)

private enum class EditorDialog { TIME, DATE }

@Composable
fun AlarmEditorScreen(ui: ScheduleUi.Editing, tick: ClockTick, actions: EditorActions, modifier: Modifier = Modifier) {
    var dialog by remember { mutableStateOf<EditorDialog?>(null) }
    val draft = ui.draft
    val zone = draft.zone ?: ui.snapshot.zone
    Column(
        modifier = modifier
            .widthIn(max = ContentMaxWidth)
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(
            stringResource(if (draft.alarmId == null) R.string.editor_title_new else R.string.editor_title_edit),
            Modifier.semantics { heading() },
            style = MaterialTheme.typography.headlineMedium,
        )
        ToggleRow(stringResource(R.string.editor_enabled), draft.enabled) { on -> actions.onChange { it.copy(enabled = on) } }
        val time = formatTime(draft.time, tick.style)
        OutlinedButton({ dialog = EditorDialog.TIME }) {
            Text(stringResource(R.string.editor_time, time), style = MaterialTheme.typography.headlineSmall)
        }
        Text(
            stringResource(R.string.editor_zone, isolateLtr(zone.id)),
            style = MaterialTheme.typography.bodySmall,
        )
        RepeatSection(draft, tick.style.locale, actions.onChange) { dialog = EditorDialog.DATE }
        TargetsSection(ui, tick, actions.onChange)
        Stepper(
            title = stringResource(R.string.editor_snooze),
            valueSec = draft.snoozeSec,
            range = MIN_SNOOZE_SEC..MAX_SNOOZE_SEC,
            valueText = durationText(draft.snoozeSec),
        ) { value -> actions.onChange { it.copy(snoozeSec = value) } }
        OutlinedTextField(
            value = draft.label,
            onValueChange = { text -> actions.onChange { it.copy(label = text) } },
            label = { Text(stringResource(R.string.editor_label)) },
            supportingText = { Text(stringResource(R.string.editor_label_hint)) },
            isError = DraftError.LABEL_TOO_LONG in ui.errors,
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Problems(ui)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Button(actions.onSave, enabled = !ui.isSaving) {
                Text(stringResource(if (ui.isSaving) R.string.editor_saving else R.string.editor_save))
            }
            OutlinedButton(actions.onClose, enabled = !ui.isSaving) { Text(stringResource(R.string.editor_cancel)) }
            if (draft.alarmId != null) {
                TextButton(actions.onDelete, enabled = !ui.isSaving) {
                    Text(stringResource(R.string.editor_delete), color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
    when (dialog) {
        EditorDialog.TIME -> TimeDialog(draft.time, tick.style.is24Hour, onDismiss = { dialog = null }) { picked ->
            dialog = null
            actions.onChange { it.copy(time = picked) }
        }

        EditorDialog.DATE -> {
            val today = Instant.ofEpochMilli(tick.nowUtcMs).atZone(zone).toLocalDate()
            DateDialog(draft.oneShotDate, today, tick.style.locale, onDismiss = { dialog = null }) { picked ->
                dialog = null
                actions.onChange { it.copy(oneShotDate = picked) }
            }
        }

        null -> Unit
    }
    when (ui.confirmation) {
        EditorConfirmation.DISCARD ->
            QuestionDialog(R.string.discard_question, R.string.discard_confirm, actions.onDiscard, actions.onKeepEditing)

        EditorConfirmation.DELETE ->
            QuestionDialog(R.string.delete_question, R.string.editor_delete, actions.onDeleteConfirmed, actions.onKeepEditing)

        null -> Unit
    }
}

@Composable
private fun RepeatSection(
    draft: AlarmDraft,
    locale: Locale,
    onChange: ((AlarmDraft) -> AlarmDraft) -> Unit,
    onPickDate: () -> Unit,
) {
    Column {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            RepeatMode.entries.forEach { mode ->
                val label = if (mode == RepeatMode.WEEKLY) R.string.repeat_weekly else R.string.repeat_once
                FilterChip(
                    selected = draft.repeat == mode,
                    onClick = { onChange { it.copy(repeat = mode) } },
                    label = { Text(stringResource(label)) },
                )
            }
        }
        if (draft.repeat == RepeatMode.ONCE) {
            val date = draft.oneShotDate?.let { formatDate(it, locale) } ?: stringResource(R.string.editor_date_none)
            OutlinedButton(onPickDate) { Text(stringResource(R.string.editor_date, date)) }
            return@Column
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            orderedIsoDays(locale).forEach { DayChip(it, it in draft.isoDays, locale, onChange) }
        }
    }
}

@Composable
private fun DayChip(isoDay: Int, selected: Boolean, locale: Locale, onChange: ((AlarmDraft) -> AlarmDraft) -> Unit) {
    val day = DayOfWeek.of(isoDay)
    val fullName = dayName(day, locale, TextStyle.FULL_STANDALONE)
    FilterChip(
        selected = selected,
        onClick = { onChange { it.copy(isoDays = if (isoDay in it.isoDays) it.isoDays - isoDay else it.isoDays + isoDay) } },
        label = {
            Text(
                dayName(day, locale, TextStyle.SHORT_STANDALONE),
                Modifier.clearAndSetSemantics { contentDescription = fullName },
            )
        },
    )
}

@Composable
private fun TargetsSection(ui: ScheduleUi.Editing, tick: ClockTick, onChange: ((AlarmDraft) -> AlarmDraft) -> Unit) {
    val targets = ui.draft.targets
    val stationIds = ui.snapshot.stationIds
    Column {
        Text(
            stringResource(R.string.editor_targets),
            Modifier.semantics { heading() },
            style = MaterialTheme.typography.titleMedium,
        )
        // Stations removed from the group stay visible, so the user can see and clear them.
        (stationIds + (targets.keys - stationIds.toSet())).forEach { deviceId ->
            val delaySec = targets[deviceId]
            val name = stationName(ui.snapshot, deviceId)
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .toggleable(delaySec != null, role = Role.Checkbox) { on ->
                        onChange { if (on) it.copy(targets = it.targets + (deviceId to 0)) else it.copy(targets = it.targets - deviceId, homeOnly = it.homeOnly - deviceId) }
                    },
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Checkbox(delaySec != null, onCheckedChange = null)
                Text(name)
            }
            if (delaySec != null) {
                Stepper(stringResource(R.string.editor_delay, name), delaySec, 0..MAX_DELAY_SEC, delayText(delaySec)) { value ->
                    onChange { it.copy(targets = it.targets + (deviceId to value)) }
                }
                ToggleRow(stringResource(R.string.editor_home_only, name), deviceId in ui.draft.homeOnly) { on ->
                    onChange { it.copy(homeOnly = if (on) it.homeOnly + deviceId else it.homeOnly - deviceId) }
                }
            }
        }
        // The end was set for the alarms of that time. In another zone it may be later than the start of the day.
        val awayUntil = ui.snapshot.awayUntilUtcMs?.takeIf { it > tick.nowUtcMs && ui.draft.homeOnly.isNotEmpty() }
        if (awayUntil != null) Text(stringResource(R.string.away_until, formatMoment(awayUntil, tick.nowUtcMs, tick.style)))
        if (ui.draft.isSilentWhenAway) Text(stringResource(R.string.editor_home_only_all), color = MaterialTheme.colorScheme.error)
    }
}

@Composable
internal fun ToggleRow(text: String, checked: Boolean, onToggle: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(checked, role = Role.Switch, onValueChange = onToggle),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Switch(checked, onCheckedChange = null)
        Text(text)
    }
}

@Composable
private fun Stepper(title: String, valueSec: Int, range: IntRange, valueText: String, onValue: (Int) -> Unit) {
    val less = stringResource(R.string.stepper_less, title)
    val more = stringResource(R.string.stepper_more, title)
    Column {
        Text(title, style = MaterialTheme.typography.bodyMedium)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton({ onValue(stepSeconds(valueSec, up = false, range)) }, enabled = valueSec > range.first) {
                Text("−", Modifier.clearAndSetSemantics { contentDescription = less })
            }
            Text(valueText, Modifier.weight(1f, fill = false).semantics { liveRegion = LiveRegionMode.Polite })
            OutlinedButton({ onValue(stepSeconds(valueSec, up = true, range)) }, enabled = valueSec < range.last) {
                Text("+", Modifier.clearAndSetSemantics { contentDescription = more })
            }
        }
    }
}

@Composable
private fun Problems(ui: ScheduleUi.Editing) {
    val messages = ui.errors.map { it.message() } + listOfNotNull(ui.saveError?.message())
    if (messages.isEmpty()) return
    Column(Modifier.semantics { liveRegion = LiveRegionMode.Assertive }) {
        messages.distinct().forEach { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
    }
}

@Composable
private fun QuestionDialog(@StringRes question: Int, @StringRes confirm: Int, onConfirm: () -> Unit, onKeep: () -> Unit) {
    AlertDialog(
        onDismissRequest = onKeep,
        modifier = Modifier.reportsUserActivity(LocalUserActivity.current),
        text = { Text(stringResource(question)) },
        confirmButton = { TextButton(onConfirm) { Text(stringResource(confirm)) } },
        dismissButton = { TextButton(onKeep) { Text(stringResource(R.string.discard_keep)) } },
    )
}
