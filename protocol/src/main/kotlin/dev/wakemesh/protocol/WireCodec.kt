package dev.wakemesh.protocol

import com.google.protobuf.ByteString
import com.google.protobuf.InvalidProtocolBufferException
import dev.wakemesh.protocol.v1.Envelope

/** Envelope fields the sender chooses. Version, kind and payload are set by [WireCodec]. */
data class EnvelopeHeader(
    val groupId: String,
    val senderId: String,
    val recipientId: String,
    val messageId: String,
    val membershipEpoch: Long,
    val sentUtcMs: Long,
    val expiresUtcMs: Long,
)

/**
 * Codec of the unprotected WM/1 envelope. It has no clock and no access rules: check
 * [checkFreshness], the epoch and the ACL separately.
 *
 * @param supportedCapabilities capabilities this build understands. A message that requires
 * another one is refused with UNSUPPORTED_VERSION.
 */
class WireCodec(supportedCapabilities: Set<String> = emptySet()) {
    private val payloadValidator = PayloadValidator(supportedCapabilities.toSet())

    /** Never throws: any input gives [DecodeResult.Decoded] or [DecodeResult.Rejected]. */
    fun decode(frame: ByteArray): DecodeResult {
        if (frame.size > Wm1.MAX_ENVELOPE_BYTES) return DecodeResult.Rejected(tooLarge(null))
        val envelope = parseOrNull { Envelope.parseFrom(frame) }
            ?: return DecodeResult.Rejected(WireError(WireErrorCode.MALFORMED, null, "envelope is not parseable"))
        val messageId = envelope.messageId.takeIf { isUuid(it) }

        fun reject(error: WireError) = DecodeResult.Rejected(error.copy(messageId = messageId))

        validateEnvelope(envelope)?.let { return reject(it) }
        val kind = wireValueOrNull<Kind>(envelope.kind)
            ?: return reject(unsupported("kind", "unknown kind"))
        val payload = parseOrNull { Payload.parse(kind, envelope.payload) }
            ?: return reject(WireError(WireErrorCode.MALFORMED, "payload", "payload is not parseable"))
        payloadValidator.validate(payload, envelope.messageId)?.let { return reject(it) }
        return DecodeResult.Decoded(envelope, payload)
    }

    /** Applies the same rules as [decode], so a peer of this version accepts every encoded frame. */
    fun encode(header: EnvelopeHeader, payload: Payload): EncodeResult {
        val envelope = Envelope.newBuilder()
            .setMajor(Wm1.MAJOR)
            .setMinor(Wm1.MINOR)
            .setGroupId(header.groupId)
            .setSenderId(header.senderId)
            .setRecipientId(header.recipientId)
            .setMessageId(header.messageId)
            .setMembershipEpoch(header.membershipEpoch)
            .setSentUtcMs(header.sentUtcMs)
            .setExpiresUtcMs(header.expiresUtcMs)
            .setKind(payload.kind.name)
            .setPayload(payload.message.toByteString())
            .build()
        val error = validateEnvelope(envelope)
            ?: payloadValidator.validate(payload, header.messageId)
            ?: tooLarge(header.messageId).takeIf { envelope.serializedSize > Wm1.MAX_ENVELOPE_BYTES }
        return if (error == null) {
            EncodeResult.Encoded(envelope.toByteArray())
        } else {
            EncodeResult.Rejected(error.copy(messageId = header.messageId))
        }
    }

    /** A payload that this node has stored itself, or null when it is damaged. [encode] checks the rules again. */
    fun restore(kind: String, bytes: ByteArray): Payload? =
        wireValueOrNull<Kind>(kind)?.let { known -> parseOrNull { Payload.parse(known, ByteString.copyFrom(bytes)) } }

    private fun tooLarge(messageId: String?) =
        WireError(WireErrorCode.TOO_LARGE, null, "envelope is over ${Wm1.MAX_ENVELOPE_BYTES} bytes", messageId)

    private inline fun <T : Any> parseOrNull(parse: () -> T): T? =
        try {
            parse()
        } catch (_: InvalidProtocolBufferException) {
            null
        }
}
