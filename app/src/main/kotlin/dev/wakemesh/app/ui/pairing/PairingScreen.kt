package dev.wakemesh.app.ui.pairing

import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.keepScreenOn
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.wakemesh.app.R
import dev.wakemesh.app.ui.common.isolateAuto
import dev.wakemesh.app.ui.common.isolateLtr
import dev.wakemesh.app.ui.schedule.ContentMaxWidth
import dev.wakemesh.app.ui.schedule.ToggleRow
import dev.wakemesh.runtime.core.CloudUse
import dev.wakemesh.runtime.pairing.PairingProblem
import kotlinx.coroutines.delay

private val ScreenPadding = 16.dp
private const val DIGITS_TOGETHER = 4
private const val MAX_PORT = 65_535
private const val SECOND_MS = 1_000L

/** What the owner has typed on the phone. In memory only. */
class PairingForm {
    var address by mutableStateOf("")
    var port by mutableStateOf("")
    var role by mutableStateOf(StationRole.BEDROOM)
    var canControlRing by mutableStateOf(true)

    /** Typed for a linked device that was not found by itself. */
    var linkedAddress by mutableStateOf("")

    /** The camera is on. */
    var isScanning by mutableStateOf(false)
    var isCameraRefused by mutableStateOf(false)

    /** Null until the text can be a port. */
    val portNumber: Int? get() = port.trim().toIntOrNull()?.takeIf { it in 1..MAX_PORT }
    val isComplete: Boolean get() = address.isNotBlank() && portNumber != null
}

class PairingActions(
    /** Typing. The soft keyboard does not count as an activity of the user by itself. */
    val onInput: () -> Unit,
    /** With a QR code or, without it, with an address. */
    val onInvite: (withCode: Boolean) -> Unit,
    /** Asks for the camera first. */
    val onScan: () -> Unit,
    val onScanned: (code: String) -> Unit,
    val onJoin: () -> Unit,
    val onConfirm: () -> Unit,
    val onDecline: () -> Unit,
    /** Takes a station out of the group, after a question. */
    val onRemove: (deviceId: String) -> Unit,
    /** No longer waits for a removed station, after a question. */
    val onForget: (deviceId: String) -> Unit,
    /** Replaces the signing key of this phone, after a question. */
    val onReplaceKey: () -> Unit,
    /** Turns the connection through the internet on or off, after a question. */
    val onUseCloud: (isOn: Boolean) -> Unit,
    /** Connects to a device that was not found by itself. */
    val onConnect: (deviceId: String, address: String) -> Unit,
    /** Ends the attempt or closes its result. */
    val onCancel: () -> Unit,
    /** Settings of the application, for a refused permission. */
    val onSettings: () -> Unit,
    /** Shows the diary of this device. */
    val onDiary: () -> Unit,
    /** Asks for the person again. */
    val onUnlock: () -> Unit,
    val onClose: () -> Unit,
)

@Composable
fun PairingScreen(
    ui: PairingUi,
    form: PairingForm,
    actions: PairingActions,
    devices: List<LinkedDevice> = emptyList(),
    /** An alarm of this device may fail: who removes a station must not rely on it. */
    mayNotRing: Boolean = false,
    cloud: CloudUse = CloudUse.UNAVAILABLE,
) {
    val isScanning = ui == PairingUi.Idle && form.isScanning
    BackHandler {
        when {
            isScanning -> form.isScanning = false
            ui == PairingUi.Idle -> actions.onClose()
            // The answer comes within seconds and must be seen.
            ui == PairingUi.Removing || ui == PairingUi.ReplacingKey || ui == PairingUi.SwitchingCloud -> Unit
            else -> actions.onCancel()
        }
    }
    // The owner looks from one device to the other and touches nothing. Every such state ends by itself in time.
    val isWatched = isScanning || ui == PairingUi.Preparing || ui is PairingUi.Inviting || ui is PairingUi.Comparing
    Surface(Modifier.fillMaxSize().then(if (isWatched) Modifier.keepScreenOn() else Modifier)) {
        BoxWithConstraints(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.TopCenter) {
            val codeSize = maxHeight - ScreenPadding * 2
            Column(
                Modifier.widthIn(max = ContentMaxWidth).fillMaxSize().verticalScroll(rememberScrollState()).padding(ScreenPadding),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Text(
                    stringResource(R.string.devices_title),
                    Modifier.semantics { heading() },
                    style = MaterialTheme.typography.headlineMedium,
                )
                when (ui) {
                    PairingUi.Idle -> if (isScanning) {
                        Scanner(actions.onScanned, onKeepOpen = actions.onInput, onStop = { form.isScanning = false })
                    } else {
                        if (mayNotRing && devices.isNotEmpty()) Warning(R.string.linked_may_not_ring)
                        DeviceList(devices, form, actions, cloud)
                        Start(form, actions)
                    }
                    PairingUi.Preparing -> {
                        CircularProgressIndicator()
                        Said(stringResource(R.string.pair_preparing))
                        OutlinedButton(actions.onCancel) { Text(stringResource(R.string.editor_cancel)) }
                    }
                    PairingUi.Removing -> Progress(R.string.linked_removing)
                    PairingUi.NotRemoved -> Result(R.string.linked_not_removed, actions.onCancel)
                    PairingUi.ReplacingKey -> Progress(R.string.key_replacing)
                    PairingUi.KeyReplaced -> Result(R.string.key_replaced, actions.onCancel)
                    PairingUi.KeyNotReplaced -> Result(R.string.key_not_replaced, actions.onCancel)
                    PairingUi.SwitchingCloud -> Progress(R.string.cloud_switching)
                    PairingUi.CloudNotSwitched -> Result(R.string.cloud_not_switched, actions.onCancel)
                    is PairingUi.Inviting -> Invitation(ui, codeSize, actions.onCancel)
                    is PairingUi.Comparing -> Comparison(ui, actions)
                    PairingUi.Done -> {
                        Said(stringResource(R.string.pair_done))
                        Text(stringResource(R.string.pair_done_next))
                        Button(actions.onCancel) { Text(stringResource(R.string.dialog_ok)) }
                    }
                    is PairingUi.Failed -> Failure(ui.problem, actions)
                    PairingUi.Refused -> {
                        Said(stringResource(R.string.pair_refused))
                        Button(actions.onUnlock) { Text(stringResource(R.string.pair_unlock)) }
                    }
                }
            }
        }
    }
}

/** Nothing can be cancelled: the answer comes within seconds. */
@Composable
private fun Progress(@StringRes text: Int) {
    CircularProgressIndicator()
    Said(stringResource(text))
}

@Composable
private fun Result(@StringRes text: Int, onClose: () -> Unit) {
    Said(stringResource(text))
    Button(onClose) { Text(stringResource(R.string.dialog_ok)) }
}

@Composable
private fun Start(form: PairingForm, actions: PairingActions) {
    Section(R.string.pair_station_title) {
        Text(stringResource(R.string.pair_station_text))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Button({ actions.onInvite(true) }) { Text(stringResource(R.string.pair_code_button)) }
            OutlinedButton({ actions.onInvite(false) }) { Text(stringResource(R.string.pair_station_button)) }
        }
    }
    Section(R.string.pair_phone_title) {
        Text(stringResource(R.string.pair_phone_text))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            StationRole.entries.forEach { role ->
                FilterChip(form.role == role, { form.role = role }, { Text(stringResource(role.title())) })
            }
        }
        ToggleRow(stringResource(R.string.pair_control), form.canControlRing) { form.canControlRing = it }
        if (form.isCameraRefused) {
            Said(stringResource(R.string.pair_camera_refused))
            OutlinedButton(actions.onSettings) { Text(stringResource(R.string.issue_open_settings)) }
        }
        Button(actions.onScan) { Text(stringResource(R.string.pair_scan_button)) }
        HorizontalDivider()
        Text(stringResource(R.string.pair_address_text))
        OutlinedTextField(
            value = form.address,
            onValueChange = {
                form.address = it
                actions.onInput()
            },
            label = { Text(stringResource(R.string.pair_address)) },
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next),
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = form.port,
            onValueChange = {
                form.port = it
                actions.onInput()
            },
            label = { Text(stringResource(R.string.pair_port)) },
            isError = form.port.isNotBlank() && form.portNumber == null,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
            // The keyboard may cover the button.
            keyboardActions = KeyboardActions(onDone = { if (form.isComplete) actions.onJoin() else defaultKeyboardAction(ImeAction.Done) }),
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedButton(actions.onJoin, enabled = form.isComplete) { Text(stringResource(R.string.pair_phone_button)) }
    }
    Section(R.string.diary_title) {
        Text(stringResource(R.string.diary_text))
        OutlinedButton(actions.onDiary) { Text(stringResource(R.string.diary_open)) }
    }
    OutlinedButton(actions.onClose) { Text(stringResource(R.string.pair_back)) }
}

@Composable
internal fun Section(@StringRes title: Int, content: @Composable ColumnScope.() -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(title), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
            content()
        }
    }
}

@Composable
private fun Invitation(ui: PairingUi.Inviting, codeSize: Dp, onCancel: () -> Unit) {
    if (ui.code != null) {
        Said(stringResource(R.string.pair_invite_code_text))
        QrImage(ui.code, codeSize)
    } else {
        Said(stringResource(R.string.pair_invite_text))
        Text(stringResource(R.string.pair_invite_address, isolateLtr(ui.address)), style = MaterialTheme.typography.headlineSmall)
        // Not a number of the language: it is typed digit by digit.
        Text(stringResource(R.string.pair_invite_port, isolateLtr(ui.port.toString())), style = MaterialTheme.typography.headlineSmall)
    }
    var nowMs by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(ui.deadlineMs) {
        while (true) {
            nowMs = SystemClock.elapsedRealtime()
            delay(SECOND_MS)
        }
    }
    Text(stringResource(R.string.pair_invite_left, isolateLtr(minutesAndSeconds(ui.deadlineMs - nowMs))))
    OutlinedButton(onCancel) { Text(stringResource(R.string.editor_cancel)) }
}

internal fun minutesAndSeconds(leftMs: Long): String {
    val seconds = (leftMs.coerceAtLeast(0) + SECOND_MS - 1) / SECOND_MS
    return "${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}"
}

@Composable
private fun Comparison(ui: PairingUi.Comparing, actions: PairingActions) {
    Said(stringResource(R.string.pair_compare_text))
    when (val check = ui.check) {
        is Check.Code -> KeyText(R.string.pair_compare_code, listOf(check.digits.chunked(4).joinToString(" ")))
        is Check.Keys -> {
            KeyText(R.string.pair_compare_station, lines(check.station))
            KeyText(R.string.pair_compare_phone, lines(check.phone))
        }
    }
    if (ui.model != null) Text(stringResource(R.string.pair_model, isolateAuto(ui.model)))
    Text(stringResource(R.string.pair_role, stringResource(ui.role?.title() ?: R.string.pair_role_unknown)))
    Text(stringResource(if (ui.canControlRing) R.string.pair_control_on else R.string.pair_control_off))
    if (ui.replacesMember) Warning(R.string.pair_replaces)
    if (ui.leavesGroup) Warning(R.string.pair_leaves)
    if (ui.isConfirmed) {
        Said(stringResource(R.string.pair_waiting))
        OutlinedButton(actions.onCancel) { Text(stringResource(R.string.editor_cancel)) }
        return
    }
    if (ui.model == null) Text(stringResource(R.string.pair_station_warning))
    FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Button(actions.onConfirm) { Text(stringResource(R.string.pair_same)) }
        OutlinedButton(actions.onDecline) { Text(stringResource(R.string.pair_different)) }
    }
}

/** One group a line fits the narrowest screen with the largest font. */
private fun lines(groups: List<String>) = groups.map { it.chunked(DIGITS_TOGETHER).joinToString(" ") }

/** The same lines on both devices, whatever the language and the width are. */
@Composable
private fun KeyText(@StringRes title: Int, lines: List<String>) {
    Column {
        Text(stringResource(title), style = MaterialTheme.typography.titleSmall)
        lines.forEach { Text(isolateLtr(it), style = MaterialTheme.typography.titleLarge, fontFamily = FontFamily.Monospace) }
    }
}

@Composable
private fun Warning(@StringRes text: Int) = Text(stringResource(text), color = MaterialTheme.colorScheme.error)

/** The screen changes by itself, so a screen reader has to hear it. */
@Composable
internal fun Said(text: String) =
    Text(text, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodyLarge)

@Composable
private fun Failure(problem: PairingProblem, actions: PairingActions) {
    Text(
        stringResource(problem.message()),
        Modifier.semantics { liveRegion = LiveRegionMode.Assertive },
        color = MaterialTheme.colorScheme.error,
    )
    FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Button(actions.onCancel) { Text(stringResource(R.string.auth_retry)) }
        if (problem == PairingProblem.NO_PERMISSION) {
            OutlinedButton(actions.onSettings) { Text(stringResource(R.string.issue_open_settings)) }
        }
    }
}

@StringRes
internal fun StationRole.title(): Int = when (this) {
    StationRole.BEDROOM -> R.string.pair_role_bedroom
    StationRole.OFFICE -> R.string.pair_role_office
}

@StringRes
private fun PairingProblem.message(): Int = when (this) {
    PairingProblem.NO_PERMISSION -> R.string.pair_error_permission
    PairingProblem.NO_NETWORK -> R.string.pair_error_network
    PairingProblem.BAD_CODE -> R.string.pair_error_address
    PairingProblem.NOT_OWNER -> R.string.pair_error_not_owner
    PairingProblem.OWNS_GROUP -> R.string.pair_error_owns_group
    PairingProblem.STORAGE -> R.string.pair_error_storage
    PairingProblem.CONNECTION -> R.string.pair_error_connection
    PairingProblem.ALREADY_USED -> R.string.pair_error_used
    PairingProblem.EXPIRED -> R.string.pair_error_expired
    PairingProblem.DECLINED -> R.string.pair_error_declined
    PairingProblem.INCOMPATIBLE -> R.string.pair_error_incompatible
}
