package dev.wakemesh.simulator.scenario

import dev.wakemesh.simulator.ClockError
import dev.wakemesh.simulator.net.Station.B
import dev.wakemesh.simulator.net.Station.O
import dev.wakemesh.simulator.net.Station.P
import dev.wakemesh.simulator.scenario.Step.*

/**
 * Minimal reproductions of [dev.wakemesh.simulator.check.KnownDefect] with the behaviour that R1
 * asks for. They fail until the domain is fixed and are not a part of the acceptance suite.
 */
object KnownDefectScenarios {
    private val justBeforeStart = Scenario(
        "defect-edit-just-before-start", "R1", evening(), "${TODAY}T10:00:00",
        steps = steps {
            at("2026-12-30T22:00:00", SetAlarm(42, "07:00"))
            at("${TODAY}T06:59:57", SetAlarm(43, "07:10"))
            at("${TODAY}T07:10:10", ExpectRings(P, TODAY, listOf("${TODAY}T07:10:00")), ExpectRings(B, TODAY, listOf("${TODAY}T07:10:00")))
        },
    )

    private val afterStart = Scenario(
        "defect-edit-after-start", "R1", evening().copy(clocks = mapOf(O to ClockError(offsetMs = -20_000))), "${TODAY}T10:00:00",
        steps = steps {
            at("2026-12-30T22:00:00", SetAlarm(42, "07:00"))
            // 07:00 has come for P and B, but not yet for O. Nobody presses Stop, so the backup must ring.
            at("${TODAY}T07:00:05", SetAlarm(43, "08:00"))
            at("${TODAY}T07:05:30", ExpectRings(P, TODAY, listOf("${TODAY}T07:00:00")), ExpectRings(O, TODAY, listOf("${TODAY}T07:05:20")))
        },
    )

    val all: List<Scenario> = listOf(justBeforeStart, afterStart)
}
