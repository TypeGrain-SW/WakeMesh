package dev.wakemesh.protocol

import com.google.protobuf.ByteString
import com.google.protobuf.InvalidProtocolBufferException
import dev.wakemesh.protocol.v1.Member
import dev.wakemesh.protocol.v1.Membership
import dev.wakemesh.protocol.v1.MembershipDocument
import java.security.GeneralSecurityException

private val SIGNING_CONTEXT = "WakeMesh/WM1/membership".encodeToByteArray() + 0

/** Signature check of the security layer. WM/1 itself contains no cryptography. */
fun interface SignatureVerifier {
    /** A [GeneralSecurityException] means the same as false. */
    fun verify(publicKey: ByteString, message: ByteArray, signature: ByteString): Boolean
}

/**
 * What a node already trusts before it reads a document. The key comes from pairing or from the previous
 * accepted composition ([VerifiedMembership.nextTrust]), never from the document that is being checked.
 */
data class MembershipTrust(val groupId: String, val ownerId: String, val ownerSignKey: ByteString)

sealed interface MembershipResult {
    data class Verified(val membership: VerifiedMembership) : MembershipResult

    /** [WireErrorCode.UNTRUSTED] when the signature, the group or the owner is not the expected one. */
    data class Rejected(val error: WireError) : MembershipResult
}

enum class MembershipOrder {
    /** Apply it. */
    NEWER,

    /** Already in force. */
    SAME,

    /** Keep the current composition and send it back to the sender. */
    OLDER,

    /** The owner signed two documents with one epoch. Keep the current one and report the error. */
    CONFLICT,
}

/**
 * A composition whose owner signature has been checked. [verify] is the only way to get one, so code
 * that needs a trusted composition must ask for this type and not for [MembershipDocument].
 */
class VerifiedMembership private constructor(
    /** Original bytes and signature. Store and forward this message, not [document]. */
    val message: Membership,
    val document: MembershipDocument,
) {
    /** Trust for the next document. The owner may have replaced its key in this one. */
    val nextTrust: MembershipTrust
        get() = MembershipTrust(
            document.groupId,
            document.ownerId,
            document.membersList.first { it.deviceId == document.ownerId }.signKey,
        )

    fun orderAfter(current: VerifiedMembership): MembershipOrder = when {
        document.epoch > current.document.epoch -> MembershipOrder.NEWER
        document.epoch < current.document.epoch -> MembershipOrder.OLDER
        message.document == current.message.document -> MembershipOrder.SAME
        else -> MembershipOrder.CONFLICT
    }

    companion object {
        /** Unsigned content is not parsed. The caller compares the epochs with [orderAfter]. */
        fun verify(message: Membership, trust: MembershipTrust, verifier: SignatureVerifier): MembershipResult {
            val error = validateMembership(message)
                ?: untrusted("signature", "is not made by the owner").takeUnless { isSigned(message, trust, verifier) }
            if (error != null) return MembershipResult.Rejected(error)
            val document = try {
                MembershipDocument.parseFrom(message.document)
            } catch (_: InvalidProtocolBufferException) {
                return MembershipResult.Rejected(WireError(WireErrorCode.MALFORMED, "document", "document is not parseable"))
            }
            val problem = validateMembershipDocument(document)
                ?: untrusted("document.group_id", "is another group").takeIf { document.groupId != trust.groupId }
                ?: untrusted("document.owner_id", "is another owner").takeIf { document.ownerId != trust.ownerId }
            return if (problem == null) {
                MembershipResult.Verified(VerifiedMembership(message, document))
            } else {
                MembershipResult.Rejected(problem)
            }
        }

        private fun isSigned(message: Membership, trust: MembershipTrust, verifier: SignatureVerifier): Boolean = try {
            verifier.verify(trust.ownerSignKey, membershipSigningInput(message.document), message.signature)
        } catch (_: GeneralSecurityException) {
            false
        }

        private fun untrusted(field: String, problem: String) = WireError(WireErrorCode.UNTRUSTED, field, problem)
    }
}

/** Bytes that the owner signs. The prefix keeps a signature of a frame from fitting a document. */
fun membershipSigningInput(document: ByteString): ByteArray = SIGNING_CONTEXT + document.toByteArray()

/** Serializes a new composition for signing. Applies the same rules as [VerifiedMembership.verify]. */
fun encodeMembershipDocument(document: MembershipDocument): EncodeResult {
    val bytes = document.toByteString()
    val error = validateMembershipDocument(document) ?: checkBytes(bytes, 1..Wm1.MAX_MEMBERSHIP_BYTES, "document")
    return if (error == null) EncodeResult.Encoded(bytes.toByteArray()) else EncodeResult.Rejected(error)
}

/** Rights that this version understands. The others grant nothing. */
val Member.knownRights: Set<MemberRight>
    get() = rightsList.mapNotNull { wireValueOrNull<MemberRight>(it) }.toSet()
