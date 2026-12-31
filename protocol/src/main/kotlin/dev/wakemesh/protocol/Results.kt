package dev.wakemesh.protocol

import dev.wakemesh.protocol.v1.Envelope

enum class WireErrorCode {
    /** The envelope is over [Wm1.MAX_ENVELOPE_BYTES] and was not parsed. */
    TOO_LARGE,

    /** The bytes are not a valid protobuf message. */
    MALFORMED,

    /** Unknown major, kind or required capability. */
    UNSUPPORTED_VERSION,

    /** A field breaks the contract. */
    INVALID_FIELD,

    /** A composition that the expected owner did not sign. */
    UNTRUSTED,
}

/**
 * Why a frame was refused. [field] is a path such as `spec.targets[1].offset_sec`.
 * Received values are never included, so the error is safe to log.
 */
data class WireError(
    val code: WireErrorCode,
    val field: String?,
    val problem: String,
    /** Present when the envelope was readable, so that the caller can answer with ERROR. */
    val messageId: String? = null,
) {
    /** Reason for an ERROR reply, or null when the frame cannot be answered. */
    val ackReason: AckReason?
        get() = when {
            messageId == null -> null
            code == WireErrorCode.UNSUPPORTED_VERSION -> AckReason.UNSUPPORTED_VERSION
            code == WireErrorCode.UNTRUSTED -> AckReason.FORBIDDEN
            else -> AckReason.INVALID_STATE
        }
}

sealed interface DecodeResult {
    /** Unknown optional fields stay in [envelope] and [payload] and survive re-serialization. */
    data class Decoded(val envelope: Envelope, val payload: Payload) : DecodeResult {
        /** The content may name an alarm, so it stays out of the logs. */
        override fun toString(): String = "Decoded(kind=${payload.kind}, messageId=${envelope.messageId})"
    }

    data class Rejected(val error: WireError) : DecodeResult
}

sealed interface EncodeResult {
    class Encoded(val bytes: ByteArray) : EncodeResult

    data class Rejected(val error: WireError) : EncodeResult
}
