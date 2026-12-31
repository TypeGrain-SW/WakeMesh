package dev.wakemesh.protocol

import com.google.protobuf.ByteString
import dev.wakemesh.protocol.fixtures.Scenario
import dev.wakemesh.protocol.v1.Ack
import dev.wakemesh.protocol.v1.Envelope
import dev.wakemesh.protocol.v1.OccurrenceAction
import dev.wakemesh.protocol.v1.SnapshotRecord
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory

class WireCodecTest {
    private val codec = WireCodec()
    private val dismiss = Payload.AlarmDismiss(Scenario.action(0))

    private fun raw() = Scenario.rawEnvelope(Samples.header, dismiss)

    @Test
    fun `samples cover every kind`() {
        assertEquals(Kind.entries.toList(), Samples.payloads.map { it.kind })
    }

    @TestFactory
    fun `binary round trip`(): List<DynamicTest> = Samples.payloads.map { payload ->
        dynamicTest(payload.kind.name) {
            val bytes = codec.encoded(payload)
            val decoded = codec.accepted(bytes)
            assertEquals(payload, decoded.payload)
            assertEquals(payload.kind.name, decoded.envelope.kind)
            assertEquals(Samples.header.messageId, decoded.envelope.messageId)
            assertArrayEquals(bytes, decoded.envelope.toByteArray())
        }
    }

    @Test
    fun `field numbers follow the RFC`() {
        assertEquals(
            (1..11).toList(),
            listOf(
                Envelope.MAJOR_FIELD_NUMBER, Envelope.MINOR_FIELD_NUMBER, Envelope.GROUP_ID_FIELD_NUMBER,
                Envelope.SENDER_ID_FIELD_NUMBER, Envelope.RECIPIENT_ID_FIELD_NUMBER, Envelope.MESSAGE_ID_FIELD_NUMBER,
                Envelope.MEMBERSHIP_EPOCH_FIELD_NUMBER, Envelope.SENT_UTC_MS_FIELD_NUMBER,
                Envelope.EXPIRES_UTC_MS_FIELD_NUMBER, Envelope.KIND_FIELD_NUMBER, Envelope.PAYLOAD_FIELD_NUMBER,
            ),
        )
        assertEquals(
            (1..4).toList(),
            listOf(
                OccurrenceAction.OCCURRENCE_ID_FIELD_NUMBER, OccurrenceAction.PLAN_REVISION_FIELD_NUMBER,
                OccurrenceAction.ROUND_FIELD_NUMBER, OccurrenceAction.RESUME_UTC_MS_FIELD_NUMBER,
            ),
        )
        assertEquals(
            (1..5).toList(),
            listOf(
                Ack.IN_REPLY_TO_FIELD_NUMBER, Ack.RESULT_FIELD_NUMBER, Ack.REASON_FIELD_NUMBER,
                Ack.ARMED_UTC_MS_FIELD_NUMBER, Ack.REVISION_FIELD_NUMBER,
            ),
        )
    }

    @Test
    fun `size limit is checked before parsing`() {
        // Zero bytes are malformed protobuf, so MALFORMED would mean the parser was called.
        assertError(WireErrorCode.TOO_LARGE, null, codec.rejected(ByteArray(Wm1.MAX_ENVELOPE_BYTES + 1)))
        assertError(WireErrorCode.MALFORMED, null, codec.rejected(ByteArray(Wm1.MAX_ENVELOPE_BYTES)))
    }

    @Test
    fun `an envelope of the largest size is accepted and one byte more is not`() {
        fun padded(size: Int): ByteArray {
            val valid = raw().build().toByteArray()
            // Field 100 is unknown to WM/1: a tag of two bytes, a length of three and zeros.
            val rest = size - valid.size - 5
            val length = byteArrayOf((rest and 0x7f or 0x80).toByte(), (rest shr 7 and 0x7f or 0x80).toByte(), (rest shr 14).toByte())
            return valid + byteArrayOf(0xa2.toByte(), 0x06) + length + ByteArray(rest)
        }
        assertEquals(63_488, Wm1.MAX_ENVELOPE_BYTES)
        codec.accepted(padded(63_488))
        assertError(WireErrorCode.TOO_LARGE, null, codec.rejected(padded(63_489)))
    }

    @Test
    fun `encoder refuses a frame over the limit`() {
        val snapshot = Samples.snapshot().clearRecords()
        repeat(1000) { index ->
            val id = "60000000-0000-4000-8000-%012d".format(index)
            snapshot.addRecords(SnapshotRecord.newBuilder().setDeletion(Samples.delete(id)))
        }
        val accepted = Payload.Snapshot(snapshot.build())
        assertEquals(accepted, codec.accepted(codec.encoded(accepted)).payload)

        repeat(1000) { index ->
            val id = "70000000-0000-4000-8000-%012d".format(index)
            snapshot.addRecords(SnapshotRecord.newBuilder().setDeletion(Samples.delete(id)))
        }
        val result = codec.encode(Samples.header, Payload.Snapshot(snapshot.build()))
        assertError(WireErrorCode.TOO_LARGE, null, assertInstanceOf(EncodeResult.Rejected::class.java, result).error)
    }

    @Test
    fun `encoder applies the validator`() {
        val result = codec.encode(Samples.header, Payload.AlarmSnooze(Scenario.action(1)))
        val error = assertInstanceOf(EncodeResult.Rejected::class.java, result).error
        assertError(WireErrorCode.INVALID_FIELD, "resume_utc_ms", error)
    }

    @Test
    fun `empty frame lacks the major`() {
        assertError(WireErrorCode.INVALID_FIELD, "major", codec.rejected(ByteArray(0)))
    }

    @Test
    fun `unknown major is refused before other fields`() {
        val error = codec.rejected(raw().setMajor(2).setGroupId("new format").build().toByteArray())
        assertError(WireErrorCode.UNSUPPORTED_VERSION, "major", error)
        assertEquals(AckReason.UNSUPPORTED_VERSION, error.ackReason)
        assertEquals(Samples.header.messageId, error.messageId)
        // uint32 above 2^31-1 is negative in Java.
        assertError(WireErrorCode.UNSUPPORTED_VERSION, "major", codec.rejected(raw().setMajor(-1).build().toByteArray()))
    }

    @Test
    fun `any minor of the known major is accepted`() {
        assertEquals(99, codec.accepted(raw().setMinor(99).build().toByteArray()).envelope.minor)
    }

    @Test
    fun `required capability must be supported`() {
        val upsert = Scenario.upsert().toBuilder()
            .setSpec(Scenario.spec().addRequiredCapabilities("dawn.v2").setUnknownPolicy("NEW_POLICY"))
            .build()
        val frame = Scenario.rawEnvelope(Samples.header, Payload.AlarmUpsert(upsert)).build().toByteArray()
        assertError(WireErrorCode.UNSUPPORTED_VERSION, "spec.required_capabilities", codec.rejected(frame))
        assertError(
            WireErrorCode.INVALID_FIELD,
            "spec.unknown_policy",
            WireCodec(setOf("dawn.v2")).rejected(frame),
        )

        val hello = Payload.Hello(Samples.hello().addRequiredCapabilities("dawn.v2").build())
        val helloFrame = WireCodec(setOf("dawn.v2")).encoded(hello)
        assertError(WireErrorCode.UNSUPPORTED_VERSION, "required_capabilities", codec.rejected(helloFrame))
    }

    @Test
    fun `the number of capabilities is limited`() {
        val names = (1..Wm1.MAX_CAPABILITIES + 1).map { "future.$it" }
        val knowing = WireCodec(names.toSet())
        fun hello(required: List<String>, offered: List<String>) =
            Payload.Hello(Samples.hello().clearCapabilities().addAllCapabilities(offered).addAllRequiredCapabilities(required).build())
        fun frame(payload: Payload) = Scenario.rawEnvelope(Samples.header, payload).build().toByteArray()
        fun plan(required: List<String>) =
            Payload.AlarmUpsert(Scenario.upsert().toBuilder().setSpec(Scenario.spec().addAllRequiredCapabilities(required)).build())

        knowing.accepted(frame(hello(names.dropLast(1), names.dropLast(1))))
        knowing.accepted(frame(plan(names.dropLast(1))))
        assertError(WireErrorCode.INVALID_FIELD, "required_capabilities", knowing.rejected(frame(hello(names, emptyList()))))
        assertError(WireErrorCode.INVALID_FIELD, "capabilities", knowing.rejected(frame(hello(emptyList(), names))))
        assertError(WireErrorCode.INVALID_FIELD, "spec.required_capabilities", knowing.rejected(frame(plan(names))))
    }

    @Test
    fun `unparseable payload is malformed and can be answered`() {
        val error = codec.rejected(raw().setPayload(ByteString.copyFrom(byteArrayOf(0x0a, 0x7f))).build().toByteArray())
        assertError(WireErrorCode.MALFORMED, "payload", error)
        assertEquals(AckReason.INVALID_STATE, error.ackReason)
    }

    @Test
    fun `errors without a usable message id cannot be answered`() {
        val error = codec.rejected(raw().setMessageId("nope").build().toByteArray())
        assertError(WireErrorCode.INVALID_FIELD, "message_id", error)
        assertNull(error.messageId)
        assertNull(error.ackReason)
    }
}
