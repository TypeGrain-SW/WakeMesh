package dev.wakemesh.channel

import com.google.crypto.tink.KeysetHandle
import com.google.protobuf.ByteString
import dev.wakemesh.protocol.EncodeResult
import dev.wakemesh.protocol.EpochCheck
import dev.wakemesh.protocol.Freshness
import dev.wakemesh.protocol.WireCodec
import dev.wakemesh.protocol.WireErrorCode
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.security.GeneralSecurityException
import java.security.KeyStoreException
import java.security.ProviderException
import kotlin.random.Random

class SecureFrameTest {
    private val frame = seal().frame()

    private fun refusal(result: OpenResult) = assertInstanceOf(OpenResult.Rejected::class.java, result)

    private fun ByteArray.flipped(index: Int) = copyOf().also { it[index] = (it[index].toInt() xor 1).toByte() }

    /** Signs whatever header and content the test wants, as a dishonest member could. */
    private fun forged(
        header: FrameHeader = FrameHeader(GROUP, bedroom.id, office.id, 2),
        plaintext: ByteArray = (WireCodec().encode(envelope(), delete) as EncodeResult.Encoded).bytes,
        info: ByteArray = header.context(),
        signer: FrameSigner = bedroom.signer,
        label: ByteArray = header.context(),
    ): ByteArray {
        val sealed = Hpke.seal(office.hpke.publicKey, plaintext, info)
        return writeFrame(header, signer.sign(label + sealed), sealed)
    }

    @Test
    fun `the recipient reads the message of a member`() {
        val opened = assertInstanceOf(OpenResult.Opened::class.java, open(frame))
        assertEquals(delete, opened.message.payload)
        assertEquals(bedroom.id, opened.message.envelope.senderId)
        assertEquals(EpochCheck.CURRENT, opened.epoch)
        assertEquals(Freshness.FRESH, opened.freshness)
    }

    @Test
    fun `the overhead stays within the limit of the ADR`() {
        val plaintext = (WireCodec().encode(envelope(), delete) as EncodeResult.Encoded).bytes
        assertTrue(frame.size - plaintext.size <= 180)
        assertFalse(String(frame, Charsets.ISO_8859_1).contains("30000000-0000"))
    }

    @Test
    fun `a change of any byte is refused`() {
        for (index in frame.indices) {
            val refused = refusal(open(frame.flipped(index)))
            assertEquals(null, refused.senderId, "byte $index must not lead to an answer")
        }
    }

    @Test
    fun `each header field has its own refusal`() {
        assertEquals(FrameRefusal.UNSUPPORTED_VERSION, refusal(open(frame.flipped(0))).refusal)
        assertEquals(FrameRefusal.UNSUPPORTED_VERSION, refusal(open(frame.flipped(1))).refusal)
        assertEquals(FrameRefusal.NOT_FOR_US, refusal(open(frame.flipped(2))).refusal)
        assertEquals(FrameRefusal.UNKNOWN_SENDER, refusal(open(frame.flipped(18))).refusal)
        assertEquals(FrameRefusal.NOT_FOR_US, refusal(open(frame.flipped(34))).refusal)
        assertEquals(FrameRefusal.SIGNATURE, refusal(open(frame.flipped(57))).refusal)
        assertEquals(FrameRefusal.SIGNATURE, refusal(open(frame.flipped(frame.lastIndex))).refusal)
    }

    @Test
    fun `a cut or extended frame is refused`() {
        for (size in frame.indices) refusal(open(frame.copyOf(size)))
        refusal(open(frame + 0))
    }

    @Test
    fun `random bytes never throw`() {
        val random = Random(1)
        repeat(20_000) { refusal(open(random.nextBytes(random.nextInt(400)))) }
        repeat(20_000) {
            val size = random.nextInt(frame.size)
            refusal(open(frame.copyOf(size) + random.nextBytes(random.nextInt(1, 200))))
        }
    }

    @Test
    fun `another member cannot read or accept the frame`() {
        assertEquals(FrameRefusal.NOT_FOR_US, refusal(open(frame, by = phone)).refusal)
        // Even with the name of the recipient, but without its key.
        val thief = FrameOpener(office.id, phone.hpke, WireCodec()).open(frame, composition(), NOW)
        assertEquals(FrameRefusal.DECRYPTION, refusal(thief).refusal)
    }

    @Test
    fun `a member cannot speak for another one`() {
        val header = FrameHeader(GROUP, phone.id, office.id, 2)
        assertEquals(FrameRefusal.SIGNATURE, refusal(open(forged(header))).refusal)
        // The header is honest and the envelope is not.
        val plaintext = (WireCodec().encode(envelope(phone.id), delete) as EncodeResult.Encoded).bytes
        val refused = refusal(open(forged(plaintext = plaintext)))
        assertEquals(FrameRefusal.HEADER_MISMATCH, refused.refusal)
        assertEquals(bedroom.id, refused.senderId)
    }

    @Test
    fun `every field of the envelope must equal the header`() {
        val others = listOf(
            envelope(epoch = 3),
            envelope(recipient = phone.id),
            envelope(group = "10000000-0000-4000-8000-000000000002"),
        )
        for (other in others) {
            val plaintext = (WireCodec().encode(other, delete) as EncodeResult.Encoded).bytes
            assertEquals(FrameRefusal.HEADER_MISMATCH, refusal(open(forged(plaintext = plaintext))).refusal)
        }
    }

    @Test
    fun `content sealed for another header is refused`() {
        val other = FrameHeader(GROUP, bedroom.id, office.id, 1).context()
        assertEquals(FrameRefusal.DECRYPTION, refusal(open(forged(info = other))).refusal)
    }

    @Test
    fun `a signature made for something else does not fit a frame`() {
        val label = "WakeMesh/WM1/membership".encodeToByteArray() + 0
        assertEquals(FrameRefusal.SIGNATURE, refusal(open(forged(label = label))).refusal)
    }

    @Test
    fun `a node does not accept its own frames`() {
        val header = FrameHeader(GROUP, office.id, office.id, 2)
        assertEquals(FrameRefusal.UNKNOWN_SENDER, refusal(open(forged(header, signer = office.signer))).refusal)
    }

    @Test
    fun `a revoked node is refused and is not answered`() {
        val without = composition(epoch = 3, members = listOf(phone.member(), office.member()))
        assertEquals(OpenResult.Rejected(FrameRefusal.UNKNOWN_SENDER), open(frame, members = without))
        assertEquals(
            SealResult.Rejected(SealRefusal.UNKNOWN_RECIPIENT),
            seal(phone, envelope(phone.id, bedroom.id, 3), members = without),
        )
    }

    @Test
    fun `another epoch only allows the exchange of compositions`() {
        val current = composition(epoch = 3)
        val action = assertInstanceOf(OpenResult.Opened::class.java, open(frame, members = current))
        assertEquals(EpochCheck.WRONG_EPOCH, action.epoch)
        val greeting = assertInstanceOf(OpenResult.Opened::class.java, open(seal(payload = hello).frame(), members = current))
        assertEquals(EpochCheck.EXCHANGE_ONLY, greeting.epoch)
    }

    @Test
    fun `an expired message is reported as expired`() {
        val opened = assertInstanceOf(OpenResult.Opened::class.java, open(frame, now = NOW + 60_000))
        assertEquals(Freshness.EXPIRED, opened.freshness)
    }

    @Test
    fun `broken content keeps the sender for the answer`() {
        val refused = refusal(open(forged(plaintext = byteArrayOf(1, 2, 3))))
        assertEquals(FrameRefusal.CONTENT, refused.refusal)
        assertEquals(bedroom.id, refused.senderId)
        assertEquals(WireErrorCode.MALFORMED, refused.error?.code)
    }

    @Test
    fun `the largest frame is read and one byte more is not`() {
        val header = FrameHeader(GROUP, bedroom.id, office.id, 2)
        // The length of a DER signature varies, so take the size that gives exactly the limit.
        val largest = generateSequence {
            forged(header, ByteArray(SecureFrame.MAX_BYTES - SecureFrame.HEADER_BYTES - 2 - 71 - SecureFrame.HPKE_OVERHEAD_BYTES))
        }.first { it.size == SecureFrame.MAX_BYTES }
        val read = refusal(open(largest))
        assertEquals(FrameRefusal.CONTENT, read.refusal)
        assertEquals(WireErrorCode.TOO_LARGE, read.error?.code)
        assertEquals(FrameRefusal.TOO_LARGE, refusal(open(largest + 0)).refusal)
    }

    @Test
    fun `a frame is opened with the previous key after a rotation`() {
        val next = HpkeKeys.generate()
        val both = KeysetHandle.newBuilder(next.keyset)
            .addEntry(KeysetHandle.importKey(office.hpke.keyset.primary.key).withRandomId())
            .build()
        val rotated = HpkeKeys(both)
        assertEquals(next.publicKey, rotated.publicKey)
        val opener = FrameOpener(office.id, rotated, WireCodec())
        assertInstanceOf(OpenResult.Opened::class.java, opener.open(frame, composition(), NOW))
        val members = composition(members = listOf(phone.member(), bedroom.member(), office.member(next.publicKey)))
        assertInstanceOf(OpenResult.Opened::class.java, opener.open(seal(members = members).frame(), members, NOW))
    }

    @Test
    fun `the sealer refuses what does not belong to the composition`() {
        val wrong = SealResult.Rejected(SealRefusal.WRONG_COMPOSITION)
        assertEquals(wrong, seal(header = envelope(phone.id)))
        assertEquals(wrong, seal(members = composition(epoch = 3)))
        assertEquals(wrong, seal(header = envelope(group = "10000000-0000-4000-8000-000000000002")))
        assertEquals(SealResult.Rejected(SealRefusal.UNKNOWN_RECIPIENT), seal(header = envelope(recipient = bedroom.id)))
        val expired = envelope().copy(expiresUtcMs = NOW - 1)
        assertEquals(SealRefusal.CONTENT, (seal(header = expired) as SealResult.Rejected).refusal)
    }

    @Test
    fun `an unusable key of the recipient is reported`() {
        // A point of low order gives a shared secret that everyone knows.
        val members = composition(members = listOf(bedroom.member(), phone.member(), office.member(ByteString.copyFrom(ByteArray(32)))))
        assertEquals(SealResult.Rejected(SealRefusal.RECIPIENT_KEY), seal(members = members))
    }

    @Test
    fun `a fault of the key store does not crash the sender`() {
        for (fault in listOf(KeyStoreException("locked"), ProviderException("gone"))) {
            val sealer = FrameSealer(bedroom.id, { throw fault }, WireCodec())
            assertEquals(SealResult.Rejected(SealRefusal.SIGNING), sealer.seal(envelope(), delete, composition()))
        }
    }

    @Test
    fun `only a P-256 key verifies`() {
        val message = byteArrayOf(1)
        val signature = ByteString.copyFrom(bedroom.signer.sign(message))
        assertTrue(EcdsaP256Verifier.verify(bedroom.signKey, message, signature))
        assertFalse(EcdsaP256Verifier.verify(office.signKey, message, signature))
        val others = listOf(ByteString.EMPTY, ByteString.copyFrom(ecKeyPair("secp384r1").public.encoded), office.hpke.publicKey)
        for (key in others) {
            assertThrows<GeneralSecurityException> { EcdsaP256Verifier.verify(key, message, signature) }
        }
    }

    @Test
    fun `keys and content are not printed`() {
        assertEquals("HpkeKeys(size=1)", office.hpke.toString())
        assertEquals("Opened(kind=ALARM_DELETE, epoch=CURRENT, freshness=FRESH)", open(frame).toString())
    }

    @Test
    fun `the context has a fixed layout`() {
        val header = FrameHeader(GROUP, bedroom.id, office.id, 0x0102030405060708)
        val expected = "WakeMesh/WM1/e2e".encodeToByteArray() + byteArrayOf(0, 1, 1) +
            hex(GROUP.replace("-", "")) + hex(bedroom.id.replace("-", "")) + hex(office.id.replace("-", "")) +
            byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
        assertArrayEquals(expected, header.context())
    }
}
