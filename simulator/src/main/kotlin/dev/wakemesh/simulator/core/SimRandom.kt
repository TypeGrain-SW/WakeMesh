package dev.wakemesh.simulator.core

import java.util.UUID
import kotlin.random.Random

/** SplitMix64. Own algorithm, so that a seed gives the same run with every Kotlin version. */
class SimRandom(seed: Long) : Random() {
    private val origin = seed
    private var state = seed

    override fun nextBits(bitCount: Int): Int {
        state += GAMMA
        return mix(state).ushr(32).toInt().ushr(32 - bitCount) and (-bitCount).shr(31)
    }

    /** Independent stream: extra draws in one stream do not shift the others. */
    fun fork(label: String): SimRandom = SimRandom(mix(origin xor label.hashCode() * GAMMA))

    fun chance(percent: Int): Boolean = nextInt(100) < percent

    fun nextUuid(): String {
        val high = nextLong() and 0xF000L.inv() or 0x4000L
        val low = nextLong() and Long.MAX_VALUE or Long.MIN_VALUE and (1L shl 62).inv()
        return UUID(high, low).toString()
    }

    private fun mix(value: Long): Long {
        var z = value
        z = (z xor (z ushr 30)) * -0x40a7b892e31b1a47L
        z = (z xor (z ushr 27)) * -0x6b2fb644ecceee15L
        return z xor (z ushr 31)
    }

    private companion object {
        const val GAMMA = -0x61c8864680b583ebL
    }
}
