package dev.wakemesh.runtime.audio

/** Gain of the player that grows from [from] to 1 over [durationMs] of ringing. */
data class VolumeRamp(val from: Float = 0.15f, val durationMs: Long = 30_000) {
    init {
        require(from > 0f && from <= 1f) { "The ramp must start audible" }
        require(durationMs > 0) { "durationMs must be positive" }
    }

    fun gainAt(elapsedMs: Long): Float {
        val progress = (elapsedMs.toFloat() / durationMs).coerceIn(0f, 1f)
        return from + (1f - from) * progress
    }
}
