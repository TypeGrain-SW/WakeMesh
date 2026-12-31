package dev.wakemesh.channel

import com.google.protobuf.ByteString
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
import dev.wakemesh.protocol.v1.Hello
import dev.wakemesh.protocol.v1.Member
import dev.wakemesh.protocol.v1.Membership
import dev.wakemesh.protocol.v1.MembershipDocument
import dev.wakemesh.protocol.v1.ProtocolVersion
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec

internal const val GROUP = "10000000-0000-4000-8000-000000000001"
internal const val NOW = 1_800_000_000_000L

internal fun ecKeyPair(curve: String = "secp256r1"): KeyPair =
    KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec(curve)) }.generateKeyPair()

/** Keys exist only in memory of the test. */
internal class TestNode(val id: String, val role: String) {
    private val tls = ecKeyPair()
    private val sign = ecKeyPair()
    val hpke: HpkeKeys = HpkeKeys.generate()
    val signKey: ByteString = ByteString.copyFrom(sign.public.encoded)

    val signer = FrameSigner { message ->
        Signature.getInstance("SHA256withECDSA").run {
            initSign(sign.private)
            update(message)
            sign()
        }
    }

    fun member(hpkeKey: ByteString = hpke.publicKey): Member = Member.newBuilder()
        .setDeviceId(id)
        .setRole(role)
        .setTlsKey(ByteString.copyFrom(tls.public.encoded))
        .setSignKey(signKey)
        .setHpkeKey(hpkeKey)
        .build()
}

internal val phone = TestNode("20000000-0000-4000-8000-000000000001", "PHONE")
internal val bedroom = TestNode("20000000-0000-4000-8000-000000000002", "BEDROOM")
internal val office = TestNode("20000000-0000-4000-8000-000000000003", "OFFICE")

internal fun composition(
    epoch: Long = 2,
    members: List<Member> = listOf(phone.member(), bedroom.member(), office.member()),
    group: String = GROUP,
): VerifiedMembership {
    val document = MembershipDocument.newBuilder()
        .setGroupId(group).setEpoch(epoch).setOwnerId(phone.id).addAllMembers(members).build()
    val bytes = ByteString.copyFrom((encodeMembershipDocument(document) as EncodeResult.Encoded).bytes)
    val message = Membership.newBuilder().setDocument(bytes)
        .setSignature(ByteString.copyFrom(phone.signer.sign(membershipSigningInput(bytes)))).build()
    val trust = MembershipTrust(group, phone.id, phone.signKey)
    return (VerifiedMembership.verify(message, trust, EcdsaP256Verifier) as MembershipResult.Verified).membership
}

internal fun envelope(
    sender: String = bedroom.id,
    recipient: String = office.id,
    epoch: Long = 2,
    group: String = GROUP,
) = EnvelopeHeader(group, sender, recipient, "40000000-0000-4000-8000-000000000001", epoch, NOW, NOW + 60_000)

internal val hello = Payload.Hello(
    Hello.newBuilder()
        .addSupportedVersions(ProtocolVersion.newBuilder().setMajor(1))
        .setDeviceRole("BEDROOM").setEpoch(2).build(),
)
internal val delete = Payload.AlarmDelete(
    AlarmDelete.newBuilder().setAlarmId("30000000-0000-4000-8000-000000000001").setRevision(3).build(),
)

internal fun seal(
    from: TestNode = bedroom,
    header: EnvelopeHeader = envelope(from.id),
    payload: Payload = delete,
    members: VerifiedMembership = composition(epoch = header.membershipEpoch),
): SealResult = FrameSealer(from.id, from.signer, WireCodec()).seal(header, payload, members)

internal fun SealResult.frame(): ByteArray = (this as SealResult.Sealed).frame

internal fun open(
    frame: ByteArray,
    by: TestNode = office,
    members: VerifiedMembership = composition(),
    now: Long = NOW,
): OpenResult = FrameOpener(by.id, by.hpke, WireCodec()).open(frame, members, now)
