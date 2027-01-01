package dev.wakemesh.runtime.pairing

import dev.wakemesh.channel.pairing.KeyFingerprint
import dev.wakemesh.channel.pairing.PairingCheck
import dev.wakemesh.channel.pairing.PairingFailure
import dev.wakemesh.channel.pairing.PairingTicket
import dev.wakemesh.channel.pairing.isAddress
import dev.wakemesh.protocol.DeviceRole
import dev.wakemesh.protocol.MemberRight
import dev.wakemesh.protocol.MembershipTrust
import dev.wakemesh.protocol.VerifiedMembership
import dev.wakemesh.runtime.core.NodeGroup
import dev.wakemesh.runtime.security.NodeKeys
import java.net.InetAddress
import java.net.Socket

/** Whether a scanned text is worth an attempt. It proves nothing about the station. */
fun isPairingCode(text: String): Boolean = PairingTicket.parse(text) != null

/** Whether a typed text can be the address of a device. It must be a number: names are not looked up. */
fun isDeviceAddress(text: String): Boolean = isAddress(text)

/** What the pairing screen shows. */
sealed interface PairingState {
    data object Idle : PairingState

    /** Keys, network, connection. */
    data object Preparing : PairingState

    /** The station waits for a phone. */
    data class Inviting(
        /** Text of the QR code, a secret. Null when the owner types the address. */
        val code: String?,
        val host: String,
        val port: Int,
        val station: KeyFingerprint,
        /** Monotonic time. */
        val deadlineMs: Long,
    ) : PairingState {
        override fun toString(): String = "Inviting"
    }

    /** The owner compares both screens. Nothing is saved yet. */
    data class Comparing(
        val check: PairingCheck,
        val role: DeviceRole,
        val rights: Set<MemberRight>,
        /** Name of the station as it calls itself. Null on the station. */
        val model: String?,
        /** Only on the phone: a member with this identity exists and loses its place. The screen must say so. */
        val replacesMember: Boolean,
        /** Only on the station: it leaves the group of another phone. The screen must say so. */
        val leavesGroup: Boolean = false,
        /** The owner has agreed here and now has to agree on the other device. */
        val isConfirmed: Boolean = false,
    ) : PairingState

    data object Done : PairingState

    data class Failed(val problem: PairingProblem) : PairingState
}

enum class PairingProblem {
    /** The owner has not allowed the application to use the local network. */
    NO_PERMISSION,

    /** No address in a local network. */
    NO_NETWORK,

    /** The text is not a code of a station, or the address is not an address. */
    BAD_CODE,

    /** This device belongs to the group of another phone, so it cannot add members. */
    NOT_OWNER,

    /** This device manages a group itself and cannot become a station. */
    OWNS_GROUP,

    /** The key store or the storage does not work, or the keys of a member are lost. */
    STORAGE,

    /** The other device was not found, hung up or has another key. */
    CONNECTION,

    /** Somebody else was faster with this code. */
    ALREADY_USED,
    EXPIRED,
    DECLINED,

    /** The other device does not follow the protocol. */
    INCOMPATIBLE,
}

internal fun PairingFailure.toProblem(): PairingProblem = when (this) {
    PairingFailure.WRONG_NONCE, PairingFailure.CLOSED, PairingFailure.TIMEOUT -> PairingProblem.EXPIRED
    PairingFailure.ALREADY_USED -> PairingProblem.ALREADY_USED
    PairingFailure.DECLINED -> PairingProblem.DECLINED
    PairingFailure.INVALID, PairingFailure.UNSUPPORTED_VERSION -> PairingProblem.INCOMPATIBLE
    PairingFailure.STORAGE_ERROR -> PairingProblem.STORAGE
    PairingFailure.CONNECTION -> PairingProblem.CONNECTION
}

/** What the pairing needs from the node. */
interface PairingHost {
    val model: String

    /** @throws dev.wakemesh.runtime.storage.StorageException */
    suspend fun nodeGroup(): NodeGroup

    /** @throws dev.wakemesh.runtime.storage.StorageException */
    suspend fun changeGroup(membership: VerifiedMembership, trust: MembershipTrust)

    /** The station [deviceId] of this group has just answered at [address]. Called before the group changes. */
    fun rememberAddress(groupId: String, deviceId: String, address: InetAddress)

    /**
     * Keys of this node. Blocks.
     *
     * @param mayReplace the node is alone, so lost keys cost nothing. A member never gets new keys silently.
     * @throws dev.wakemesh.runtime.storage.StorageException
     * @throws java.security.GeneralSecurityException
     * @throws java.security.ProviderException
     */
    fun keys(mayReplace: Boolean): NodeKeys

    /** Whether the system lets the application use the local network. */
    val mayUseNetwork: Boolean

    /**
     * Makes [socket] use the local network that leads to [target]. Blocks.
     *
     * @throws java.io.IOException
     */
    fun bindToLocalNetwork(socket: Socket, target: InetAddress)

    /** Address in the local network, or null. Blocks. */
    fun localAddress(): InetAddress?

    fun monotonicMs(): Long

    fun utcMs(): Long

    fun newId(): String
}
