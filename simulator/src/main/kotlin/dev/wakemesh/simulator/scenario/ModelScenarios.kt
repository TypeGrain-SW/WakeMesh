package dev.wakemesh.simulator.scenario

import dev.wakemesh.domain.model.Phase
import dev.wakemesh.simulator.net.Station.B
import dev.wakemesh.simulator.net.Station.P
import dev.wakemesh.simulator.scenario.Step.*

/** Situations that random nights reach rarely or never: weeks without an edit, a false ring at the end, silence by choice. */
object ModelScenarios {
    private const val PLAN = "2026-12-30T22:00:00"

    private val falseRingStopped = Scenario(
        "false-ring-stopped", "R2 after a wrong clock", evening(), "${TODAY}T06:00:00",
        steps = steps {
            at(PLAN, SetAlarm(42, "07:00"))
            at("2026-12-30T23:00:00", SetClock(P, "${TODAY}T07:00:30"))
            at("2026-12-30T23:01:00", Stop(P, TODAY))
            at("2026-12-30T23:05:00", SetClock(P, "2026-12-30T23:05:00"))
            // Today is stopped on P although it is still ahead. The nearest signal of P is the next work day.
            at("${TODAY}T05:00:00", ExpectPhase(P, TODAY, Phase.DISMISSED), ExpectPhase(P, NEXT, Phase.ARMED), ExpectPhase(B, TODAY, Phase.ARMED))
        },
    )

    val all: List<Scenario> = listOf(falseRingStopped)
}
