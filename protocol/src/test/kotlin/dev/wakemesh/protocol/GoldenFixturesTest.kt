package dev.wakemesh.protocol

import dev.wakemesh.protocol.fixtures.GoldenFixtures
import dev.wakemesh.protocol.fixtures.Scenario
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import java.time.Instant
import java.time.ZoneId

/** Compares with the committed resources and never writes them. */
class GoldenFixturesTest {
    private val codec = WireCodec()

    private fun resource(name: String): ByteArray =
        checkNotNull(javaClass.getResourceAsStream("/fixtures/v1/$name")) { "missing fixture $name" }.use { it.readBytes() }

    private inline fun <reified T : Payload> payload(name: String): T =
        codec.accepted(resource("$name.bin")).payload as T

    private fun jerusalem(utcMs: Long) =
        Instant.ofEpochMilli(utcMs).atZone(ZoneId.of("Asia/Jerusalem")).toLocalDateTime().toString()

    @TestFactory
    fun `committed bytes are stable and give the expected result`() = GoldenFixtures.all.map { golden ->
        dynamicTest(golden.name) {
            val committed = resource(golden.file)
            assertArrayEquals(golden.bytes, committed)
            val expected = golden.error
            if (expected == null) {
                codec.accepted(committed)
            } else {
                assertError(expected.first, expected.second, codec.rejected(committed))
            }
        }
    }

    @Test
    fun `committed manifest is up to date`() {
        assertEquals(GoldenFixtures.manifest(), resource("manifest.json").decodeToString())
    }

    @Test
    fun `scenario has the times of the RFC`() {
        val upsert = payload<Payload.AlarmUpsert>("01-upsert-p-to-b").message
        assertEquals(42, upsert.spec.revision)
        assertEquals(10, upsert.occurrencesCount)
        upsert.occurrencesList.forEach {
            assertEquals(it.occurrenceId.substringAfter('/') + "T07:00", jerusalem(it.baseUtcMs))
        }

        val onB = payload<Payload.AlarmArmed>("03-armed-b-0700").message
        val onO = payload<Payload.AlarmArmed>("04-armed-o-0705").message
        assertEquals("2026-12-31T07:00", jerusalem(onB.triggerUtcMs))
        assertEquals("2026-12-31T07:05", jerusalem(onO.triggerUtcMs))

        val snooze = payload<Payload.AlarmSnooze>("05-snooze-b-to-o").message
        assertEquals(1 to 1798693860000L, snooze.round to snooze.resumeUtcMs)
        assertEquals("2026-12-31T07:11", jerusalem(snooze.resumeUtcMs))
        val snoozeAck = payload<Payload.Ack>("06-ack-snooze-o-to-b").message
        assertEquals("2026-12-31T07:16", jerusalem(snoozeAck.armedUtcMs))

        assertFalse(payload<Payload.AlarmDismiss>("07-dismiss-b-to-o").message.hasResumeUtcMs())
        val dismissId = codec.accepted(resource("07-dismiss-b-to-o.bin")).envelope.messageId
        assertEquals(dismissId, payload<Payload.Ack>("08-ack-dismiss-o-to-b").message.inReplyTo)
    }

    @Test
    fun `payload bytes match a manual encoding of the RFC example`() {
        val id = Scenario.OCCURRENCE.encodeToByteArray()
        val expected = byteArrayOf(0x0a, id.size.toByte()) + id +
            byteArrayOf(0x10, 42, 0x18, 1, 0x20) + varint(1798693860000L)
        val envelope = codec.accepted(resource("05-snooze-b-to-o.bin")).envelope
        assertArrayEquals(expected, envelope.payload.toByteArray())
    }

    @Test
    fun `unknown fields survive re-serialization`() {
        val bytes = resource("20-unknown-minor-field.bin")
        val decoded = codec.accepted(bytes)
        assertArrayEquals(bytes, decoded.envelope.toByteArray())
        assertArrayEquals(decoded.envelope.payload.toByteArray(), decoded.payload.message.toByteArray())
        assertEquals("future", decoded.envelope.payload.toByteArray().takeLast(6).toByteArray().decodeToString())
    }

    private fun varint(value: Long): ByteArray {
        val bytes = mutableListOf<Byte>()
        var rest = value
        while (rest >= 0x80) {
            bytes += (rest and 0x7f or 0x80).toByte()
            rest = rest shr 7
        }
        return (bytes + rest.toByte()).toByteArray()
    }
}
