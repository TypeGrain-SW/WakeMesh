package dev.wakemesh.channel

import com.google.protobuf.ByteString
import dev.wakemesh.protocol.DecodeResult
import dev.wakemesh.protocol.EpochCheck
import dev.wakemesh.protocol.Freshness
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

sealed interface OpenResult {
    /**
     * The sender is proven by its signature. The caller must still obey [epoch] and [freshness], the
     * replay check belongs to the Inbox and the rights to the engine.
     */
    data class Opened(
        val message: DecodeResult.Decoded,
        val epoch: EpochCheck,
        val freshness: Freshness,
    ) : OpenResult {
        /** The content may name an alarm, so it stays out of the logs. */
        override fun toString(): String =
            "Opened(kind=${message.payload.kind}, epoch=$epoch, freshness=$freshness)"
    }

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
        val header = frame.header
        val document = composition.document
        if (header.groupId != document.groupId || header.recipientId != selfId) {
            return OpenResult.Rejected(FrameRefusal.NOT_FOR_US)
        }
        val sender = document.membersList.firstOrNull { it.deviceId == header.senderId && it.deviceId != selfId }
            ?: return OpenResult.Rejected(FrameRefusal.UNKNOWN_SENDER)
        val context = header.context()
        if (!isSigned(frame, context, sender.signKey)) return OpenResult.Rejected(FrameRefusal.SIGNATURE)

        val plaintext = try {
            keys.open(frame.sealed, context)
        } catch (_: GeneralSecurityException) {
            return OpenResult.Rejected(FrameRefusal.DECRYPTION, sender.deviceId)
        }
        val message = when (val decoded = codec.decode(plaintext)) {
            is DecodeResult.Decoded -> decoded
            is DecodeResult.Rejected ->
                return OpenResult.Rejected(FrameRefusal.CONTENT, sender.deviceId, decoded.error)
        }
        if (!header.matches(message.envelope)) {
            return OpenResult.Rejected(FrameRefusal.HEADER_MISMATCH, sender.deviceId)
        }
        return OpenResult.Opened(
            message,
            checkEpoch(message, document.epoch),
            checkFreshness(message.envelope, nowUtcMs),
        )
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
