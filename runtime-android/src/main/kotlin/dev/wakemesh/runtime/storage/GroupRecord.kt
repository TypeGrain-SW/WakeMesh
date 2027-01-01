package dev.wakemesh.runtime.storage

import com.google.protobuf.ByteString
import com.google.protobuf.InvalidProtocolBufferException
import dev.wakemesh.channel.EcdsaP256Verifier
import dev.wakemesh.domain.model.DeviceId
import dev.wakemesh.domain.model.Household
import dev.wakemesh.protocol.MemberRight
import dev.wakemesh.protocol.MembershipResult
import dev.wakemesh.protocol.MembershipTrust
import dev.wakemesh.protocol.VerifiedMembership
import dev.wakemesh.protocol.knownRights
import dev.wakemesh.protocol.v1.Membership

/**
 * The signed composition in force, as it was received, and the [trust] that it was checked with. It is only
 * bytes here: when it cannot be read any more, the alarms still load. Ask [verified] before every use.
 */
data class GroupRecord(val trust: MembershipTrust, val message: ByteString) {
    /** Null when the record is damaged. */
    fun verified(): VerifiedMembership? {
        val parsed = try {
            Membership.parseFrom(message)
        } catch (_: InvalidProtocolBufferException) {
            return null
        }
        return (VerifiedMembership.verify(parsed, trust, EcdsaP256Verifier) as? MembershipResult.Verified)?.membership
    }

    companion object {
        fun of(membership: VerifiedMembership, trust: MembershipTrust) =
            GroupRecord(trust, membership.message.toByteString())
    }
}

/**
 * The owner has replaced its signing key and one device has not confirmed it yet (ADR-007).
 *
 * @property last the last composition that the device may know. Only the previous key in it can reach the device.
 * @property next the first composition with the new key, signed with the previous one
 */
data class KeyChange(val last: GroupRecord, val next: GroupRecord)

/** What the engine needs to know about a composition: no keys and no roles. */
fun VerifiedMembership.toHousehold() = Household(
    ownerId = DeviceId(document.ownerId),
    membershipEpoch = document.epoch,
    members = document.membersList.map { DeviceId(it.deviceId) }.toSet(),
    controllers = document.membersList.filter { MemberRight.CONTROL_ACTIVE in it.knownRights }
        .map { DeviceId(it.deviceId) }.toSet(),
)
