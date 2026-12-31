package dev.wakemesh.simulator

import dev.wakemesh.simulator.scenario.Reliability
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** 10 000 fixed seeds in independent classes, so that Gradle can run them in two processes. */
abstract class ReliabilityTest(private val firstSeed: Long) {
    @Test
    fun `random nights break no rule`() {
        val failures = ArrayList<String>()
        var rings = 0
        for (seed in firstSeed until firstSeed + COUNT) {
            val night = Reliability(seed)
            val result = night.run()
            rings += night.rings
            if (!result.passed) failures += result.report()
        }
        assertEquals(emptyList<String>(), failures)
        assertTrue(rings > COUNT, "only $rings rings: the nights check nothing")
    }

    private companion object {
        const val COUNT = 2_500
    }
}

class ReliabilityPart1Test : ReliabilityTest(1)

class ReliabilityPart2Test : ReliabilityTest(2_501)

class ReliabilityPart3Test : ReliabilityTest(5_001)

class ReliabilityPart4Test : ReliabilityTest(7_501)
