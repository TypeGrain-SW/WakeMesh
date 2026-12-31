package dev.wakemesh.simulator

import dev.wakemesh.simulator.net.Station.P
import dev.wakemesh.simulator.scenario.Scenario
import dev.wakemesh.simulator.scenario.ScenarioRunner
import dev.wakemesh.simulator.scenario.Step.ExpectSound
import dev.wakemesh.simulator.scenario.TODAY
import dev.wakemesh.simulator.scenario.evening
import dev.wakemesh.simulator.scenario.steps
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class ReplayTest {
    @TempDir
    lateinit var directory: File

    private val output = ArrayList<String>()

    private fun cli(vararg args: String): Int = runCli(args.toList()) { output += it }

    @Test
    fun `the same seed gives the same bytes`() {
        for (name in listOf("demo-3", "demo-3-partition", "reliability")) {
            val first = File(directory, "$name-1.jsonl")
            val second = File(directory, "$name-2.jsonl")

            assertEquals(0, cli("--scenario", name, "--seed", "42", "--trace", first.path))
            assertEquals(0, cli("--scenario", name, "--seed", "42", "--trace", second.path))

            assertTrue(first.length() > 1_000)
            assertTrue(first.readBytes().contentEquals(second.readBytes()), name)
        }
    }

    @Test
    fun `another seed gives another night`() {
        assertNotEquals(runNamed("reliability", 1)?.trace?.drop(1), runNamed("reliability", 2)?.trace?.drop(1))
    }

    @Test
    fun `replay accepts its own trace and finds a changed line`() {
        val file = File(directory, "trace.jsonl")
        cli("--scenario", "demo-3", "--trace", file.path)

        assertEquals(0, cli("--replay", file.path))
        file.writeText(file.readText().replaceFirst("\"round\":1", "\"round\":2"))
        assertEquals(1, cli("--replay", file.path))
        assertTrue(output.last().startsWith("Replay differs at line"), output.last())
    }

    @Test
    fun `a broken expectation is reported with the command that repeats it`() {
        val broken = Scenario("broken", "test", evening(), "${TODAY}T09:00:00", steps = steps { at("${TODAY}T08:00:00", ExpectSound(P, true)) })

        val result = ScenarioRunner(broken, seed = 42).run()

        assertFalse(result.passed)
        assertTrue("EXPECT" in result.report() && "--seed 42" in result.report(), result.report())
    }

    @Test
    fun `wrong arguments have their own exit code`() {
        assertEquals(0, cli("--suite", "reliability", "--seed", "42", "--count", "3"))

        val wrong = listOf(
            listOf("--scenario", "nothing"), listOf("--seed", "x"), listOf("--suite", "reliability", "--count", "0"),
            listOf("--replay", File(directory, "none").path), listOf("--unknown"), listOf("--scenario"), emptyList(),
        )
        for (args in wrong) assertEquals(2, cli(*args.toTypedArray()), args.toString())
    }
}
