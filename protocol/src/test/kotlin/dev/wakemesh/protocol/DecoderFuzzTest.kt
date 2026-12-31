package dev.wakemesh.protocol

import dev.wakemesh.protocol.fixtures.GoldenFixtures
import dev.wakemesh.protocol.fixtures.Scenario
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.random.Random

/** An exception fails the test. The seed is fixed, so a failure is reproducible by its iteration. */
class DecoderFuzzTest {
    private val codec = WireCodec()
    private val random = Random(20261231)
    private val corpus = Samples.payloads.map { codec.encoded(it) } + GoldenFixtures.all.map { it.bytes }

    private fun decode(iteration: Int, frame: ByteArray): DecodeResult = try {
        codec.decode(frame)
    } catch (e: Throwable) {
        throw AssertionError("iteration $iteration: ${frame.joinToString("") { "%02x".format(it) }}", e)
    }

    private fun mutate(source: ByteArray): ByteArray {
        var bytes = source
        repeat(random.nextInt(1, 5)) {
            if (bytes.isEmpty()) return bytes
            val at = random.nextInt(bytes.size)
            bytes = when (random.nextInt(5)) {
                0 -> bytes.copyOf().also { it[at] = random.nextInt().toByte() }
                1 -> bytes.copyOf().also { it[at] = (it[at].toInt() xor (1 shl random.nextInt(8))).toByte() }
                2 -> bytes.copyOf(at)
                3 -> bytes.copyOfRange(0, at) + random.nextBytes(random.nextInt(1, 9)) + bytes.copyOfRange(at, bytes.size)
                else -> bytes.copyOfRange(0, at) + bytes.copyOfRange(minOf(bytes.size, at + random.nextInt(1, 9)), bytes.size)
            }
        }
        return bytes
    }

    @Test
    fun `random bytes never throw`() {
        repeat(100_000) { decode(it, random.nextBytes(random.nextInt(0, 300))) }
    }

    @Test
    fun `mutated frames never throw`() {
        var decoded = 0
        repeat(200_000) { iteration ->
            val result = decode(iteration, mutate(corpus[iteration % corpus.size]))
            if (result is DecodeResult.Decoded) decoded++
        }
        assertTrue(decoded in 1 until 200_000, "both outcomes must be reached, decoded=$decoded")
    }

    @Test
    fun `mutated payloads reach the validators and never throw`() {
        var decoded = 0
        repeat(200_000) { iteration ->
            val payload = Samples.payloads[iteration % Samples.payloads.size]
            val mutated = com.google.protobuf.ByteString.copyFrom(mutate(payload.message.toByteArray()))
            val frame = Scenario.rawEnvelope(Samples.header, payload.kind.name, mutated).build().toByteArray()
            val result = decode(iteration, frame)
            if (result is DecodeResult.Decoded) {
                decoded++
                assertArrayEquals(frame, result.envelope.toByteArray())
            }
        }
        assertTrue(decoded in 1 until 200_000, "both outcomes must be reached, decoded=$decoded")
    }
}
