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
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.wakemesh.app.R
import dev.wakemesh.app.ui.common.ClockTick
import dev.wakemesh.app.ui.common.formatDate
import dev.wakemesh.app.ui.common.formatMoment
import dev.wakemesh.app.ui.common.formatTime
import dev.wakemesh.app.ui.common.isolateAuto
import dev.wakemesh.app.ui.pairing.LinkedDevice
import dev.wakemesh.app.ui.pairing.deviceName
import dev.wakemesh.runtime.core.PeerContact
import dev.wakemesh.runtime.core.PlanDelivery
import dev.wakemesh.runtime.core.ReadinessIssue
import java.time.LocalDate

internal val ContentMaxWidth = 640.dp

class ListActions(
    val onCreate: () -> Unit,
    val onEdit: (alarmId: String) -> Unit,
    val onSkip: (alarmId: String, date: LocalDate, skipped: Boolean) -> Unit,
    val onFix: (ReadinessIssue) -> Unit,
    val onDevices: () -> Unit,
    val onUnlockEditing: () -> Unit,
    val onClose: () -> Unit,
    val onRemovalSeen: () -> Unit = {},
    /** The date of the return, or null when the owner is at home. */
    val onAway: (returnDate: LocalDate?) -> Unit = {},
)

@Composable
fun AlarmListScreen(ui: ScheduleUi.Alarms, tick: ClockTick, actions: ListActions, modifier: Modifier = Modifier) {
    val snapshot = ui.snapshot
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
                if (snapshot.canEdit) Button(actions.onCreate) { Text(stringResource(R.string.schedule_add)) }
                OutlinedButton(actions.onDevices) { Text(stringResource(R.string.devices_title)) }
                OutlinedButton(actions.onClose) { Text(stringResource(R.string.schedule_close)) }
            }
        }
        if (snapshot.wasRemoved) item { RemovedCard(ui.isBusy, actions.onRemovalSeen) }
        item { PresenceCard(ui, tick, actions.onAway) }
        if (!snapshot.canEdit) item { StationCard(actions.onUnlockEditing) }
        items(snapshot.issues.sorted()) { IssueCard(it, actions.onFix) }
        items(snapshot.devices.filter { it.isLeaving }) { LeavingCard(it) }
        // Only the phone sends plans.
        if (!snapshot.isStation) items(snapshot.others.filter { it.contact?.plans != PlanDelivery.CONFIRMED }) { PlanCard(it) }
        ui.error?.let { error ->
            item {
                Text(
                    stringResource(error.message()),
                    Modifier.semantics { liveRegion = LiveRegionMode.Assertive },
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
        if (snapshot.alarms.isEmpty()) item { Text(stringResource(R.string.schedule_empty)) }
        items(snapshot.alarms, key = { it.draft.alarmId.orEmpty() }) { AlarmCard(it, ui, tick, actions) }
    }
}

/** Otherwise the alarms of the phone would just be gone from the list. */
@Composable
private fun RemovedCard(isBusy: Boolean, onSeen: () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.removed_notice), color = MaterialTheme.colorScheme.error)
            OutlinedButton(onSeen, enabled = !isBusy) { Text(stringResource(R.string.removed_seen)) }
        }
    }
}

/** Looking needs one confirmation, changing the alarms of a station one more. */
@Composable
private fun StationCard(onUnlockEditing: () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.schedule_station))
            OutlinedButton(onUnlockEditing) { Text(stringResource(R.string.pair_unlock)) }
        }
    }
}

/** The alarm may fail for this reason. The button opens the system page; nothing is granted here. */
@Composable
private fun IssueCard(issue: ReadinessIssue, onFix: (ReadinessIssue) -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(issue.message()), color = MaterialTheme.colorScheme.error)
            if (issue != ReadinessIssue.STORAGE_FAILED) {
                OutlinedButton({ onFix(issue) }) { Text(stringResource(R.string.issue_open_settings)) }
            }
        }
    }
}

/** A removed station keeps its old plan until it connects. */
@Composable
private fun LeavingCard(device: LinkedDevice) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp).semantics(mergeDescendants = true) {}) {
            Text(deviceName(device), style = MaterialTheme.typography.titleSmall)
            Text(stringResource(R.string.linked_leaving), color = MaterialTheme.colorScheme.error)
        }
    }
}

/** Also about alarms that are off, moved to another device or deleted: they have no line of their own. */
@Composable
private fun PlanCard(device: LinkedDevice) {
    val isWaiting = device.contact?.plans == PlanDelivery.WAITING
    Card(Modifier.fillMaxWidth()) {
        Text(
            stringResource(if (isWaiting) R.string.plan_waiting else R.string.plan_unknown, deviceName(device)),
            Modifier.padding(16.dp),
            color = if (isWaiting) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun AlarmCard(item: AlarmItem, ui: ScheduleUi.Alarms, tick: ClockTick, actions: ListActions) {
    val snapshot = ui.snapshot
    val draft = item.draft
    val canChange = snapshot.canEdit && item.canChange
    val editLabel = stringResource(R.string.schedule_edit)
    Card(Modifier.fillMaxWidth()) {
        Column(
            Modifier
                .fillMaxWidth()
                .clickable(enabled = canChange, onClickLabel = editLabel, role = Role.Button) { draft.alarmId?.let(actions.onEdit) }
                .padding(16.dp),
        ) {
            Text(formatTime(draft.time, tick.style), style = MaterialTheme.typography.displaySmall)
            Text(repeatText(draft, tick.style.locale))
            if (draft.label.isNotBlank()) Text(isolateAuto(draft.label))
            if (!draft.enabled) Text(stringResource(R.string.alarm_disabled), color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (draft.enabled) Text(nextRingText(item, tick))
            if (!item.canChange) Text(stringResource(R.string.alarm_of_phone), color = MaterialTheme.colorScheme.onSurfaceVariant)
            // The buttons that name these dates are not shown there.
            if (!canChange) item.skippedDates.forEach { Text(stringResource(R.string.alarm_skipped, formatDate(it, tick.style.locale))) }
        }
        if (canChange) SkipButtons(item, tick, ui.isBusy, actions.onSkip)
        // An alarm that is off has no timers, so there is nothing to report about them.
        val shownTargets = if (draft.enabled && item.nextUtcMs != null) draft.targets else emptyMap()
        if (shownTargets.isNotEmpty() && shownTargets.keys.all { id -> item.status.any { it.deviceId == id && it.isSilent } }) {
            Text(
                stringResource(R.string.away_rings_nowhere),
                Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                color = MaterialTheme.colorScheme.error,
            )
        }
        shownTargets.forEach { (deviceId, delaySec) ->
            HorizontalDivider()
            StationStatusRow(
                name = stationName(snapshot, deviceId),
                isSelf = deviceId == snapshot.selfId,
                contact = snapshot.others.find { it.deviceId == deviceId }?.contact,
                delaySec = delaySec,
                status = item.status.find { it.deviceId == deviceId },
                tick = tick,
            )
        }
    }
}

@Composable
internal fun stationName(snapshot: ScheduleSnapshot, deviceId: String): String = when (deviceId) {
    snapshot.selfId -> stringResource(R.string.station_self)
    else -> snapshot.others.find { it.deviceId == deviceId }?.let { deviceName(it) } ?: stringResource(R.string.station_removed)
}

@Composable
private fun nextRingText(item: AlarmItem, tick: ClockTick): String =
    item.nextUtcMs?.let { stringResource(R.string.alarm_next, formatMoment(it, tick.nowUtcMs, tick.style)) }
        ?: stringResource(R.string.alarm_no_next)

/** A one-shot has only one date, so it is switched off or deleted instead of being skipped. */
@Composable
private fun SkipButtons(
    item: AlarmItem,
    tick: ClockTick,
    isBusy: Boolean,
    onSkip: (alarmId: String, date: LocalDate, skipped: Boolean) -> Unit,
) {
    val alarmId = item.draft.alarmId ?: return
    val next = item.nextDate?.takeIf { item.draft.enabled && item.draft.repeat == RepeatMode.WEEKLY }
    if (next == null && item.skippedDates.isEmpty()) return
    FlowRow(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        if (next != null) {
            TextButton({ onSkip(alarmId, next, true) }, enabled = !isBusy) {
                Text(stringResource(R.string.alarm_skip, formatDate(next, tick.style.locale)))
            }
        }
        item.skippedDates.forEach { date ->
            TextButton({ onSkip(alarmId, date, false) }, enabled = !isBusy) {
                Text(stringResource(R.string.alarm_unskip, formatDate(date, tick.style.locale)))
            }
        }
    }
}

/** Installed, last contact and risk are separate lines. A missing status shows as unknown, not as an error. */
@Composable
private fun StationStatusRow(
    name: String,
    isSelf: Boolean,
    contact: PeerContact?,
    delaySec: Int,
    status: StationStatus?,
    tick: ClockTick,
) {
    val armed = status?.armed ?: ArmedState.UNKNOWN
    val risk = status?.risk ?: RiskState.UNKNOWN
    val lastContact = when {
        contact?.isConnected == true -> stringResource(R.string.contact_now)
        else -> contact?.lastUtcMs?.let { formatMoment(it, tick.nowUtcMs, tick.style) } ?: stringResource(R.string.contact_unknown)
    }
    Column(
        Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}.padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Text("$name · ${delayText(delaySec)}", style = MaterialTheme.typography.titleSmall)
        if (status?.isSilent == true) Text(stringResource(R.string.away_silent), style = MaterialTheme.typography.bodyMedium)
        StatusLine(R.string.status_armed, stringResource(armed.message()), armedColor(armed))
        if (!isSelf) StatusLine(R.string.status_contact, lastContact, MaterialTheme.colorScheme.onSurface)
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
