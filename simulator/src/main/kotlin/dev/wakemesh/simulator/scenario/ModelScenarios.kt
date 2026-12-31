package dev.wakemesh.simulator.scenario

import dev.wakemesh.domain.model.Phase
import dev.wakemesh.domain.model.PresenceRule
import dev.wakemesh.domain.model.PresenceSource
import dev.wakemesh.domain.model.PresenceStatus
import dev.wakemesh.domain.model.UnknownPolicy
import dev.wakemesh.simulator.net.Station.B
import dev.wakemesh.simulator.net.Station.O
import dev.wakemesh.simulator.net.Station.P
import dev.wakemesh.simulator.scenario.Step.*

/** Situations that random nights reach rarely or never: weeks without an edit, a false ring at the end, silence by choice. */
object ModelScenarios {
    private const val PLAN = "2026-12-30T22:00:00"

    /** Longer than the 14 days of the first labels and the 30 days of the kept outcomes. */
    private val longPlan = Scenario(
        "long-plan", "R1, T16", evening(), "2027-02-05T09:00:00",
        steps = steps {
            at(PLAN, SetAlarm(42, "07:00", weekdays = (1..7).toList()))
            at("2027-02-01T12:00:00", Isolate(B, true))
            at("2027-02-02T12:00:00", Isolate(B, false))
            at("2027-02-03T07:05:10", ExpectRings(B, "2027-02-03", listOf("2027-02-03T07:00:00")), ExpectRings(O, "2027-02-03", listOf("2027-02-03T07:05:00")))
        },
    )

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

    private val awayOnly = Scenario(
        "away-only-at-home", "R6", evening(), "${NEXT}T09:00:00",
        steps = steps {
            at(PLAN, SetAlarm(42, "07:00", homePresence = PresenceRule.AWAY_ONLY))
            at("${TODAY}T06:00:00", Presence(PresenceStatus.HOME_CONFIRMED, PresenceSource.MANUAL, seq = 1, hours = 3))
            at("${TODAY}T07:06:00", ExpectRings(P, TODAY, listOf("${TODAY}T07:00:00")), ExpectPhase(B, TODAY, Phase.SUPPRESSED), ExpectPhase(O, TODAY, Phase.SUPPRESSED))
            // The manual mode is over: nothing is known, so the targets ring.
            at("${NEXT}T07:05:10", ExpectRings(B, NEXT, listOf("${NEXT}T07:00:00")), ExpectRings(O, NEXT, listOf("${NEXT}T07:05:00")))
        },
    )

    private val silentWhenUnknown = Scenario(
        "silent-when-unknown", "R6", evening(), "${NEXT}T09:00:00",
        steps = steps {
            at(PLAN, SetAlarm(42, "07:00", homePresence = PresenceRule.HOME_ONLY, unknownPolicy = UnknownPolicy.SILENT))
            at("${TODAY}T07:06:00", ExpectPhase(B, TODAY, Phase.SUPPRESSED), ExpectPhase(O, TODAY, Phase.SUPPRESSED))
            // A lost phone was last seen at home, which is enough to ring.
            at("${NEXT}T05:00:00", Presence(PresenceStatus.HOME_CONFIRMED, PresenceSource.AUTOMATIC, seq = 1, hours = 1))
            at("${NEXT}T07:05:10", ExpectRings(B, NEXT, listOf("${NEXT}T07:00:00")), ExpectRings(O, NEXT, listOf("${NEXT}T07:05:00")))
        },
    )

    val all: List<Scenario> = listOf(longPlan, falseRingStopped, awayOnly, silentWhenUnknown)
}
