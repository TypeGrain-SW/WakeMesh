package dev.wakemesh.app.client

import dev.wakemesh.app.ui.pairing.Check
import dev.wakemesh.app.ui.pairing.LinkedDevice
import dev.wakemesh.app.ui.pairing.PairingUi
import dev.wakemesh.app.ui.pairing.StationRole
import dev.wakemesh.runtime.core.PeerContact
import dev.wakemesh.runtime.core.PlanDelivery
import dev.wakemesh.runtime.core.ipc.DeviceParcel
import dev.wakemesh.runtime.core.ipc.PairingParcel
import dev.wakemesh.runtime.core.ipc.PairingStage
import dev.wakemesh.runtime.pairing.PairingProblem

/** The only right of WM/1. */
internal const val CONTROL_RIGHT = "CONTROL_ACTIVE"

internal fun DeviceParcel.toLinked() = LinkedDevice(
    deviceId = deviceId,
    role = StationRole.entries.find { it.name == role },
    isSelf = isSelf,
    isOwner = isOwner,
    canControlRing = canControlRing,
    isLeaving = isLeaving,
    contact = plans?.let {
        PeerContact(isConnected, lastContactUtcMs.takeIf { last -> last >= 0 }, PlanDelivery.valueOf(it), hasOtherGroup)
    },
    address = address,
    awaitsKey = awaitsKey,
)

/** Both processes come from one APK, so an unknown name can only be a defect. It must not look like a success. */
internal fun PairingParcel.toUi(): PairingUi = when (PairingStage.entries.find { it.name == stage }) {
    PairingStage.IDLE -> PairingUi.Idle
    PairingStage.PREPARING -> PairingUi.Preparing
    PairingStage.INVITING -> PairingUi.Inviting(host.orEmpty(), port, deadlineMs, code)
    PairingStage.COMPARING -> PairingUi.Comparing(
        check = digits?.let(Check::Code) ?: Check.Keys(stationKey.toList(), phoneKey.toList()),
        role = StationRole.entries.find { it.name == role },
        canControlRing = CONTROL_RIGHT in rights,
        model = model,
        replacesMember = replacesMember,
        leavesGroup = leavesGroup,
        isConfirmed = isConfirmed,
    )
    PairingStage.DONE -> PairingUi.Done
    PairingStage.FAILED, null ->
        PairingUi.Failed(PairingProblem.entries.find { it.name == problem } ?: PairingProblem.INCOMPATIBLE)
}
