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
import dev.wakemesh.runtime.pairing.isDeviceAddress

/** The group of this device. Only the phone removes, and only its stations. */
@Composable
internal fun DeviceList(devices: List<LinkedDevice>, form: PairingForm, actions: PairingActions) {
    if (devices.isEmpty()) return
    // A phone whose last station is leaving is not in the list itself.
    val isOwner = devices.none { it.isSelf && !it.isOwner }
    var asked by rememberSaveable { mutableStateOf<String?>(null) }
    var searched by rememberSaveable { mutableStateOf<String?>(null) }
    Section(R.string.linked_title) {
        devices.forEachIndexed { index, device ->
            if (index > 0) HorizontalDivider()
            DeviceRow(
                device,
                onRemove = { asked = device.deviceId }.takeIf { isOwner && !device.isOwner && !device.isLeaving },
                onAddress = {
                    form.linkedAddress = device.address.orEmpty()
                    searched = device.deviceId
                }.takeIf { device.mayBeSearched },
            )
        }
        if (!isOwner) Text(stringResource(R.string.linked_only_phone))
    }
    // The device may have left the list while the question was open.
    devices.find { it.deviceId == asked && !it.isLeaving }?.let { device ->
        RemoveDialog(
            device,
            onInput = actions.onInput,
            onConfirm = {
                asked = null
                actions.onRemove(device.deviceId)
            },
            onKeep = { asked = null },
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
private fun DeviceRow(device: LinkedDevice, onRemove: (() -> Unit)?, onAddress: (() -> Unit)?) {
    val name = deviceName(device)
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Column(Modifier.semantics(mergeDescendants = true) {}) {
            Text(name, style = MaterialTheme.typography.titleSmall)
            if (device.isSelf) Text(stringResource(R.string.station_self))
            if (!device.isOwner && !device.isLeaving) {
                Text(stringResource(if (device.canControlRing) R.string.linked_control_on else R.string.linked_control_off))
            }
            if (device.isLeaving) Text(stringResource(R.string.linked_leaving), color = MaterialTheme.colorScheme.error)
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
    }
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
private fun RemoveDialog(device: LinkedDevice, onInput: () -> Unit, onConfirm: () -> Unit, onKeep: () -> Unit) {
    AlertDialog(
        onDismissRequest = onKeep,
        modifier = Modifier.reportsUserActivity(onInput),
        title = { Text(stringResource(R.string.linked_remove_question, deviceName(device))) },
        text = { Text(stringResource(R.string.linked_remove_text)) },
        confirmButton = { TextButton(onConfirm) { Text(stringResource(R.string.linked_remove)) } },
        dismissButton = { TextButton(onKeep) { Text(stringResource(R.string.editor_cancel)) } },
    )
}
