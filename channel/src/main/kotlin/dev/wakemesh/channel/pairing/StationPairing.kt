package dev.wakemesh.channel.pairing

import com.google.protobuf.ByteString
import dev.wakemesh.channel.EcdsaP256Verifier
import dev.wakemesh.channel.PeerTrust
import dev.wakemesh.channel.PinnedConnection
import dev.wakemesh.protocol.DeviceRole
import dev.wakemesh.protocol.MemberRight
import dev.wakemesh.protocol.MembershipResult
import dev.wakemesh.protocol.MembershipTrust
import dev.wakemesh.protocol.VerifiedMembership
import dev.wakemesh.protocol.v1.Membership
import dev.wakemesh.protocol.v1.PairingAccepted
import dev.wakemesh.protocol.v1.PairingDone
import dev.wakemesh.protocol.v1.PairingMessage
import dev.wakemesh.protocol.v1.PairingOffer
import dev.wakemesh.protocol.v1.PairingStation
import dev.wakemesh.protocol.v1.PairingMessage.BodyCase
import dev.wakemesh.protocol.wireValueOrNull

/**
 * Any peer, for two places only: the listener of a station while its invitation is open, and a phone whose
 * owner typed the address by hand. There the owner compares the keys. Everywhere else it is a hole.
 */
val anyPeerWhilePairing = PeerTrust { EcdsaP256Verifier.isP256Key(it) }

/** What the owner chose on the phone. The station shows it before the confirmation. */
data class StationOffer(
    val groupId: String,
    val ownerId: String,
    val role: DeviceRole,
    val rights: Set<MemberRight>,
    internal val ownerSignKey: ByteString,
)

/**
 * The side of the new station. One object is one invitation: the first peer with the right nonce takes it,
 * and a restart of the process ends it.
 *
 * @param nonce null when the owner types the address by hand. Then the first peer takes the invitation,
 * and only the comparison of the whole fingerprints tells whether it is the right one.
 * @param nowMs monotonic time
 */
class StationPairing(
    private val self: NodeIdentity,
    private val model: String,
    private val nonce: ByteString?,
    private val nowMs: () -> Long,
) {
    private val secret = (nonce ?: PairingTicket.newNonce()).toHex()
    private var invitation = PairingInvitation.open(secret, nowMs())

    /** The invitation as of now. */
    val stage: InvitationStage @Synchronized get() = invitation.at(nowMs()).stage

    @Synchronized
    fun cancel() {
        invitation = invitation.cancel(nowMs())
    }

    /**
     * Leads the peer up to its offer. Blocks the thread, so give each connection its own.
     *
     * @throws PairingException the peer has been told and disconnected. The invitation is still open when
     * this peer had not taken it.
     */
    fun serve(connection: PinnedConnection): StationSession {
        val link = PairingLink(connection)
        val fingerprint = KeyFingerprint.of(link.peerKey).hex
        refusing(link) {
            val claim = link.receive(BodyCase.CLAIM, STEP_TIMEOUT_MS).claim
            if (claim.version != PAIRING_VERSION) throw PairingException(PairingFailure.UNSUPPORTED_VERSION)
            // Without a QR code there is nothing to present. A nonce for no reason is an error of the peer.
            val presented = if (nonce == null && claim.nonce.isEmpty) secret else claim.nonce.toHex()
            step { it.claim(presented, fingerprint, nowMs()) }
        }
        return cancelling(link) {
            link.send(PairingMessage.newBuilder().setStation(introduction()).build())
            val offer = link.receive(BodyCase.OFFER, remainingMs()).offer.checked()
            Session(link, fingerprint, offer, PairingCheck.of(self.tlsKey, link.peerKey, nonce))
        }
    }

    private inner class Session(
        private val link: PairingLink,
        private val fingerprint: String,
        override val offer: StationOffer,
        override val check: PairingCheck,
    ) : StationSession {
        override fun confirm(store: (VerifiedMembership) -> Unit): VerifiedMembership = cancelling(link) {
            step { it.confirmHere(fingerprint, nowMs()) }
            link.send(PairingMessage.newBuilder().setAccepted(PairingAccepted.getDefaultInstance()).build())
            val composition = verified(link.receive(BodyCase.MEMBERSHIP, remainingMs()).membership)
            step { it.confirmByPeer(fingerprint, nowMs()) }
            try {
                store(composition)
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                throw PairingException(PairingFailure.STORAGE_ERROR, e)
            }
            try {
                link.send(PairingMessage.newBuilder().setDone(PairingDone.getDefaultInstance()).build())
            } catch (_: PairingException) {
                // The station is a member now. The phone learns it from the first HELLO.
            }
            link.close()
            composition
        }

        override fun decline() {
            cancel()
            link.refuse(PairingFailure.DECLINED)
        }

        /** Exactly what the owner saw on this screen, signed by the key from this very connection. */
        private fun verified(message: Membership): VerifiedMembership {
            val trust = MembershipTrust(offer.groupId, offer.ownerId, offer.ownerSignKey)
            val membership = when (val result = VerifiedMembership.verify(message, trust, EcdsaP256Verifier)) {
                is MembershipResult.Verified -> result.membership
                is MembershipResult.Rejected -> throw PairingException(PairingFailure.INVALID)
            }
            val members = membership.document.membersList.associateBy { it.deviceId }
            val owner = members[offer.ownerId]
            val isAsShown = members[self.deviceId] == self.asMember(offer.role, offer.rights) &&
                owner?.tlsKey == link.peerKey && membership.nextTrust == trust
            if (!isAsShown) throw PairingException(PairingFailure.INVALID)
            return membership
        }
    }

    private fun introduction() = PairingStation.newBuilder()
        .setDeviceId(self.deviceId)
        .setSignKey(self.signKey)
        .setHpkeKey(self.hpkeKey)
        .setModel(model.take(MAX_MODEL_CHARS))

    private fun PairingOffer.checked(): StationOffer {
        val role = wireValueOrNull<DeviceRole>(role)
        // The owner must not confirm a right that this version cannot name.
        val rights = rightsList.map { wireValueOrNull<MemberRight>(it) ?: throw PairingException(PairingFailure.INVALID) }
        val isValid = isNodeId(groupId) && isNodeId(ownerId) && ownerId != self.deviceId &&
            EcdsaP256Verifier.isP256Key(signKey) && rights.toSet().size == rights.size
        if (role == null || role == DeviceRole.PHONE || !isValid) throw PairingException(PairingFailure.INVALID)
        return StationOffer(groupId, ownerId, role, rights.toSet(), signKey)
    }

    @Synchronized
    private fun step(change: (PairingInvitation) -> InvitationStep) {
        val next = change(invitation)
        invitation = next.invitation
        when (next.refusal) {
            null -> Unit
            InvitationRefusal.WRONG_NONCE -> throw PairingException(PairingFailure.WRONG_NONCE)
            InvitationRefusal.ALREADY_USED, InvitationRefusal.WRONG_PEER ->
                throw PairingException(PairingFailure.ALREADY_USED)
            InvitationRefusal.NOT_CLAIMED, InvitationRefusal.CLOSED -> throw PairingException(PairingFailure.CLOSED)
        }
    }

    @Synchronized
    private fun remainingMs(): Long = invitation.deadlineMs - nowMs()

    private inline fun <T> refusing(link: PairingLink, block: () -> T): T = try {
        block()
    } catch (e: PairingException) {
        link.refuse(e.failure)
        throw e
    }

    /** For the peer that took the invitation: when it fails, nobody else may continue with it. */
    private inline fun <T> cancelling(link: PairingLink, block: () -> T): T = try {
        refusing(link, block)
    } catch (e: PairingException) {
        cancel()
        throw e
    }

    private companion object {
        const val STEP_TIMEOUT_MS = 10_000L
        const val MAX_MODEL_CHARS = 64
    }
}

/** A peer that took the invitation and made its offer. Show [offer] and [check] and wait for the owner. */
interface StationSession {
    val offer: StationOffer
    val check: PairingCheck

    /**
     * The owner compared [check] and agreed on this device. Waits for the composition, gives it to [store]
     * and returns it. Until then nothing is saved.
     *
     * @throws PairingException the station stays unpaired
     */
    fun confirm(store: (VerifiedMembership) -> Unit): VerifiedMembership

    fun decline()
}

private fun ByteString.toHex(): String = joinToString("") { "%02x".format(it) }
