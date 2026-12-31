package dev.wakemesh.app.ui.schedule

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.wakemesh.app.R
import dev.wakemesh.app.ui.common.ClockTick
import dev.wakemesh.app.ui.common.formatMoment
import dev.wakemesh.app.ui.common.formatTime
import dev.wakemesh.app.ui.common.isolateAuto

internal val ContentMaxWidth = 640.dp

@Composable
fun AlarmListScreen(
    snapshot: ScheduleSnapshot,
    tick: ClockTick,
    onCreate: () -> Unit,
    onEdit: (alarmId: String) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    LazyColumn(
        modifier = modifier.widthIn(max = ContentMaxWidth).fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Text(
                stringResource(R.string.schedule_title),
                Modifier.semantics { heading() },
                style = MaterialTheme.typography.headlineMedium,
            )
        }
        item {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(onCreate) { Text(stringResource(R.string.schedule_add)) }
                OutlinedButton(onClose) { Text(stringResource(R.string.schedule_close)) }
            }
        }
        if (snapshot.alarms.isEmpty()) item { Text(stringResource(R.string.schedule_empty)) }
        items(snapshot.alarms) { AlarmCard(it, snapshot, tick, onEdit) }
    }
}

@Composable
private fun AlarmCard(item: AlarmItem, snapshot: ScheduleSnapshot, tick: ClockTick, onEdit: (String) -> Unit) {
    val draft = item.draft
    val editLabel = stringResource(R.string.schedule_edit)
    Card(Modifier.fillMaxWidth()) {
        Column(
            Modifier
                .fillMaxWidth()
                .clickable(onClickLabel = editLabel, role = Role.Button) { draft.alarmId?.let(onEdit) }
                .padding(16.dp),
        ) {
            Text(formatTime(draft.time, tick.style), style = MaterialTheme.typography.displaySmall)
            Text(repeatText(draft, tick.style.locale))
            if (draft.label.isNotBlank()) Text(isolateAuto(draft.label))
            if (!draft.enabled) Text(stringResource(R.string.alarm_disabled), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        draft.targets.forEach { (deviceId, delaySec) ->
            HorizontalDivider()
            StationStatusRow(
                name = stationName(snapshot.stations, deviceId),
                delaySec = delaySec,
                status = item.status.find { it.deviceId == deviceId },
                tick = tick,
            )
        }
    }
}

@Composable
internal fun stationName(stations: List<Station>, deviceId: String): String =
    stations.find { it.deviceId == deviceId }?.let { isolateAuto(it.name) } ?: stringResource(R.string.station_removed)

/** Installed, last contact and risk are separate lines. A missing status shows as unknown, not as an error. */
@Composable
private fun StationStatusRow(name: String, delaySec: Int, status: StationStatus?, tick: ClockTick) {
    val armed = status?.armed ?: ArmedState.UNKNOWN
    val risk = status?.risk ?: RiskState.UNKNOWN
    val contact = status?.lastContactUtcMs?.let { formatMoment(it, tick.nowUtcMs, tick.style) }
        ?: stringResource(R.string.contact_unknown)
    Column(
        Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}.padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Text("$name · ${delayText(delaySec)}", style = MaterialTheme.typography.titleSmall)
        StatusLine(R.string.status_armed, stringResource(armed.message()), armedColor(armed))
        StatusLine(R.string.status_contact, contact, MaterialTheme.colorScheme.onSurface)
        StatusLine(R.string.status_risk, stringResource(risk.message()), riskColor(risk))
    }
}

@Composable
private fun StatusLine(title: Int, value: String, color: Color) {
    Text(stringResource(title, value), color = color, style = MaterialTheme.typography.bodyMedium)
}

@Composable
private fun armedColor(state: ArmedState): Color = when (state) {
    ArmedState.ARMED -> MaterialTheme.colorScheme.onSurface
    ArmedState.UNKNOWN -> MaterialTheme.colorScheme.onSurfaceVariant
    ArmedState.OLDER_REVISION, ArmedState.FAILED -> MaterialTheme.colorScheme.error
}

@Composable
private fun riskColor(state: RiskState): Color = when (state) {
    RiskState.NONE -> MaterialTheme.colorScheme.onSurface
    RiskState.UNKNOWN -> MaterialTheme.colorScheme.onSurfaceVariant
    RiskState.MAY_NOT_RING, RiskState.MAY_RING_EXTRA -> MaterialTheme.colorScheme.error
}
