package dev.wakemesh.simulator

import dev.wakemesh.simulator.check.InvariantChecker
import dev.wakemesh.simulator.scenario.AcceptanceScenarios
import dev.wakemesh.simulator.scenario.ScenarioRunner
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory

class AcceptanceTest {
    @TestFactory
    fun `every scenario holds the rules and its expectations`() = AcceptanceScenarios.all.flatMap { scenario ->
        listOf(42L, 7L).map { seed ->
            DynamicTest.dynamicTest("${scenario.name} (${scenario.covers}) seed $seed") {
                val result = ScenarioRunner(scenario, seed).run()

                assertTrue(result.passed, result.report())
                assertFalse(result.trace.any { InvariantChecker.PRIVATE_LABEL in it }, "a private label is in the trace")
            }
        }
    }
}
