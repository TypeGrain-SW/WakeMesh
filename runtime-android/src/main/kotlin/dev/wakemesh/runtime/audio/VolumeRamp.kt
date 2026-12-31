package dev.wakemesh.runtime.audio

import kotlin.math.pow

/**
 * Growth of the ring. First our own gain rises from [from] to 1 in equal steps of loudness, then the
 * alarm volume of the device rises to its maximum. The device volume is never lowered: a process that
 * dies in the middle must not leave the next alarm quieter than the user has set it.
 */
data class VolumeRamp(
    val from: Float = 0.15f,
    val gainMs: Long = 20_000,
    val deviceMs: Long = 20_000,
    /** Part of the maximum that a quiet device gets at once, otherwise the start could not be heard at all. */
    val deviceFloor: Float = 0.6f,
) {
    init {
        require(from > 0f && from <= 1f) { "The ramp must start audible" }
        require(gainMs > 0 && deviceMs > 0) { "The durations must be positive" }
        require(deviceFloor in 0f..1f) { "deviceFloor is a part of the maximum" }
    }

    fun gainAt(elapsedMs: Long): Float = from.pow(1f - progress(elapsedMs, gainMs))

    /** Level of a device whose own level was [initial] when the ring began. */
    fun deviceLevelAt(elapsedMs: Long, initial: Int, max: Int): Int {
        val start = maxOf(initial, (max * deviceFloor).toInt()).coerceAtMost(max)
        return start + ((max - start) * progress(elapsedMs - gainMs, deviceMs)).toInt()
    }

    private fun progress(elapsedMs: Long, durationMs: Long) = (elapsedMs.toFloat() / durationMs).coerceIn(0f, 1f)
}
