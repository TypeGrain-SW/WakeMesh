package dev.wakemesh.channel

import dev.wakemesh.protocol.EncodeResult
import dev.wakemesh.protocol.EnvelopeHeader
import dev.wakemesh.protocol.Payload
import dev.wakemesh.protocol.VerifiedMembership
import dev.wakemesh.protocol.WireCodec
import dev.wakemesh.protocol.WireError
import java.security.GeneralSecurityException
import java.security.ProviderException

enum class SealRefusal {
    /** The envelope names another group, epoch or sender than the composition in force. */
    WRONG_COMPOSITION,

    /** The recipient is not a member any more. Delete what is queued for it. */
    UNKNOWN_RECIPIENT,

    /** The message breaks WM/1. */
    CONTENT,

    /** The recipient's key in the composition cannot be used. */
    RECIPIENT_KEY,

    /** The Keystore did not sign. Try again later, the message is not lost. */
    SIGNING,
}

sealed interface SealResult {
    class Sealed(val frame: ByteArray) : SealResult

    /** [error] is present only for [SealRefusal.CONTENT]. */
    data class Rejected(val refusal: SealRefusal, val error: WireError? = null) : SealResult
}

/** Encrypts a message for one member and signs the result with the key of this node. */
class FrameSealer(private val selfId: String, private val signer: FrameSigner, private val codec: WireCodec) {
    fun seal(envelope: EnvelopeHeader, payload: Payload, composition: VerifiedMembership): SealResult {
        val document = composition.document
        val isCurrent = envelope.senderId == selfId && envelope.groupId == document.groupId &&
            envelope.membershipEpoch == document.epoch
        if (!isCurrent) return SealResult.Rejected(SealRefusal.WRONG_COMPOSITION)
        val recipient = document.membersList.firstOrNull { it.deviceId == envelope.recipientId && it.deviceId != selfId }
            ?: return SealResult.Rejected(SealRefusal.UNKNOWN_RECIPIENT)
        val plaintext = when (val encoded = codec.encode(envelope, payload)) {
            is EncodeResult.Encoded -> encoded.bytes
            is EncodeResult.Rejected -> return SealResult.Rejected(SealRefusal.CONTENT, encoded.error)
        }
        val header = FrameHeader(document.groupId, selfId, recipient.deviceId, document.epoch)
        val context = header.context()
        val sealed = try {
            Hpke.seal(recipient.hpkeKey, plaintext, context)
        } catch (_: GeneralSecurityException) {
            return SealResult.Rejected(SealRefusal.RECIPIENT_KEY)
        }
        val signature = sign(context + sealed) ?: return SealResult.Rejected(SealRefusal.SIGNING)
        return SealResult.Sealed(writeFrame(header, signature, sealed))
    }

    // The Android Keystore reports its own faults with the unchecked ProviderException.
    private fun sign(message: ByteArray): ByteArray? = try {
        signer.sign(message).takeIf { it.size in 1..SecureFrame.MAX_SIGNATURE_BYTES }
    } catch (_: GeneralSecurityException) {
        null
    } catch (_: ProviderException) {
        null
    }
}
