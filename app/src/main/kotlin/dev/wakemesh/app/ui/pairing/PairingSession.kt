package dev.wakemesh.app.ui.pairing

import dev.wakemesh.runtime.pairing.PairingProblem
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

    data class Failed(val problem: PairingProblem) : PairingUi

    /** Core wants a new confirmation of the person. */
    data object Refused : PairingUi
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

    /** Also closes a result. */
    fun cancel()
}
