package dev.wakemesh.channel

import com.google.protobuf.ByteString
import dev.wakemesh.protocol.AckReason
import dev.wakemesh.protocol.DecodeResult
import dev.wakemesh.protocol.EpochCheck
import dev.wakemesh.protocol.Freshness
import dev.wakemesh.protocol.Kind
import dev.wakemesh.protocol.VerifiedMembership
import dev.wakemesh.protocol.WireCodec
import dev.wakemesh.protocol.WireError
import dev.wakemesh.protocol.checkEpoch
import dev.wakemesh.protocol.checkFreshness
import dev.wakemesh.protocol.v1.Envelope
import java.security.GeneralSecurityException

/** Why a frame was refused, in the order of the checks. Contains nothing that must not be logged. */
enum class FrameRefusal {
    TOO_LARGE,
    MALFORMED,
    UNSUPPORTED_VERSION,

    /** Another group or another recipient. */
    NOT_FOR_US,

    /** The sender is not in the composition in force. A revoked node ends here. */
    UNKNOWN_SENDER,
    SIGNATURE,

    /** The sender is genuine, but the content is not encrypted with our key for this header. */
    DECRYPTION,

    /** The content breaks WM/1. */
    CONTENT,

    /** The envelope names another group, sender, recipient or epoch than the signed header. */
    HEADER_MISMATCH,
}

/** The sender of every result except [Rejected] without a `senderId` is proven by its signature. */
sealed interface OpenResult {
    /**
     * Ready for the Inbox, which stops replays, and then for the engine, which checks the rights.
     * [senderAhead] only asks for a warning about the clocks (RFC section 6).
     */
    data class Accepted(val message: DecodeResult.Decoded, val senderAhead: Boolean) : OpenResult

    /** The epochs differ. Use it to bring the compositions together and for nothing else, see [EpochCheck.EXCHANGE_ONLY]. */
    data class ExchangeOnly(val message: DecodeResult.Decoded) : OpenResult

    /**
     * Do not apply. Answer [messageId] with [reason], and with our own MEMBERSHIP when it is
     * [AckReason.WRONG_EPOCH].
     */
    data class Refused(val senderId: String, val messageId: String, val kind: Kind, val reason: AckReason) : OpenResult

    /**
     * Never answer this frame unless [senderId] is present: until the signature is checked anyone could
     * have made it.
     */
    data class Rejected(
        val refusal: FrameRefusal,
        val senderId: String? = null,
        /** Present only for [FrameRefusal.CONTENT]. */
        val error: WireError? = null,
    ) : OpenResult
}

/** Checks and decrypts frames addressed to this node, in the order of ADR-004. */
class FrameOpener(private val selfId: String, private val keys: HpkeKeys, private val codec: WireCodec) {
    /** Never throws, whatever the bytes are. */
    fun open(bytes: ByteArray, composition: VerifiedMembership, nowUtcMs: Long): OpenResult {
        val frame = when (val parsed = parseFrame(bytes)) {
            is ParseResult.Parsed -> parsed.frame
            is ParseResult.Failed -> return OpenResult.Rejected(parsed.refusal)
        }
        refusalOf(frame, composition)?.let { return OpenResult.Rejected(it) }
        val header = frame.header
        val senderId = header.senderId
        val plaintext = try {
            keys.open(frame.sealed, header.context())
        } catch (_: GeneralSecurityException) {
            return OpenResult.Rejected(FrameRefusal.DECRYPTION, senderId)
        }
        val message = when (val decoded = codec.decode(plaintext)) {
            is DecodeResult.Decoded -> decoded
            is DecodeResult.Rejected ->
                return OpenResult.Rejected(FrameRefusal.CONTENT, senderId, decoded.error)
        }
        if (!header.matches(message.envelope)) {
            return OpenResult.Rejected(FrameRefusal.HEADER_MISMATCH, senderId)
        }
        return judge(message, composition.document.epoch, nowUtcMs)
    }

    /**
     * The epoch that [senderId] was in when it made this frame, whatever the content is. Null when the frame is not
     * for this node or the keys in [composition] do not prove the sender.
     */
    fun signedEpoch(bytes: ByteArray, composition: VerifiedMembership, senderId: String): Long? {
        val frame = (parseFrame(bytes) as? ParseResult.Parsed)?.frame ?: return null
        val isProven = frame.header.senderId == senderId && refusalOf(frame, composition) == null
        return if (isProven) frame.header.epoch else null
    }

    /** Null when the frame is for this node and its sender is proven. */
    private fun refusalOf(frame: ParsedFrame, composition: VerifiedMembership): FrameRefusal? {
        val header = frame.header
        val document = composition.document
        if (header.groupId != document.groupId || header.recipientId != selfId) return FrameRefusal.NOT_FOR_US
        val sender = document.membersList.firstOrNull { it.deviceId == header.senderId && it.deviceId != selfId }
            ?: return FrameRefusal.UNKNOWN_SENDER
        return if (isSigned(frame, header.context(), sender.signKey)) null else FrameRefusal.SIGNATURE
    }

    private fun judge(message: DecodeResult.Decoded, currentEpoch: Long, nowUtcMs: Long): OpenResult {
        fun refused(reason: AckReason) =
            OpenResult.Refused(message.envelope.senderId, message.envelope.messageId, message.payload.kind, reason)

        val epoch = checkEpoch(message, currentEpoch)
        val freshness = checkFreshness(message.envelope, nowUtcMs)
        return when {
            epoch == EpochCheck.WRONG_EPOCH -> refused(AckReason.WRONG_EPOCH)
            freshness == Freshness.EXPIRED -> refused(AckReason.EXPIRED)
            epoch == EpochCheck.EXCHANGE_ONLY -> OpenResult.ExchangeOnly(message)
            else -> OpenResult.Accepted(message, senderAhead = freshness == Freshness.CLOCK_SKEW)
        }
    }

    private fun isSigned(frame: ParsedFrame, context: ByteArray, key: ByteString): Boolean = try {
        EcdsaP256Verifier.verify(key, context + frame.sealed, ByteString.copyFrom(frame.signature))
    } catch (_: GeneralSecurityException) {
        false
    }

    private fun FrameHeader.matches(envelope: Envelope): Boolean =
        groupId == envelope.groupId && senderId == envelope.senderId &&
            recipientId == envelope.recipientId && epoch == envelope.membershipEpoch
}
