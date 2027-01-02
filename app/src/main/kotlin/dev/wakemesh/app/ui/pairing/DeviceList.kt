package dev.wakemesh.app.ui.pairing

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.wakemesh.app.R
import dev.wakemesh.app.ui.common.isolateLtr
import dev.wakemesh.app.ui.common.reportsUserActivity
import dev.wakemesh.runtime.core.CloudUse
import dev.wakemesh.runtime.pairing.isDeviceAddress

/** The group of this device. Only the phone changes it. */
@Composable
internal fun DeviceList(devices: List<LinkedDevice>, form: PairingForm, actions: PairingActions, cloud: CloudUse) {
    if (devices.isEmpty()) return
    // A phone whose last station is leaving is not in the list itself.
    val isOwner = devices.none { it.isSelf && !it.isOwner }
    var asked by rememberSaveable { mutableStateOf<String?>(null) }
    var forgotten by rememberSaveable { mutableStateOf<String?>(null) }
    var searched by rememberSaveable { mutableStateOf<String?>(null) }
    Section(R.string.linked_title) {
        devices.forEachIndexed { index, device ->
            if (index > 0) HorizontalDivider()
            DeviceRow(
                device,
                onRemove = { asked = device.deviceId }.takeIf { isOwner && !device.isOwner && !device.isLeaving },
                onForget = { forgotten = device.deviceId }.takeIf { isOwner && device.isLeaving },
                onAddress = {
                    form.linkedAddress = device.address.orEmpty()
                    searched = device.deviceId
                }.takeIf { device.mayBeSearched },
            )
        }
        if (!isOwner) Text(stringResource(R.string.linked_only_phone))
    }
    // Without the group in force, as with a last station that is leaving, there is nothing to turn on.
    if (cloud != CloudUse.UNAVAILABLE && devices.any { it.isSelf }) CloudSection(isOn = cloud == CloudUse.ON, isOwner, actions)
    if (isOwner) KeySection(isAwaited = devices.any { it.awaitsKey }, actions)
    // The device may have left the list while the question was open.
    devices.find { it.deviceId == asked && !it.isLeaving }?.let { device ->
        QuestionDialog(
            title = stringResource(R.string.linked_remove_question, deviceName(device)),
            text = R.string.linked_remove_text,
            confirm = R.string.linked_remove,
            onInput = actions.onInput,
            onConfirm = {
                asked = null
                actions.onRemove(device.deviceId)
            },
            onKeep = { asked = null },
        )
    }
    devices.find { it.deviceId == forgotten && it.isLeaving }?.let { device ->
        QuestionDialog(
            title = stringResource(R.string.linked_forget_question, deviceName(device)),
            text = R.string.linked_forget_text,
            confirm = R.string.linked_forget,
            onInput = actions.onInput,
            onConfirm = {
                forgotten = null
                actions.onForget(device.deviceId)
            },
            onKeep = { forgotten = null },
        )
    }
    // It may also connect by itself. The question must not come back when that connection ends.
    val target = devices.find { it.deviceId == searched && it.mayBeSearched }
    LaunchedEffect(target == null) { if (target == null) searched = null }
    target?.let { device ->
        AddressDialog(
            device,
            form,
            onInput = actions.onInput,
            onConnect = { address ->
                searched = null
                actions.onConnect(device.deviceId, address)
            },
            onClose = { searched = null },
        )
    }
}

private val LinkedDevice.mayBeSearched: Boolean get() = !isSelf && contact?.isConnected != true

@Composable
private fun DeviceRow(device: LinkedDevice, onRemove: (() -> Unit)?, onForget: (() -> Unit)?, onAddress: (() -> Unit)?) {
    val name = deviceName(device)
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Column(Modifier.semantics(mergeDescendants = true) {}) {
            Text(name, style = MaterialTheme.typography.titleSmall)
            if (device.isSelf) Text(stringResource(R.string.station_self))
            if (!device.isOwner && !device.isLeaving) {
                Text(stringResource(if (device.canControlRing) R.string.linked_control_on else R.string.linked_control_off))
            }
            if (device.isLeaving) Text(stringResource(R.string.linked_leaving), color = MaterialTheme.colorScheme.error)
            if (device.awaitsKey) Text(stringResource(R.string.linked_awaits_key), color = MaterialTheme.colorScheme.error)
            if (device.contact?.hasOtherGroup == true) {
                Text(stringResource(R.string.linked_other_group), color = MaterialTheme.colorScheme.error)
            }
            if (device.contact != null) {
                Text(stringResource(if (device.contact.isConnected) R.string.linked_connected else R.string.linked_not_connected))
            }
            if (device.address != null) Text(stringResource(R.string.linked_address, isolateLtr(device.address)))
        }
        if (onAddress != null) {
            val description = stringResource(R.string.linked_enter_address_description, name)
            OutlinedButton(onAddress, Modifier.semantics { contentDescription = description }) {
                Text(stringResource(R.string.linked_enter_address))
            }
        }
        if (onRemove != null) {
            val description = stringResource(R.string.linked_remove_description, name)
            OutlinedButton(onRemove, Modifier.semantics { contentDescription = description }) {
                Text(stringResource(R.string.linked_remove))
            }
        }
        if (onForget != null) {
            val description = stringResource(R.string.linked_forget_description, name)
            OutlinedButton(onForget, Modifier.semantics { contentDescription = description }) {
                Text(stringResource(R.string.linked_forget))
            }
        }
    }
}

/** The stations follow only what this key has signed. The next replacement waits until all of them know the last one. */
@Composable
private fun KeySection(isAwaited: Boolean, actions: PairingActions) {
    var isAsked by rememberSaveable { mutableStateOf(false) }
    Section(R.string.key_title) {
        Text(stringResource(if (isAwaited) R.string.key_awaited else R.string.key_text))
        if (!isAwaited) OutlinedButton({ isAsked = true }) { Text(stringResource(R.string.key_replace)) }
    }
    if (isAsked && !isAwaited) {
        QuestionDialog(
            title = stringResource(R.string.key_question),
            text = R.string.key_warning,
            confirm = R.string.key_replace,
            onInput = actions.onInput,
            onConfirm = {
                isAsked = false
                actions.onReplaceKey()
            },
            onKeep = { isAsked = false },
        )
    }
}

/** The relay sees when and from where the devices write, so the owner has to agree first. */
@Composable
private fun CloudSection(isOn: Boolean, isOwner: Boolean, actions: PairingActions) {
    // What was asked, so that the question closes when another answer has changed the state.
    var asked by rememberSaveable { mutableStateOf<Boolean?>(null) }
    Section(R.string.cloud_title) {
        Text(stringResource(if (isOn) R.string.cloud_on else R.string.cloud_off))
        if (isOwner) {
            OutlinedButton({ asked = !isOn }) { Text(stringResource(if (isOn) R.string.cloud_turn_off else R.string.cloud_turn_on)) }
        } else {
            Text(stringResource(R.string.cloud_only_phone))
        }
    }
    val wanted = asked ?: return
    if (!isOwner || wanted == isOn) return
    QuestionDialog(
        title = stringResource(if (wanted) R.string.cloud_on_question else R.string.cloud_off_question),
        text = if (wanted) R.string.cloud_consent else R.string.cloud_off_text,
        confirm = if (wanted) R.string.cloud_agree else R.string.cloud_turn_off,
        onInput = actions.onInput,
        onConfirm = {
            asked = null
            actions.onUseCloud(wanted)
        },
        onKeep = { asked = null },
    )
}

/** For a network that does not let the devices find each other. */
@Composable
private fun AddressDialog(
    device: LinkedDevice,
    form: PairingForm,
    onInput: () -> Unit,
    onConnect: (String) -> Unit,
    onClose: () -> Unit,
) {
    val address = form.linkedAddress.trim()
    val isComplete = isDeviceAddress(address)
    AlertDialog(
        onDismissRequest = onClose,
        modifier = Modifier.reportsUserActivity(onInput),
        title = { Text(stringResource(R.string.linked_address_title, deviceName(device))) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.linked_address_text))
                OutlinedTextField(
                    value = form.linkedAddress,
                    onValueChange = {
                        form.linkedAddress = it
                        onInput()
                    },
                    label = { Text(stringResource(R.string.pair_address)) },
                    keyboardOptions = KeyboardOptions(
                        autoCorrectEnabled = false, keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done,
                    ),
                    keyboardActions = KeyboardActions(onDone = { if (isComplete) onConnect(address) }),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton({ onConnect(address) }, enabled = isComplete) { Text(stringResource(R.string.linked_connect)) }
        },
        dismissButton = { TextButton(onClose) { Text(stringResource(R.string.editor_cancel)) } },
    )
}

/** The place and the code of the device. */
@Composable
internal fun deviceName(device: LinkedDevice): String {
    @StringRes val place = when {
        device.isOwner -> R.string.linked_phone
        else -> device.role?.title() ?: R.string.linked_station
    }
    return "${stringResource(place)} · ${isolateLtr(device.code)}"
}

@Composable
private fun QuestionDialog(
    title: String,
    @StringRes text: Int,
    @StringRes confirm: Int,
    onInput: () -> Unit,
    onConfirm: () -> Unit,
    onKeep: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onKeep,
        modifier = Modifier.reportsUserActivity(onInput),
        title = { Text(title) },
        // With a large font on a small screen the text is longer than the window.
        text = { Text(stringResource(text), Modifier.verticalScroll(rememberScrollState())) },
        confirmButton = { TextButton(onConfirm) { Text(stringResource(confirm)) } },
        dismissButton = { TextButton(onKeep) { Text(stringResource(R.string.editor_cancel)) } },
    )
}
