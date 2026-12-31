package dev.wakemesh.protocol

enum class EpochCheck {
    /** The sender has the same composition. */
    CURRENT,

    /**
     * The epochs differ, but the message serves to bring them together. It must change nothing except the
     * composition: a HELLO only tells the sender's epoch, an ACK or ERROR only answers our MEMBERSHIP or
     * reports WRONG_EPOCH, and never confirms an alarm action.
     */
    EXCHANGE_ONLY,

    /** Answer ERROR with [AckReason.WRONG_EPOCH] and send our own MEMBERSHIP. */
    WRONG_EPOCH,
}

/**
 * Compares the epoch of a decoded message with the epoch of this node. The transport must already have
 * checked the signature of the frame. A MEMBERSHIP is trusted because of the owner's signature on its
 * document and not because of the epoch, see [VerifiedMembership.verify].
 */
fun checkEpoch(message: DecodeResult.Decoded, currentEpoch: Long): EpochCheck {
    if (message.envelope.membershipEpoch == currentEpoch) return EpochCheck.CURRENT
    return when (message.payload) {
        is Payload.Hello, is Payload.Membership, is Payload.Ack, is Payload.Error -> EpochCheck.EXCHANGE_ONLY
        else -> EpochCheck.WRONG_EPOCH
    }
}
