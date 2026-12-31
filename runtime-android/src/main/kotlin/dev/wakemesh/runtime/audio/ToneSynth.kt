package dev.wakemesh.runtime.audio

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Part of a beep pattern; a zero frequency means silence. */
data class ToneStep(val frequencyHz: Double, val durationMs: Int)

/** Synthesizes our own sounds, so no third-party audio is needed. The output is bit-exact everywhere. */
object ToneSynth {
    const val SAMPLE_RATE = 22_050
    private const val AMPLITUDE = 0.95
    private const val EDGE_SAMPLES = 220
    private const val WAV_HEADER_BYTES = 44
    private const val BYTES_PER_SAMPLE = 2

    /** Bundled default sound: a rising three-note motif. */
    val DEFAULT_MOTIF = listOf(
        ToneStep(659.25, 220), ToneStep(0.0, 60),
        ToneStep(783.99, 220), ToneStep(0.0, 60),
        ToneStep(1046.5, 420), ToneStep(0.0, 620),
    )

    /** Built-in replacement for a broken file: an insistent double beep, easy to tell from the default. */
    val FALLBACK_BEEP = listOf(ToneStep(880.0, 180), ToneStep(0.0, 120), ToneStep(880.0, 180), ToneStep(0.0, 520))

    /** Mono 16-bit samples of one loop. Every step fades at its edges to avoid clicks. */
    fun samples(steps: List<ToneStep>): ShortArray = steps.flatMap { step ->
        val count = SAMPLE_RATE * step.durationMs / 1000
        List(count) { index ->
            val edge = minOf(index, count - 1 - index, EDGE_SAMPLES).toDouble() / EDGE_SAMPLES
            val wave = StrictMath.sin(2 * Math.PI * step.frequencyHz * index / SAMPLE_RATE)
            (wave * edge * AMPLITUDE * Short.MAX_VALUE).toInt().toShort()
        }
    }.toShortArray()

    fun wav(samples: ShortArray): ByteArray {
        val dataBytes = samples.size * BYTES_PER_SAMPLE
        val buffer = ByteBuffer.allocate(WAV_HEADER_BYTES + dataBytes).order(ByteOrder.LITTLE_ENDIAN)
        buffer.put("RIFF".toByteArray()).putInt(WAV_HEADER_BYTES - 8 + dataBytes).put("WAVE".toByteArray())
        buffer.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1)
        buffer.putInt(SAMPLE_RATE).putInt(SAMPLE_RATE * BYTES_PER_SAMPLE).putShort(BYTES_PER_SAMPLE.toShort()).putShort(16)
        buffer.put("data".toByteArray()).putInt(dataBytes)
        samples.forEach(buffer::putShort)
        return buffer.array()
    }
}
