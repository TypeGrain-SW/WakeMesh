package dev.wakemesh.simulator.scenario

import dev.wakemesh.domain.model.Phase
import dev.wakemesh.protocol.Kind
import dev.wakemesh.simulator.ClockError
import dev.wakemesh.simulator.WorldSettings
import dev.wakemesh.simulator.net.LinkProfile
import dev.wakemesh.simulator.net.Station.B
import dev.wakemesh.simulator.net.Station.O
import dev.wakemesh.simulator.net.Station.P
import dev.wakemesh.simulator.scenario.Step.*

internal const val TODAY = "2026-12-31"
internal const val NEXT = "2027-01-03"
internal val HOME_LAN = LinkProfile(minDelayMs = 5, maxDelayMs = 120)
internal val DUPLICATING = HOME_LAN.copy(duplicatePercent = 100)

/** Station clocks agree within a second, as after a normal network time update. */
internal fun evening(start: String = "2026-12-30T21:59:00", profile: LinkProfile = HOME_LAN) = WorldSettings(
    startUtcMs = at(start),
    clocks = mapOf(P to ClockError(driftPpm = 2), B to ClockError(), O to ClockError()),
    profile = profile,
)

/** ORCHESTRATOR section 3, second demonstration, in both variants. */
object DemoScenarios {
    private fun Steps.planAndSnooze() {
        // Two lost receipts of O: P has the ACK of the plan, but must not show O as ready yet.
        at("2026-12-30T21:59:59", Drop(Kind.ALARM_ARMED, O, P, 2))
        at("2026-12-30T22:00:00", SetAlarm(revision = 42, time = "07:00"))
        at(
            "2026-12-30T22:00:00.400",
            ExpectOutbox(P, O, Kind.ALARM_UPSERT, 0),
            ExpectRevision(O, 42),
            ExpectReceipt(P, O, TODAY, null),
        )
        at(
            "2026-12-30T22:00:10",
            ExpectReceipt(P, B, TODAY, "${TODAY}T07:00:00"),
            ExpectReceipt(P, O, TODAY, "${TODAY}T07:05:00"),
            ExpectTimers(P, TODAY, listOf("${TODAY}T07:00:00")),
            ExpectTimers(B, TODAY, listOf("${TODAY}T07:00:00")),
            ExpectTimers(O, TODAY, listOf("${TODAY}T07:05:00")),
        )
        at("2026-12-30T22:30:00", PowerOff(P))
        at("${TODAY}T07:00:01", ExpectSound(B, true), ExpectSound(O, false))
        at("${TODAY}T07:00:59", Network(DUPLICATING))
        at("${TODAY}T07:01:00", Snooze(B, TODAY, 600))
        at(
            "${TODAY}T07:01:05",
            Network(HOME_LAN),
            ExpectSound(B, false),
            ExpectTimers(B, TODAY, listOf("${TODAY}T07:11:00")),
            ExpectTimers(O, TODAY, listOf("${TODAY}T07:16:00")),
            ExpectUnconfirmed(B, TODAY, setOf(P)),
        )
        at("${TODAY}T07:06:00", ExpectSound(O, false), ExpectRings(O, TODAY, emptyList()))
        at("${TODAY}T07:11:01", ExpectSound(B, true), ExpectRings(B, TODAY, listOf("${TODAY}T07:00:00", "${TODAY}T07:11:00")))
    }

    val main = Scenario(
        name = "demo-3",
        covers = "ORCHESTRATOR 3, T02, T03",
        settings = evening(),
        end = "${NEXT}T09:00:00",
        steps = steps {
            planAndSnooze()
            at("${TODAY}T07:11:05", Stop(B, TODAY))
            at(
                "${TODAY}T07:11:10",
                ExpectPhase(B, TODAY, Phase.DISMISSED),
                ExpectPhase(O, TODAY, Phase.DISMISSED),
                ExpectTimers(O, TODAY, emptyList()),
                ExpectTimers(B, NEXT, listOf("${NEXT}T07:00:00")),
                ExpectTimers(O, NEXT, listOf("${NEXT}T07:05:00")),
            )
            // P returns while the Stop is still in the Outbox of B, so P gets the old message itself.
            at("${TODAY}T08:30:00", ExpectOutbox(B, P, Kind.ALARM_DISMISS, 1), PowerOn(P))
            at(
                "${TODAY}T08:31:00",
                ExpectPhase(P, TODAY, Phase.DISMISSED),
                ExpectUnconfirmed(B, TODAY, emptySet()),
                ExpectPhase(P, NEXT, Phase.ARMED),
                ExpectRings(P, TODAY, emptyList()),
                ExpectRings(O, TODAY, emptyList()),
            )
            at("${NEXT}T06:59:50", Replay(Kind.ALARM_DISMISS, B, O), Replay(Kind.ALARM_DISMISS, B, P))
            at("${NEXT}T07:00:05", ExpectRings(P, NEXT, listOf("${NEXT}T07:00:00")), ExpectRings(B, NEXT, listOf("${NEXT}T07:00:00")))
            at("${NEXT}T07:05:05", ExpectRings(O, NEXT, listOf("${NEXT}T07:05:00")), Stop(O, NEXT))
            at("${NEXT}T07:05:10", ExpectSound(P, false), ExpectSound(B, false), ExpectSound(O, false))
        },
    )

    val partition = Scenario(
        name = "demo-3-partition",
        covers = "ORCHESTRATOR 3 with O unreachable, T04",
        settings = evening(),
        end = "${NEXT}T09:00:00",
        steps = steps {
            planAndSnooze()
            at("${TODAY}T07:11:04", Isolate(O, true))
            at("${TODAY}T07:11:05", Stop(B, TODAY))
            at("${TODAY}T07:11:10", ExpectPhase(B, TODAY, Phase.DISMISSED), ExpectUnconfirmed(B, TODAY, setOf(P, O)))
            at("${TODAY}T07:16:01", ExpectSound(O, true), ExpectRings(O, TODAY, listOf("${TODAY}T07:16:00")))
            at("${TODAY}T07:18:00", Isolate(O, false))
            at(
                "${TODAY}T07:18:05",
                ExpectSound(O, false),
                ExpectPhase(O, TODAY, Phase.DISMISSED),
                ExpectUnconfirmed(B, TODAY, setOf(P)),
            )
            at("${TODAY}T12:00:00", ExpectRings(O, TODAY, listOf("${TODAY}T07:16:00")), PowerOn(P))
            at("${TODAY}T12:01:00", ExpectPhase(P, TODAY, Phase.DISMISSED), ExpectUnconfirmed(B, TODAY, emptySet()))
            at("${NEXT}T07:00:05", ExpectRings(B, NEXT, listOf("${NEXT}T07:00:00")), Stop(B, NEXT))
        },
    )
}
