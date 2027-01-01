package dev.wakemesh.channel.pairing

import com.google.protobuf.ByteString
import dev.wakemesh.channel.EcdsaP256Verifier
import dev.wakemesh.channel.FrameSigner
import dev.wakemesh.protocol.EncodeResult
import dev.wakemesh.protocol.MemberRight
import dev.wakemesh.protocol.DeviceRole
import dev.wakemesh.protocol.MembershipResult
import dev.wakemesh.protocol.MembershipTrust
import dev.wakemesh.protocol.VerifiedMembership
import dev.wakemesh.protocol.WireError
import dev.wakemesh.protocol.encodeMembershipDocument
import dev.wakemesh.protocol.membershipSigningInput
import dev.wakemesh.protocol.v1.Member
import dev.wakemesh.protocol.v1.Membership
import dev.wakemesh.protocol.v1.MembershipDocument

/** Public half of a node. The keys come from its own store, or from the connection and the exchange. */
data class NodeIdentity(
    val deviceId: String,
    val tlsKey: ByteString,
    val signKey: ByteString,
    val hpkeKey: ByteString,
) {
    fun asMember(role: DeviceRole, rights: Set<MemberRight> = emptySet()): Member = Member.newBuilder()
        .setDeviceId(deviceId)
        .setRole(role.name)
        .addAllRights(rights.map { it.name }.sorted())
        .setTlsKey(tlsKey)
        .setSignKey(signKey)
        .setHpkeKey(hpkeKey)
        .build()
}

/** The composition would break WM/1, for example it is full or two members share a key. */
class CompositionException(val error: WireError) : Exception(error.toString())

/** The new station has the `deviceId` of a member. It may be that station after a reset, or a device that pretends. */
class MemberExistsException(val existing: Member) : Exception("the station is a member already")

/** The phone as the only author of compositions (R2). */
class GroupOwner(private val self: NodeIdentity, private val signer: FrameSigner) {
    /**
     * A new group with one station. [epoch] must be larger than every epoch this node has used before.
     *
     * @throws CompositionException
     * @throws java.security.GeneralSecurityException when the key store does not sign
     */
    fun found(groupId: String, epoch: Long, station: Member): VerifiedMembership =
        sign(groupId, epoch, listOf(self.asMember(DeviceRole.PHONE), station), cloudRoute = "")

    /**
     * The next composition.
     *
     * @param mayReplace the owner was told that the member with this `deviceId` loses its place, and agreed
     * @throws MemberExistsException
     */
    fun add(current: VerifiedMembership, station: Member, mayReplace: Boolean): VerifiedMembership {
        val document = current.document
        require(document.ownerId == self.deviceId && station.deviceId != self.deviceId) { "not our composition" }
        val (same, others) = document.membersList.partition { it.deviceId == station.deviceId }
        if (same.isNotEmpty() && !mayReplace) throw MemberExistsException(same.single())
        return next(document, others + station)
    }

    /**
     * The next composition, without [deviceId]. The owner itself may be the only one left.
     *
     * @throws IllegalArgumentException when it is not a station of this group
     */
    fun remove(current: VerifiedMembership, deviceId: String): VerifiedMembership {
        val document = current.document
        require(document.ownerId == self.deviceId && deviceId != self.deviceId) { "not our composition" }
        val others = document.membersList.filter { it.deviceId != deviceId }
        require(others.size < document.membersCount) { "not a member" }
        return next(document, others)
    }

    /**
     * The next composition, with [signKey] as the signing key of the owner. It is signed with the previous key, which
     * the stations know. From then on only a [GroupOwner] with the new key makes compositions that they accept.
     *
     * @throws CompositionException also when a member has this key already
     */
    fun replaceSignKey(current: VerifiedMembership, signKey: ByteString): VerifiedMembership {
        val document = current.document
        require(document.ownerId == self.deviceId && signKey != self.signKey) { "not our composition or the same key" }
        val members = document.membersList.map { if (it.deviceId == self.deviceId) it.toBuilder().setSignKey(signKey).build() else it }
        return next(document, members)
    }

    /**
     * The next composition, with [route] as the address of the group at the relay. Null turns the cloud off for
     * every member that gets it.
     *
     * @throws CompositionException when [route] is not a UUID or is the id of the group
     */
    fun useCloud(current: VerifiedMembership, route: String?): VerifiedMembership {
        val document = current.document
        require(document.ownerId == self.deviceId && route.orEmpty() != document.cloudRoute) { "not our composition or no change" }
        return next(document, document.membersList, route.orEmpty())
    }

    private fun next(document: MembershipDocument, members: List<Member>, cloudRoute: String = document.cloudRoute) =
        sign(document.groupId, document.epoch + 1, members, cloudRoute)

    private fun sign(groupId: String, epoch: Long, members: List<Member>, cloudRoute: String): VerifiedMembership {
        val document = MembershipDocument.newBuilder()
            .setGroupId(groupId).setEpoch(epoch).setOwnerId(self.deviceId).addAllMembers(members)
            .setCloudRoute(cloudRoute).build()
        val bytes = when (val encoded = encodeMembershipDocument(document)) {
            is EncodeResult.Encoded -> ByteString.copyFrom(encoded.bytes)
            is EncodeResult.Rejected -> throw CompositionException(encoded.error)
        }
        val signature = ByteString.copyFrom(signer.sign(membershipSigningInput(bytes)))
        val message = Membership.newBuilder().setDocument(bytes).setSignature(signature).build()
        // Everything that leaves the phone goes through the same check as at the receiver.
        val trust = MembershipTrust(groupId, self.deviceId, self.signKey)
        return when (val result = VerifiedMembership.verify(message, trust, EcdsaP256Verifier)) {
            is MembershipResult.Verified -> result.membership
            is MembershipResult.Rejected -> throw CompositionException(result.error)
        }
    }
}
