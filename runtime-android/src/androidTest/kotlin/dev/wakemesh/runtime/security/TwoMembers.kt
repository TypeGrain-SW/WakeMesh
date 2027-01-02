package dev.wakemesh.runtime.security

import com.google.protobuf.ByteString
import dev.wakemesh.channel.EcdsaP256Verifier
import dev.wakemesh.channel.FrameSealer
import dev.wakemesh.channel.SealResult
import dev.wakemesh.protocol.EncodeResult
import dev.wakemesh.protocol.EnvelopeHeader
import dev.wakemesh.protocol.MembershipResult
import dev.wakemesh.protocol.MembershipTrust
import dev.wakemesh.protocol.Payload
import dev.wakemesh.protocol.VerifiedMembership
import dev.wakemesh.protocol.WireCodec
import dev.wakemesh.protocol.encodeMembershipDocument
import dev.wakemesh.protocol.membershipSigningInput
import dev.wakemesh.protocol.v1.AlarmDelete
import dev.wakemesh.protocol.v1.Member
import dev.wakemesh.protocol.v1.Membership
import dev.wakemesh.protocol.v1.MembershipDocument

internal const val GROUP = "10000000-0000-4000-8000-000000000001"
internal const val PHONE = "20000000-0000-4000-8000-000000000001"
internal const val STATION = "20000000-0000-4000-8000-000000000002"
internal const val NOW = 1_800_000_000_000L
internal val DELETE = Payload.AlarmDelete(
    AlarmDelete.newBuilder().setAlarmId("30000000-0000-4000-8000-000000000001").setRevision(3).build(),
)

private fun member(id: String, role: String, keys: NodeKeys): Member = Member.newBuilder()
    .setDeviceId(id).setRole(role)
    .setTlsKey(keys.tlsPublicKey).setSignKey(keys.signKey).setHpkeKey(keys.hpke.publicKey)
    .build()

internal fun composition(phone: NodeKeys, station: NodeKeys): VerifiedMembership {
    val document = MembershipDocument.newBuilder().setGroupId(GROUP).setEpoch(1).setOwnerId(PHONE)
        .addMembers(member(PHONE, "PHONE", phone)).addMembers(member(STATION, "BEDROOM", station)).build()
    val bytes = ByteString.copyFrom((encodeMembershipDocument(document) as EncodeResult.Encoded).bytes)
    val signature = ByteString.copyFrom(phone.signer.sign(membershipSigningInput(bytes)))
    val message = Membership.newBuilder().setDocument(bytes).setSignature(signature).build()
    val trust = MembershipTrust(GROUP, PHONE, phone.signKey)
    return (VerifiedMembership.verify(message, trust, EcdsaP256Verifier) as MembershipResult.Verified).membership
}

/** [DELETE] from the phone to the station. */
internal fun sealedDelete(phone: NodeKeys, members: VerifiedMembership): ByteArray {
    val header = EnvelopeHeader(GROUP, PHONE, STATION, "40000000-0000-4000-8000-000000000001", 1, NOW, NOW + 60_000)
    return (FrameSealer(PHONE, phone.signer, WireCodec()).seal(header, DELETE, members) as SealResult.Sealed).frame
}
