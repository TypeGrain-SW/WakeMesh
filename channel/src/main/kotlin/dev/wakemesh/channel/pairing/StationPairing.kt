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
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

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
 * @param hasCode false when the owner types the address by hand. Then the first peer takes the invitation,
 * and only the comparison of the whole fingerprints tells whether it is the right one.
 * @param nowMs monotonic time
 */
class StationPairing internal constructor(
    private val self: NodeIdentity,
    private val model: String,
    private val hasCode: Boolean,
    private val nowMs: () -> Long,
    private val stepTimeoutMs: Long,
) {
    constructor(self: NodeIdentity, model: String, hasCode: Boolean, nowMs: () -> Long) :
        this(self, model, hasCode, nowMs, STEP_TIMEOUT_MS)

    // Made here, so that no invitation can reuse a nonce that somebody has photographed.
    private val nonce = PairingTicket.newNonce()
    private val secret = nonce.toHex()
    private var invitation = PairingInvitation.open(secret, nowMs())

    /** The peer that took the invitation. */
    private var claimed: PairingLink? = null

    /**
     * The owner has decided about [claimed], or the peer has left before that. Whoever sets it is the only one
     * that answers the peer from then on.
     */
    private val isAnswered = AtomicBoolean()

    /** Set while the composition is being saved: until then the pairing is not complete for anybody. */
    private var saving: InvitationStage? = null

    /** Why the peer that took the invitation failed. Null when it did not, or when the invitation had ended before. */
    @get:Synchronized
    var failure: PairingFailure? = null
        private set

    /** The invitation as of now. */
    val stage: InvitationStage @Synchronized get() = saving ?: invitation.at(nowMs()).stage

    /** Content of the QR code. The time on the wall is only for the text of a refusal on the phone. */
    fun ticket(host: String, port: Int, nowUtcMs: Long): PairingTicket {
        check(hasCode) { "this invitation has no code" }
        return PairingTicket(host, port, KeyFingerprint.of(self.tlsKey), nonce, nowUtcMs + PairingInvitation.LIFETIME_MS)
    }

    /**
     * Also disconnects the peer that took the invitation. Too late when the composition is being saved or the
     * pairing has ended by itself: a running confirmation then still tells the peer the result.
     * Does not block, so a screen may call it.
     */
    @Synchronized
    fun cancel() {
        if (saving != null) return
        val hasEnded = invitation.at(nowMs()).stage is InvitationStage.Closed
        invitation = invitation.cancel(nowMs())
        if (!hasEnded || !isAnswered.get()) claimed?.abort()
    }

    /**
     * Leads the peer up to its offer. Blocks the thread, so give each connection its own.
     *
     * @throws PairingException the peer has been told and disconnected. The invitation is still open when
     * this peer had not taken it.
     */
    fun serve(connection: PinnedConnection): StationSession {
        require(self.tlsKey == connection.localKey) { "the connection belongs to another identity" }
        val link = PairingLink(connection, minOf(stepTimeoutMs, PairingLink.HANG_UP_TIMEOUT_MS))
        val fingerprint = KeyFingerprint.of(link.peerKey).hex
        refusing(link) {
            val claim = link.receive(BodyCase.CLAIM, stepTimeoutMs).claim
            if (claim.version != PAIRING_VERSION) throw PairingException(PairingFailure.UNSUPPORTED_VERSION)
            // Without a QR code there is nothing to present. A nonce for no reason is an error of the peer.
            val presented = if (!hasCode && claim.nonce.isEmpty) secret else claim.nonce.toHex()
            claim(link) { it.claim(presented, fingerprint, nowMs()) }
        }
        return cancelling(link) {
            link.send(PairingMessage.newBuilder().setStation(introduction()).build())
            val offer = link.receive(BodyCase.OFFER, remainingMs()).offer.checked()
            Session(link, fingerprint, offer, PairingCheck.of(self.tlsKey, link.peerKey, nonce.takeIf { hasCode }))
                .also { it.listen(remainingMs()) }
        }
    }

    private inner class Session(
        private val link: PairingLink,
        private val fingerprint: String,
        override val offer: StationOffer,
        override val check: PairingCheck,
    ) : StationSession {
        /** What the phone says after its offer. Always completed: the link has a time limit. */
        private val answer = CompletableFuture<Result<Membership>>()

        /** Reads from the beginning, so a phone that says no or leaves is noticed while the owner still compares. */
        fun listen(waitMs: Long) {
            val _ = thread(name = "wakemesh-pairing-answer", isDaemon = true) {
                val received = try {
                    Result.success(link.receive(BodyCase.MEMBERSHIP, waitMs).membership)
                } catch (e: PairingException) {
                    Result.failure(e)
                } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                    // Whatever the TLS of the platform throws must not end the process.
                    Result.failure(PairingException(PairingFailure.CONNECTION, e))
                }
                // Known before the flag is set: a confirmation at this moment then reports the right reason.
                if (received.isFailure) answer.complete(received)
                // After the answer of the owner it is up to confirm() or decline() to end the pairing.
                val isEarly = isAnswered.compareAndSet(false, true)
                // A composition before the owner has agreed would hide that the phone leaves afterwards.
                val result = if (isEarly && received.isSuccess) {
                    Result.failure(PairingException(PairingFailure.INVALID))
                } else {
                    received
                }
                answer.complete(result)
                if (isEarly) {
                    val _ = runCatching { cancelling(link) { result.getOrThrow() } }
                }
            }
        }

        /** Also while the peer is still being told, before [failure] is known to everybody. */
        private fun whyAnswered(): PairingFailure {
            val lost = answer.getNow(null)?.exceptionOrNull() as? PairingException
            return when {
                failure == null && stage is InvitationStage.Closed -> PairingFailure.CLOSED
                else -> failure ?: lost?.failure ?: PairingFailure.ALREADY_USED
            }
        }

        override fun confirm(store: (VerifiedMembership) -> Unit): VerifiedMembership {
            // A second tap must not disturb the first one.
            if (!isAnswered.compareAndSet(false, true)) throw PairingException(whyAnswered())
            return cancelling(link) { exchange(store) }
        }

        private fun exchange(store: (VerifiedMembership) -> Unit): VerifiedMembership {
            step { it.confirmHere(fingerprint, nowMs()) }
            accept()
            val composition = verified(answer.get().getOrThrow())
            save(fingerprint) { store(composition) }
            try {
                link.send(PairingMessage.newBuilder().setDone(PairingDone.getDefaultInstance()).build())
            } catch (_: PairingException) {
                // The station is a member now. The phone learns it from the first HELLO.
            }
            link.closeAfterPeer()
            return composition
        }

        /** The phone may say no at this very moment. Then the connection is closed already, and its reason counts. */
        private fun accept() = try {
            link.send(PairingMessage.newBuilder().setAccepted(PairingAccepted.getDefaultInstance()).build())
        } catch (e: PairingException) {
            // Ends the reading too, so the answer is there soon.
            link.abort()
            val reason = answer.get().exceptionOrNull() as? PairingException
            // CONNECTION may be only our own hanging up.
            throw reason?.takeIf { it.failure != PairingFailure.CONNECTION } ?: e
        }

        override fun decline() {
            // While confirm() is running the connection is its own, and closing it is the only safe answer.
            try {
                if (isAnswered.compareAndSet(false, true)) link.refuse(PairingFailure.DECLINED)
            } finally {
                cancel()
            }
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
    private fun claim(link: PairingLink, change: (PairingInvitation) -> InvitationStep) {
        step(change)
        claimed = link
    }

    /** Neither [stage] nor [cancel] may see a completed pairing that is not saved. */
    private fun save(fingerprint: String, store: () -> Unit) {
        val before = synchronized(this) {
            val before = invitation
            step { it.confirmByPeer(fingerprint, nowMs()) }
            saving = before.stage
            before
        }
        var isSaved = false
        try {
            storing(store)
            isSaved = true
        } finally {
            synchronized(this) {
                saving = null
                if (!isSaved) invitation = before.cancel(nowMs())
            }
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
        synchronized(this) {
            if (failure == null && stage !is InvitationStage.Closed) failure = e.failure
            cancel()
        }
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
     * The owner compared [check] with the phone and agreed on this device. The screen must say that a phone
     * which shows an error or no code means "no": somebody else may have used the QR code.
     *
     * Waits for the composition, gives it to [store] and returns it. Until then nothing is saved.
     *
     * @throws PairingException the station stays unpaired. [PairingFailure.ALREADY_USED]: confirmed twice, the
     * first call goes on. When the phone has left in the meantime, the reason is that of the phone.
     */
    fun confirm(store: (VerifiedMembership) -> Unit): VerifiedMembership

    /** Tells the phone, so it may block like [confirm]: never on the main thread. */
    fun decline()
}

private fun ByteString.toHex(): String = joinToString("") { "%02x".format(it) }
