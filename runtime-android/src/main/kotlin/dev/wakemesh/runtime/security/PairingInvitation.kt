package dev.wakemesh.runtime.security

/** Why an invitation can no longer be used. */
enum class InvitationEnd { EXPIRED, CANCELLED, COMPLETED }

enum class InvitationRefusal {
    WRONG_NONCE,
    ALREADY_USED,

    /** The confirmation names another key than the one that claimed the invitation. */
    WRONG_PEER,
    NOT_CLAIMED,
    CLOSED,
}

sealed interface InvitationStage {
    data object Open : InvitationStage

    /** One peer has presented the nonce. Both people-facing screens now show the same comparison code. */
    data class Claimed(
        val peerFingerprint: String,
        val confirmedHere: Boolean = false,
        val confirmedByPeer: Boolean = false,
    ) : InvitationStage

    data class Closed(val end: InvitationEnd, val peerFingerprint: String? = null) : InvitationStage
}

/** [refusal] is null when the event was accepted. The invitation is always the one to store. */
data class InvitationStep(val invitation: PairingInvitation, val refusal: InvitationRefusal? = null)

/**
 * One-time invitation of a new station (RFC 10, ADR-004). Pure state without keys and network.
 * Times are monotonic, so the invitation must not survive a restart of the process.
 *
 * Fingerprints must come from the authenticated channel, not from message fields.
 */
@ConsistentCopyVisibility
data class PairingInvitation private constructor(
    private val nonce: String,
    val deadlineMs: Long,
    val stage: InvitationStage,
) {
    /**
     * A wrong nonce does not consume the invitation, otherwise any host in the network could block pairing.
     * The first correct one does, even if the peer is refused later.
     */
    fun claim(presentedNonce: String, peerFingerprint: String, nowMs: Long): InvitationStep = at(nowMs).run {
        when {
            stage is InvitationStage.Closed -> refuse(InvitationRefusal.CLOSED)
            stage is InvitationStage.Claimed -> refuse(InvitationRefusal.ALREADY_USED)
            presentedNonce != nonce -> refuse(InvitationRefusal.WRONG_NONCE)
            else -> InvitationStep(
                copy(deadlineMs = nowMs + LIFETIME_MS, stage = InvitationStage.Claimed(peerFingerprint)),
            )
        }
    }

    /** The administrator compared the codes on this device and accepted the role and rights. */
    fun confirmHere(peerFingerprint: String, nowMs: Long): InvitationStep =
        confirm(peerFingerprint, nowMs) { it.copy(confirmedHere = true) }

    fun confirmByPeer(peerFingerprint: String, nowMs: Long): InvitationStep =
        confirm(peerFingerprint, nowMs) { it.copy(confirmedByPeer = true) }

    fun cancel(nowMs: Long): PairingInvitation = at(nowMs).run {
        if (stage is InvitationStage.Closed) this else copy(stage = InvitationStage.Closed(InvitationEnd.CANCELLED))
    }

    /** The invitation as of [nowMs]. */
    fun at(nowMs: Long): PairingInvitation =
        if (stage is InvitationStage.Closed || nowMs < deadlineMs) {
            this
        } else {
            copy(stage = InvitationStage.Closed(InvitationEnd.EXPIRED))
        }

    /** The nonce must not reach a log. */
    override fun toString(): String = "PairingInvitation(stage=$stage)"

    private fun confirm(
        peerFingerprint: String,
        nowMs: Long,
        mark: (InvitationStage.Claimed) -> InvitationStage.Claimed,
    ): InvitationStep = at(nowMs).run {
        val claimed = when (stage) {
            is InvitationStage.Closed -> return refuse(InvitationRefusal.CLOSED)
            InvitationStage.Open -> return refuse(InvitationRefusal.NOT_CLAIMED)
            is InvitationStage.Claimed -> stage
        }
        if (claimed.peerFingerprint != peerFingerprint) return refuse(InvitationRefusal.WRONG_PEER)
        val marked = mark(claimed)
        val done = marked.confirmedHere && marked.confirmedByPeer
        val next = if (done) InvitationStage.Closed(InvitationEnd.COMPLETED, peerFingerprint) else marked
        InvitationStep(copy(stage = next))
    }

    private fun refuse(refusal: InvitationRefusal) = InvitationStep(this, refusal)

    companion object {
        /** Applies separately to the claim and to the confirmation on both screens. */
        const val LIFETIME_MS = 120_000L

        fun open(nonce: String, nowMs: Long): PairingInvitation {
            require(nonce.isNotBlank()) { "nonce is blank" }
            return PairingInvitation(nonce, nowMs + LIFETIME_MS, InvitationStage.Open)
        }
    }
}
