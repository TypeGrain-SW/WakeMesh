package dev.wakemesh.runtime.core.ipc

import dev.wakemesh.channel.pairing.PairingCheck
import dev.wakemesh.protocol.DeviceRole
import dev.wakemesh.protocol.MemberRight
import dev.wakemesh.runtime.pairing.PairingState

enum class PairingStage { IDLE, PREPARING, INVITING, COMPARING, DONE, FAILED }

internal fun PairingState.toParcel(): PairingParcel = PairingParcel().also {
    when (this) {
        PairingState.Idle -> it.stage = PairingStage.IDLE.name
        PairingState.Preparing -> it.stage = PairingStage.PREPARING.name
        PairingState.Done -> it.stage = PairingStage.DONE.name
        is PairingState.Failed -> {
            it.stage = PairingStage.FAILED.name
            it.problem = problem.name
        }
        is PairingState.Inviting -> {
            it.stage = PairingStage.INVITING.name
            it.code = code
            it.host = host
            it.port = port
            it.deadlineMs = deadlineMs
            it.stationKey = station.groups.toTypedArray()
        }
        is PairingState.Comparing -> {
            it.stage = PairingStage.COMPARING.name
            it.role = role.name
            it.rights = rights.map(MemberRight::name).sorted().toTypedArray()
            it.model = model
            it.replacesMember = replacesMember
            it.leavesGroup = leavesGroup
            it.isConfirmed = isConfirmed
            when (val shown = check) {
                is PairingCheck.ShortCode -> it.digits = shown.digits
                is PairingCheck.Fingerprints -> {
                    it.stationKey = shown.station.groups.toTypedArray()
                    it.phoneKey = shown.phone.groups.toTypedArray()
                }
            }
        }
    }
}

/** Null when the role is not one of a station. */
internal fun stationRole(name: String?): DeviceRole? =
    DeviceRole.entries.find { it.name == name }?.takeIf { it != DeviceRole.PHONE }

/** Null when one of the rights is unknown: a right must never disappear silently. */
internal fun memberRights(names: Array<String?>?): Set<MemberRight>? {
    val rights = names?.map { name -> MemberRight.entries.find { it.name == name } ?: return null } ?: return null
    return rights.toSet()
}
