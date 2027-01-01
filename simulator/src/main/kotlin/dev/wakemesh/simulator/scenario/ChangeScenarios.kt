package dev.wakemesh.simulator.scenario

import dev.wakemesh.domain.model.Phase
import dev.wakemesh.protocol.Kind
import dev.wakemesh.simulator.ClockError
import dev.wakemesh.simulator.net.Station.B
import dev.wakemesh.simulator.net.Station.O
import dev.wakemesh.simulator.net.Station.P
import dev.wakemesh.simulator.scenario.Step.*

/** Changes around the start of a date. Each one was a defect of the domain once (issues 10 and 12). */
object ChangeScenarios {
    private const val PLAN = "2026-12-30T22:00:00"

    private val justBeforeStart = Scenario(
        "edit-just-before-start", "R1", evening(), "${TODAY}T10:00:00",
        steps = steps {
            at(PLAN, SetAlarm(42, "07:00"))
            at("${TODAY}T06:59:57", SetAlarm(43, "07:10"))
            at("${TODAY}T07:10:10", ExpectRings(P, TODAY, listOf("${TODAY}T07:10:00")), ExpectRings(B, TODAY, listOf("${TODAY}T07:10:00")))
        },
    )

    private val afterStart = Scenario(
        "edit-after-start", "R1", evening().copy(clocks = mapOf(O to ClockError(offsetMs = -20_000))), "${TODAY}T10:00:00",
        steps = steps {
            at(PLAN, SetAlarm(42, "07:00"))
            // 07:00 has come for P and B, but not yet for O. Nobody presses Stop, so the backup must ring.
            at("${TODAY}T07:00:05", SetAlarm(43, "06:00"))
            at("${TODAY}T07:05:30", ExpectRings(P, TODAY, listOf("${TODAY}T07:00:00")), ExpectRings(O, TODAY, listOf("${TODAY}T07:05:20")))
        },
    )

    private val lateUnskip = Scenario(
        "late-unskip", "R1", evening(), "${TODAY}T10:00:00",
        steps = steps {
            at(PLAN, SetAlarm(42, "07:00"))
            at("2026-12-30T22:10:00", Skip(TODAY, 43, skip = true))
            at("${TODAY}T06:50:00", Isolate(O, true))
            at("${TODAY}T06:55:00", Skip(TODAY, 44, skip = false))
            // O learns of the cancellation three minutes before its own backup ring.
            at("${TODAY}T07:02:00", Isolate(O, false))
            at("${TODAY}T07:05:30", ExpectRings(P, TODAY, listOf("${TODAY}T07:00:00")), ExpectRings(O, TODAY, listOf("${TODAY}T07:05:00")))
        },
    )

    private val plannedAgain = Scenario(
        "date-planned-again", "R1, R3", evening(), "${TODAY}T10:00:00",
        steps = steps {
            at(PLAN, SetAlarm(42, "07:00"))
            at("${TODAY}T06:50:00", Isolate(O, true))
            // 06:30 has passed, so P and B have no ring today any more. O does not know that and rings.
            at("${TODAY}T06:55:00", SetAlarm(43, "06:30"))
            at("${TODAY}T07:05:30", ExpectSound(O, true), Isolate(O, false))
            at("${TODAY}T07:06:00", Stop(O, TODAY))
            at("${TODAY}T07:10:00", SetAlarm(44, "07:20"))
            // The Stop was about 07:00. The new time is later, so it rings, and the synchronization does not end it.
            at("${TODAY}T07:21:00", ExpectRings(P, TODAY, listOf("${TODAY}T07:20:00")), ExpectRings(B, TODAY, listOf("${TODAY}T07:20:00")))
            at("${TODAY}T07:21:00", Partition(O, B, true), Partition(O, B, false))
            at("${TODAY}T07:22:00", ExpectSound(P, true), ExpectSound(B, true))
            at("${TODAY}T07:25:10", ExpectRings(O, TODAY, listOf("${TODAY}T07:05:00", "${TODAY}T07:25:00")), Stop(B, TODAY))
            at("${TODAY}T07:26:00", ExpectSound(P, false), ExpectSound(O, false))
        },
    )

    private val snoozeRepeated = Scenario(
        "snooze-repeated", "R3", evening(), "${TODAY}T10:00:00",
        steps = steps {
            at(PLAN, SetAlarm(42, "07:00"))
            at("${TODAY}T07:05:10", Isolate(P, true))
            at("${TODAY}T07:05:20", Snooze(O, TODAY, 60))
            // P learns of the Snooze from a snapshot of B, while its own sound goes on until 07:10.
            at("${TODAY}T07:06:40", Partition(P, B, false))
            at("${TODAY}T07:12:00", Partition(P, O, false))
            at("${TODAY}T07:13:00", ExpectRings(P, TODAY, listOf("${TODAY}T07:00:00")))
        },
    )

    /** The chosen time holds on the device where Snooze was pressed, and nobody rings before it (issue 88). */
    private val snoozeOnReserve = Scenario(
        "snooze-on-reserve", "R3", evening(), "${TODAY}T10:00:00",
        steps = steps {
            at(PLAN, SetAlarm(42, "07:00"))
            at("${TODAY}T07:05:10", Snooze(O, TODAY, 600))
            at("${TODAY}T07:05:20", ExpectTimers(O, TODAY, listOf("${TODAY}T07:15:10")), ExpectTimers(B, TODAY, listOf("${TODAY}T07:15:10")))
            at("${TODAY}T07:16:00", Snooze(B, TODAY, 600))
            at("${TODAY}T07:16:10", ExpectTimers(B, TODAY, listOf("${TODAY}T07:26:00")), ExpectTimers(O, TODAY, listOf("${TODAY}T07:31:00")))
            at("${TODAY}T07:31:10", ExpectSound(O, true), Stop(O, TODAY))
            at("${TODAY}T07:31:20", ExpectSound(B, false), ExpectPhase(P, TODAY, Phase.DISMISSED))
        },
    )

    private val movedAfterStop = Scenario(
        "moved-after-stop", "R1, R3", evening(), "${TODAY}T12:00:00",
        steps = steps {
            at(PLAN, SetAlarm(42, "07:00"))
            at("${TODAY}T07:01:00", Stop(B, TODAY))
            // O learns of the move only from a snapshot, after a label edit.
            at("${TODAY}T07:02:00", Isolate(O, true))
            at("${TODAY}T07:03:00", SetAlarm(43, "09:00"))
            at("${TODAY}T07:04:00", SetAlarm(44, "09:00"))
            at("${TODAY}T08:00:00", Isolate(O, false))
            at("${TODAY}T09:05:10", ExpectRings(B, TODAY, listOf("${TODAY}T07:00:00", "${TODAY}T09:00:00")), ExpectRings(O, TODAY, listOf("${TODAY}T09:05:00")))
            at("${TODAY}T09:06:00", Stop(O, TODAY))
            at("${TODAY}T09:07:00", ExpectPhase(P, TODAY, Phase.DISMISSED), ExpectPhase(B, TODAY, Phase.DISMISSED))
        },
    )

    private val hiddenMove = Scenario(
        "edit-hidden-by-dst", "R3", evening("2027-03-25T20:00:00"), "2027-03-26T12:00:00",
        steps = steps {
            at("2027-03-25T21:00:00", SetAlarm(1, "02:10", weekdays = listOf(5), officeOffsetSec = 0))
            at("2027-03-25T21:01:00", Isolate(O, true))
            // Both times fall into the missing hour, so the signal stays at 03:00. O does not get this edit.
            at("2027-03-25T21:02:00", SetAlarm(2, "02:20", weekdays = listOf(5), officeOffsetSec = 0))
            at("2027-03-26T00:00:10Z", Drop(Kind.ALARM_UPSERT, P, O, 10), Partition(O, B, false))
            at("2027-03-26T00:01:00Z", Stop(O, "2027-03-26"))
            at("2027-03-26T00:01:30Z", ExpectSound(B, false))
            at("2027-03-26T00:03:00Z", Isolate(O, false))
        },
    )

    val all: List<Scenario> =
        listOf(justBeforeStart, afterStart, lateUnskip, plannedAgain, snoozeRepeated, snoozeOnReserve, movedAfterStop, hiddenMove)
}
