package dev.wakemesh.app.ui.schedule

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DatePickerState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.SelectableDates
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimeInput
import androidx.compose.material3.TimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.wakemesh.app.R
import dev.wakemesh.app.ui.common.LocalUserActivity
import dev.wakemesh.app.ui.common.reportsUserActivity
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneOffset
import java.util.Locale

// The states use remember, not rememberSaveable: a private draft must not reach saved instance state.

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TimeDialog(initial: LocalTime, is24Hour: Boolean, onDismiss: () -> Unit, onPick: (LocalTime) -> Unit) {
    val state = remember { TimePickerState(initial.hour, initial.minute, is24Hour) }
    val onActivity = LocalUserActivity.current
    // Typing on the screen keyboard is neither a touch nor a key event of this window.
    LaunchedEffect(state.hour, state.minute) { onActivity() }
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.reportsUserActivity(onActivity),
        text = { TimeInput(state, Modifier.verticalScroll(rememberScrollState())) },
        confirmButton = {
            TextButton({ onPick(LocalTime.of(state.hour, state.minute)) }) { Text(stringResource(R.string.dialog_ok)) }
        },
        dismissButton = { TextButton(onDismiss) { Text(stringResource(R.string.editor_cancel)) } },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DateDialog(
    initial: LocalDate?,
    /** Earlier dates cannot be chosen. */
    first: LocalDate,
    locale: Locale,
    onDismiss: () -> Unit,
    /** What the date is for, when the screen behind does not tell it. */
    question: String? = null,
    onPick: (LocalDate) -> Unit,
) {
    val state = remember {
        DatePickerState(
            locale = locale,
            initialSelectedDateMillis = initial?.toUtcMillis(),
            initialDisplayedMonthMillis = (initial ?: first).toUtcMillis(),
            yearRange = minOf(first.year, initial?.year ?: first.year)..first.year + 1,
            selectableDates = object : SelectableDates {
                override fun isSelectableDate(utcTimeMillis: Long) = utcTimeMillis >= first.toUtcMillis()
            },
        )
    }
    val picked = state.selectedDateMillis
    DatePickerDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.reportsUserActivity(LocalUserActivity.current),
        confirmButton = {
            TextButton({ picked?.let { onPick(it.toUtcDate()) } }, enabled = picked != null) {
                Text(stringResource(R.string.dialog_ok))
            }
        },
        dismissButton = { TextButton(onDismiss) { Text(stringResource(R.string.editor_cancel)) } },
    ) {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            question?.let { Text(it, Modifier.padding(start = 24.dp, end = 24.dp, top = 24.dp)) }
            DatePicker(state)
        }
    }
}

private fun LocalDate.toUtcMillis(): Long = atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()

private fun Long.toUtcDate(): LocalDate = Instant.ofEpochMilli(this).atZone(ZoneOffset.UTC).toLocalDate()
