package dev.wakemesh.protocol

import com.google.protobuf.ByteString
import dev.wakemesh.protocol.v1.Member
import dev.wakemesh.protocol.v1.Membership
import dev.wakemesh.protocol.v1.MembershipDocument

private const val MIN_PUBLIC_KEY_BYTES = 32
private val NAME_PATTERN = Regex("[A-Z][A-Z0-9_]{0,63}")

/** The document stays opaque: its content means nothing until the signature is checked. */
internal fun validateMembership(membership: Membership): WireError? =
    checkBytes(membership.document, 1..Wm1.MAX_MEMBERSHIP_BYTES, "document")
        ?: checkBytes(membership.signature, 1..Wm1.MAX_SIGNATURE_BYTES, "signature")

internal fun validateMembershipDocument(document: MembershipDocument): WireError? =
    checkUuid(document.groupId, "document.group_id")
        ?: checkPositive(document.epoch, "document.epoch")
        ?: checkUuid(document.ownerId, "document.owner_id")
        ?: checkRange(document.membersCount, 1..Wm1.MAX_MEMBERS, "document.members")
        ?: firstError(document.membersList, "document.members", ::member)
        ?: checkUnique(document.membersList.map { it.deviceId }, "document.members")
        // A shared key would let one device pass for another or be used for two purposes.
        ?: checkUnique(document.membersList.flatMap { listOf(it.tlsKey, it.signKey, it.hpkeKey) }, "document.members")
        ?: ensure(document.membersList.any { it.deviceId == document.ownerId }, "document.owner_id", "is not a member")
        ?: if (document.cloudRoute.isEmpty()) null else cloudRoute(document)

/** The id of the group is visible in the local network, so it must not open the relay. */
private fun cloudRoute(document: MembershipDocument): WireError? =
    checkUuid(document.cloudRoute, "document.cloud_route")
        ?: ensure(document.cloudRoute != document.groupId, "document.cloud_route", "is the id of the group")

// Unknown roles and rights are accepted: refusing them would also refuse the revocation in the same document.
private fun member(member: Member, field: String): WireError? =
    checkUuid(member.deviceId, "$field.device_id")
        ?: ensure(NAME_PATTERN.matches(member.role), "$field.role", "is badly formed")
        ?: ensure(member.rightsCount <= Wm1.MAX_RIGHTS, "$field.rights", "has too many items")
        ?: ensure(member.rightsList.all(NAME_PATTERN::matches), "$field.rights", "has a badly formed right")
        ?: checkUnique(member.rightsList, "$field.rights")
        ?: publicKey(member.tlsKey, "$field.tls_key")
        ?: publicKey(member.signKey, "$field.sign_key")
        ?: publicKey(member.hpkeKey, "$field.hpke_key")

/** Only the size. The security layer parses the key. */
private fun publicKey(key: ByteString, field: String) =
    checkBytes(key, MIN_PUBLIC_KEY_BYTES..Wm1.MAX_PUBLIC_KEY_BYTES, field)

internal fun checkBytes(value: ByteString, range: IntRange, field: String): WireError? =
    ensure(value.size() in range, field, "must have $range bytes")
