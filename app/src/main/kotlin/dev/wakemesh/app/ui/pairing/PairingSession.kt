package dev.wakemesh.app.ui.pairing

import dev.wakemesh.runtime.core.PeerContact
import dev.wakemesh.runtime.pairing.PairingProblem
import java.util.Locale
import kotlinx.coroutines.flow.StateFlow

/** Names of WM/1. The phone itself is not a choice. */
enum class StationRole { BEDROOM, OFFICE }

sealed interface PairingUi {
    data object Idle : PairingUi

    data object Preparing : PairingUi

    /** This station waits for the phone. */
    data class Inviting(
        val address: String,
        val port: Int,
        /** SystemClock.elapsedRealtime. */
        val deadlineMs: Long,
        /** Text of the QR code, a secret. Null when the owner types the address. */
        val code: String? = null,
    ) : PairingUi

    data class Comparing(
        val check: Check,
        /** Null when the role is not known to this version. */
        val role: StationRole?,
        val canControlRing: Boolean,
        /** Name that the station gives itself. Null on the station. */
        val model: String?,
        val replacesMember: Boolean,
        val leavesGroup: Boolean,
        /** Agreed here, waiting for the other device. */
        val isConfirmed: Boolean,
    ) : PairingUi

    data object Done : PairingUi

    /** A station is being removed or forgotten. */
    data object Removing : PairingUi

    /** Refused or not answered in time. Only the list tells whether the station is gone. */
    data object NotRemoved : PairingUi

    /** The signing key of this phone is being replaced. */
    data object ReplacingKey : PairingUi

    data object KeyReplaced : PairingUi

    /** Refused or not answered in time. */
    data object KeyNotReplaced : PairingUi

    /** The connection through the internet is being turned on or off. */
    data object SwitchingCloud : PairingUi

    /** Refused or not answered in time. Only the screen tells whether it is on. */
    data object CloudNotSwitched : PairingUi

    data class Failed(val problem: PairingProblem) : PairingUi

    /** Core wants a new confirmation of the person. */
    data object Refused : PairingUi
}

/** The devices linked with this one. Empty while it is alone. */
data class LinkedDevice(
    val deviceId: String,
    /** Null for the phone and for a role that is not known to this version. */
    val role: StationRole?,
    val isSelf: Boolean,
    val isOwner: Boolean,
    val canControlRing: Boolean,
    /** Removed, but it does not know it yet and may still ring by its old plan. */
    val isLeaving: Boolean,
    /** Null for this device and for one that was removed. */
    val contact: PeerContact? = null,
    /** In the local network: of this device now, of another one when it was last seen. */
    val address: String? = null,
    /** It has not confirmed the new signing key of the phone, so it still trusts the old one. */
    val awaitsKey: Boolean = false,
) {
    /** Tells two stations of one place apart: each shows its own code on its own screen. */
    val code: String get() = deviceId.take(CODE_LENGTH).uppercase(Locale.ROOT).chunked(CODE_LENGTH / 2).joinToString("-")

    private companion object {
        const val CODE_LENGTH = 8
    }
}

/** What must be the same on both screens. */
sealed interface Check {
    data class Code(val digits: String) : Check

    data class Keys(val station: List<String>, val phone: List<String>) : Check
}

/** Pairing of the current private session. The calls do not wait: the result comes in [pairing]. */
interface PairingSession {
    val pairing: StateFlow<PairingUi>

    /** The phone scans a QR code. */
    fun inviteByCode()

    fun inviteByAddress()

    fun joinByCode(code: String, role: StationRole, canControlRing: Boolean)

    fun joinByAddress(address: String, port: Int, role: StationRole, canControlRing: Boolean)

    fun confirm()

    fun decline()

    /** Takes a station out of the group of this phone. The list itself comes with the schedule. */
    fun remove(deviceId: String)

    /** Stops waiting for a removed station, which may go on ringing by its old plan. */
    fun forget(deviceId: String)

    /** Replaces the key with which this phone signs its commands. The list shows who has not confirmed the new one. */
    fun replaceKey()

    /** Lets the devices of this phone use the relay, or ends that. The person has agreed to what the relay sees. */
    fun useCloud(isOn: Boolean)

    /** The person has read [address] on that device. The list shows whether it is connected. */
    fun connectTo(deviceId: String, address: String)

    /** Also closes a result. */
    fun cancel()
}
