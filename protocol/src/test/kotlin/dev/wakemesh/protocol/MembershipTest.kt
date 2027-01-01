package dev.wakemesh.protocol

import com.google.protobuf.ByteString
import dev.wakemesh.protocol.fixtures.FUTURE_FIELD
import dev.wakemesh.protocol.fixtures.Scenario
import dev.wakemesh.protocol.v1.Member
import dev.wakemesh.protocol.v1.Membership
import dev.wakemesh.protocol.v1.MembershipDocument
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import kotlin.random.Random
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory

private const val CLOUD_ROUTE = "3f0c7a52-90de-4b1c-8a6f-5d2e71b9c048"

class MembershipTest {
    private val codec = WireCodec()
    private val owner = keyPair()
    private val trust = MembershipTrust(Scenario.GROUP, Scenario.P, spki(owner))

    /** The scheme of ADR-004. It throws on a badly formed signature, as the platform does. */
    private val ecdsa = SignatureVerifier { publicKey, message, signature ->
        Signature.getInstance("SHA256withECDSA").run {
            initVerify(KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(publicKey.toByteArray())))
            update(message)
            verify(signature.toByteArray())
        }
    }
    private val acceptAll = SignatureVerifier { _, _, _ -> true }

    private fun keyPair(): KeyPair =
        KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()

    private fun spki(keys: KeyPair): ByteString = ByteString.copyFrom(keys.public.encoded)

    private fun document(epoch: Long = 2, ownerKeys: KeyPair = owner): MembershipDocument.Builder =
        Scenario.membershipDocument(epoch).apply { setMembers(0, getMembers(0).toBuilder().setSignKey(spki(ownerKeys))) }

    private fun sign(document: ByteString, keys: KeyPair = owner): Membership {
        val signature = Signature.getInstance("SHA256withECDSA").run {
            initSign(keys.private)
            update(membershipSigningInput(document))
            sign()
        }
        return Membership.newBuilder().setDocument(document).setSignature(ByteString.copyFrom(signature)).build()
    }

    private fun signed(document: MembershipDocument.Builder, keys: KeyPair = owner) = sign(document.build().toByteString(), keys)

    private fun verified(message: Membership, by: MembershipTrust = trust): VerifiedMembership =
        assertInstanceOf(MembershipResult.Verified::class.java, VerifiedMembership.verify(message, by, ecdsa)).membership

    private fun refused(message: Membership, by: MembershipTrust = trust, verifier: SignatureVerifier = ecdsa): WireError =
        assertInstanceOf(MembershipResult.Rejected::class.java, VerifiedMembership.verify(message, by, verifier)).error

    @Test
    fun `an owner signature over the original bytes is accepted`() {
        val encoded = assertInstanceOf(EncodeResult.Encoded::class.java, encodeMembershipDocument(document().build()))
        val message = sign(ByteString.copyFrom(encoded.bytes))
        val result = verified(message)
        assertEquals(document().build(), result.document)
        assertEquals(message, result.message)
        assertEquals(setOf(MemberRight.CONTROL_ACTIVE), result.document.getMembers(1).knownRights)
    }

    @Test
    fun `any member forwards the document without changing it`() {
        val unusual = document().build().toByteString().concat(futureField())
        val message = sign(unusual)
        val atB = codec.accepted(codec.encoded(Payload.Membership(message))).payload as Payload.Membership
        val toO = Samples.header.copy(senderId = Scenario.B, recipientId = Scenario.O, messageId = Scenario.messageId(200))
        val atO = codec.accepted(codec.encoded(Payload.Membership(verified(atB.message).message), toO)).payload as Payload.Membership
        assertArrayEquals(unusual.toByteArray(), atO.message.document.toByteArray())
        assertEquals(2, verified(atO.message).document.epoch)
    }

    @Test
    fun `a changed document or signature is not trusted`() {
        val message = signed(document())
        val bytes = message.document.toByteArray()
        for (at in bytes.indices) {
            val changed = bytes.copyOf().also { it[at] = (it[at].toInt() xor 1).toByte() }
            val error = refused(message.toBuilder().setDocument(ByteString.copyFrom(changed)).build())
            assertError(WireErrorCode.UNTRUSTED, "signature", error)
        }
        val garbage = refused(message.toBuilder().setSignature(Scenario.key(1, 70)).build())
        assertError(WireErrorCode.UNTRUSTED, "signature", garbage)
        assertEquals(AckReason.FORBIDDEN, garbage.copy(messageId = Scenario.messageId(1)).ackReason)
    }

    @Test
    fun `the key inside the document is not a reason to trust it`() {
        val attacker = keyPair()
        assertError(WireErrorCode.UNTRUSTED, "signature", refused(signed(document(ownerKeys = attacker), attacker)))
    }

    @Test
    fun `a signature of other data does not fit a document`() {
        val bytes = document().build().toByteString()
        val signature = Signature.getInstance("SHA256withECDSA").run {
            initSign(owner.private)
            update(bytes.toByteArray())
            sign()
        }
        val message = Membership.newBuilder().setDocument(bytes).setSignature(ByteString.copyFrom(signature)).build()
        assertError(WireErrorCode.UNTRUSTED, "signature", refused(message))
    }

    @Test
    fun `another group or owner is refused even with a valid signature`() {
        assertError(WireErrorCode.UNTRUSTED, "document.group_id", refused(signed(document().setGroupId(Samples.OTHER_ALARM))))
        assertError(WireErrorCode.UNTRUSTED, "document.owner_id", refused(signed(document().setOwnerId(Scenario.B))))
    }

    @Test
    fun `a new owner key is trusted only through the document that introduces it`() {
        val next = keyPair()
        val rotation = signed(document(3, next))
        val later = signed(document(4, next), next)
        assertError(WireErrorCode.UNTRUSTED, "signature", refused(later))
        assertEquals(4, verified(later, verified(rotation).nextTrust).document.epoch)
    }

    @Test
    fun `the larger epoch wins and two documents of one epoch are a conflict`() {
        val current = verified(signed(document(2)))
        fun order(document: MembershipDocument.Builder) = verified(signed(document)).orderAfter(current)
        assertEquals(MembershipOrder.NEWER, order(document(3)))
        assertEquals(MembershipOrder.OLDER, order(document(1)))
        // ECDSA signatures of the same document differ.
        assertEquals(MembershipOrder.SAME, order(document(2)))
        assertEquals(MembershipOrder.CONFLICT, order(document(2).removeMembers(2)))
    }

    private fun invalid(name: String, field: String, change: MembershipDocument.Builder.() -> Unit): DynamicTest =
        dynamicTest("$field: $name") {
            val document = document().apply(change).build()
            assertError(WireErrorCode.INVALID_FIELD, field, refused(sign(document.toByteString())))
            val encoded = assertInstanceOf(EncodeResult.Rejected::class.java, encodeMembershipDocument(document))
            assertError(WireErrorCode.INVALID_FIELD, field, encoded.error)
        }

    private fun MembershipDocument.Builder.second(change: Member.Builder.() -> Unit) =
        setMembers(1, getMembers(1).toBuilder().apply(change))

    @TestFactory
    fun `document fields`() = listOf(
        invalid("missing", "document.group_id") { clearGroupId() },
        invalid("zero", "document.epoch") { setEpoch(0) },
        invalid("over 2^63", "document.epoch") { setEpoch(-1) },
        invalid("alias", "document.owner_id") { setOwnerId("P") },
        invalid("not a member", "document.owner_id") { removeMembers(0) },
        invalid("none", "document.members") { clearMembers() },
        invalid("repeated", "document.members") { addMembers(Scenario.member(Scenario.B, "OFFICE", 10)) },
        invalid("too many", "document.members") {
            repeat(Wm1.MAX_MEMBERS) { addMembers(Scenario.member(Scenario.messageId(it), "OFFICE", 10)) }
        },
        invalid("alias", "document.members[1].device_id") { second { setDeviceId("B") } },
        invalid("missing", "document.members[1].role") { second { clearRole() } },
        invalid("lower case", "document.members[1].rights") { second { addRights("admin") } },
        invalid("repeated", "document.members[1].rights") { second { addRights("CONTROL_ACTIVE") } },
        invalid("too many", "document.members[1].rights") { second { repeat(Wm1.MAX_RIGHTS) { addRights("R$it") } } },
        invalid("missing", "document.members[1].tls_key") { second { clearTlsKey() } },
        invalid("short", "document.members[1].sign_key") { second { setSignKey(Scenario.key(1, 31)) } },
        invalid("long", "document.members[1].hpke_key") { second { setHpkeKey(Scenario.key(1, Wm1.MAX_PUBLIC_KEY_BYTES + 1)) } },
        invalid("key of another member", "document.members") { second { setTlsKey(getMembers(2).tlsKey) } },
        invalid("one key for two purposes", "document.members") { second { setTlsKey(signKey) } },
        invalid("upper case", "document.cloud_route") { setCloudRoute(CLOUD_ROUTE.uppercase()) },
        invalid("the id of the group", "document.cloud_route") { setCloudRoute(groupId) },
    )

    @Test
    fun `the address at the relay is optional and comes with the composition`() {
        assertEquals("", verified(signed(document())).document.cloudRoute)
        assertEquals(CLOUD_ROUTE, verified(signed(document().setCloudRoute(CLOUD_ROUTE))).document.cloudRoute)
    }

    @Test
    fun `an unknown role or right does not block a revocation and grants nothing`() {
        val document = document().second { setRole("KITCHEN").addRights("FUTURE_RIGHT") }
        val member = verified(signed(document)).document.getMembers(1)
        assertEquals(setOf(MemberRight.CONTROL_ACTIVE), member.knownRights)
        assertEquals(null, wireValueOrNull<DeviceRole>(member.role))
    }

    @Test
    fun `signed garbage is malformed`() {
        assertError(WireErrorCode.MALFORMED, "document", refused(sign(ByteString.copyFrom(byteArrayOf(0x0a, 0x7f)))))
    }

    @Test
    fun `size is checked before the signature`() {
        val failing = SignatureVerifier { _, _, _ -> error("must not be called") }
        val huge = Scenario.membership(Scenario.key(0, Wm1.MAX_MEMBERSHIP_BYTES + 1))
        assertError(WireErrorCode.INVALID_FIELD, "document", refused(huge, verifier = failing))
    }

    @Test
    fun `the largest group fits into an envelope that leaves room for protection`() {
        // X-Wing keys are the largest that ADR-004 considers.
        val document = MembershipDocument.newBuilder().setGroupId(Scenario.GROUP).setEpoch(Long.MAX_VALUE).setOwnerId(Scenario.messageId(0))
        repeat(Wm1.MAX_MEMBERS) {
            val key = Scenario.key(0, 91).toByteArray()
            fun unique(purpose: Int, size: Int) =
                ByteString.copyFrom(key.copyOf(size).also { bytes -> bytes[0] = it.toByte(); bytes[1] = purpose.toByte() })
            document.addMembers(
                Member.newBuilder().setDeviceId(Scenario.messageId(it)).setRole("BEDROOM").addRights("CONTROL_ACTIVE")
                    .setTlsKey(unique(1, 91)).setSignKey(unique(2, 91)).setHpkeKey(unique(3, 1216)),
            )
        }
        assertInstanceOf(EncodeResult.Encoded::class.java, encodeMembershipDocument(document.build()))
        val message = Membership.newBuilder()
            .setDocument(Scenario.key(0, Wm1.MAX_MEMBERSHIP_BYTES))
            .setSignature(Scenario.key(0, Wm1.MAX_SIGNATURE_BYTES))
            .build()
        val frame = codec.encoded(Payload.Membership(message))
        assertTrue(frame.size <= Wm1.MAX_ENVELOPE_BYTES, "${frame.size}")
    }

    @Test
    fun `mutated documents never throw and never break the rules`() {
        val random = Random(20261231)
        val source = document().build().toByteArray()
        var accepted = 0
        repeat(100_000) { iteration ->
            val bytes = source.copyOf(if (iteration % 4 == 0) random.nextInt(source.size) else source.size)
            repeat(random.nextInt(1, 4)) { if (bytes.isNotEmpty()) bytes[random.nextInt(bytes.size)] = random.nextInt().toByte() }
            val message = Scenario.membership(ByteString.copyFrom(bytes))
            val result = VerifiedMembership.verify(message, trust, acceptAll)
            if (result is MembershipResult.Verified) {
                accepted++
                val document = result.membership.document
                assertTrue(document.epoch > 0 && document.membersList.any { it.deviceId == Scenario.P })
                assertEquals(message.document, result.membership.message.document)
            }
        }
        assertTrue(accepted in 1 until 100_000, "both outcomes must be reached, accepted=$accepted")
    }

    private fun futureField(): ByteString {
        val value = "future".encodeToByteArray()
        val tag = FUTURE_FIELD shl 3 or 2
        return ByteString.copyFrom(byteArrayOf((tag and 0x7f or 0x80).toByte(), (tag shr 7).toByte(), value.size.toByte()) + value)
    }
}
