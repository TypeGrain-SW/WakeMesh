package dev.wakemesh.protocol

import dev.wakemesh.protocol.v1.Envelope

/** The major is checked first: other fields of an unknown major have no defined meaning. */
internal fun validateEnvelope(envelope: Envelope): WireError? =
    ensure(envelope.major != 0, "major", "is missing")
        ?: unsupported("major", "unknown major").takeIf { envelope.major != Wm1.MAJOR }
        ?: checkUuid(envelope.groupId, "group_id")
        ?: checkUuid(envelope.senderId, "sender_id")
        ?: checkUuid(envelope.recipientId, "recipient_id")
        ?: ensure(envelope.recipientId != envelope.senderId, "recipient_id", "is the sender")
        ?: checkUuid(envelope.messageId, "message_id")
        ?: checkPositive(envelope.membershipEpoch, "membership_epoch")
        ?: checkUtcMs(envelope.sentUtcMs, "sent_utc_ms")
        ?: checkUtcMs(envelope.expiresUtcMs, "expires_utc_ms")
        ?: ensure(envelope.expiresUtcMs > envelope.sentUtcMs, "expires_utc_ms", "must be after sent_utc_ms")
        ?: ensure(
            envelope.expiresUtcMs - envelope.sentUtcMs <= Wm1.MAX_LIFETIME_MS,
            "expires_utc_ms",
            "is too long after sent_utc_ms",
        )
        ?: ensure(envelope.kind.isNotEmpty(), "kind", "is missing")
