package dev.wakemesh.simulator

import dev.wakemesh.simulator.check.KnownDefect
import dev.wakemesh.simulator.scenario.AcceptanceScenarios
import dev.wakemesh.simulator.scenario.KnownDefectScenarios
import dev.wakemesh.simulator.scenario.Reliability
import dev.wakemesh.simulator.scenario.RunResult
import dev.wakemesh.simulator.scenario.ScenarioRunner
import dev.wakemesh.simulator.trace.Trace
import java.io.File
import kotlin.system.exitProcess

private const val DEFAULT_SEED = 42L
private const val DEFAULT_COUNT = 10_000
private const val MAX_REPORTS = 20

private const val USAGE = """Usage:
  --scenario <name> [--seed N] [--trace file]    one scenario, or one random night with the name "reliability"
  --suite acceptance [--seed N]                  all scenarios
  --suite reliability [--seed N] [--count N]     random nights with the seeds N, N+1, ...
  --replay <trace>                               run the seed of a trace again and compare every line
  --list                                         names of the scenarios
Exit codes: 0 passed, 1 a rule was broken or a replay differs, 2 wrong arguments."""

fun main(args: Array<String>) {
    exitProcess(runCli(args.toList(), ::println))
}

/** Returns the exit code. */
fun runCli(args: List<String>, print: (String) -> Unit): Int {
    val options = try {
        parse(args)
    } catch (error: IllegalArgumentException) {
        print("${error.message}\n$USAGE")
        return 2
    }
    val seed = options["seed"]?.toLong() ?: DEFAULT_SEED
    return when {
        "list" in options -> {
            (AcceptanceScenarios.all + KnownDefectScenarios.all).forEach { print("${it.name}: ${it.covers}") }
            0
        }
        "replay" in options -> replay(File(options.getValue("replay")), print)
        "scenario" in options -> scenario(options.getValue("scenario"), seed, options["trace"], print)
        options["suite"] == "acceptance" -> acceptance(seed, print)
        options["suite"] == Reliability.NAME -> reliability(seed, options["count"]?.toInt() ?: DEFAULT_COUNT, print)
        else -> {
            print(USAGE)
            2
        }
    }
}

private fun parse(args: List<String>): Map<String, String> {
    val options = HashMap<String, String>()
    var index = 0
    while (index < args.size) {
        val name = args[index].removePrefix("--")
        require(args[index].startsWith("--") && name in setOf("scenario", "suite", "seed", "count", "trace", "replay", "list")) {
            "Unknown argument ${args[index]}"
        }
        if (name != "list") index++
        val value = if (name == "list") "" else requireNotNull(args.getOrNull(index)) { "--$name needs a value" }
        if (name == "seed") requireNotNull(value.toLongOrNull()) { "--seed must be a number" }
        if (name == "count") require((value.toIntOrNull() ?: 0) > 0) { "--count must be a positive number" }
        options[name] = value
        index++
    }
    return options
}

/** Null for an unknown name. */
fun runNamed(name: String, seed: Long): RunResult? {
    if (name == Reliability.NAME) return Reliability(seed, traced = true).run()
    return (AcceptanceScenarios.all + KnownDefectScenarios.all).firstOrNull { it.name == name }?.let { ScenarioRunner(it, seed).run() }
}

private fun scenario(name: String, seed: Long, traceFile: String?, print: (String) -> Unit): Int {
    val result = runNamed(name, seed)
    if (result == null) {
        print("Unknown scenario $name, see --list")
        return 2
    }
    if (traceFile != null) {
        val file = File(traceFile).absoluteFile
        file.parentFile.mkdirs()
        file.writeText(result.trace.joinToString("\n", postfix = "\n"))
        print("Trace: $file, ${result.trace.size} lines")
    }
    print(result.report())
    return if (result.passed) 0 else 1
}

private fun acceptance(seed: Long, print: (String) -> Unit): Int {
    val results = AcceptanceScenarios.all.map { ScenarioRunner(it, seed, traced = false).run() }
    results.forEach { print(it.report()) }
    return if (results.all { it.passed }) 0 else 1
}

private fun reliability(seed: Long, count: Int, print: (String) -> Unit): Int {
    var failures = 0
    var rings = 0L
    var stops = 0L
    val known = java.util.TreeMap<KnownDefect, Int>()
    for (index in 0 until count) {
        val night = Reliability(seed + index)
        val result = night.run()
        rings += night.rings
        stops += night.stops
        result.knownDefects.forEach { known.merge(it, 1, Int::plus) }
        if (!result.passed && ++failures <= MAX_REPORTS) print(result.report())
    }
    print("${if (failures == 0) "PASS" else "FAIL"} reliability: $count sequences, seeds $seed..${seed + count - 1}, $failures failed, $rings rings, $stops stops, known defects: $known")
    return if (failures == 0) 0 else 1
}

private fun replay(file: File, print: (String) -> Unit): Int {
    val expected = if (file.isFile) file.readLines() else emptyList()
    val name = expected.firstOrNull()?.let { Trace.field(it, "scenario") }
    val seed = expected.firstOrNull()?.let { Trace.field(it, "seed") }?.toLongOrNull()
    val result = if (name != null && seed != null) runNamed(name, seed) else null
    if (result == null) {
        print("$file is not a trace of this simulator")
        return 2
    }
    val length = maxOf(expected.size, result.trace.size)
    val different = (0 until length).firstOrNull { expected.getOrNull(it) != result.trace.getOrNull(it) }
    if (different != null) {
        print("Replay differs at line ${different + 1}\n  trace: ${expected.getOrNull(different)}\n  now:   ${result.trace.getOrNull(different)}")
        return 1
    }
    print("Replay is identical: ${expected.size} lines\n${result.report()}")
    return if (result.passed) 0 else 1
}
