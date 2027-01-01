package dev.wakemesh.simulator.scenario

import dev.wakemesh.domain.model.Phase
import dev.wakemesh.protocol.Kind
import dev.wakemesh.simulator.net.Station.B
import dev.wakemesh.simulator.net.Station.O
import dev.wakemesh.simulator.net.Station.P
import dev.wakemesh.simulator.node.CrashPlan
import dev.wakemesh.simulator.node.CrashPoint
import dev.wakemesh.simulator.scenario.Step.*

/** The phone is away from the home network, and the relay is the only way (M5, ADR-009). */
object CloudScenarios {
    private const val PLAN = "2026-12-30T22:00:00"
    private const val AWAY = "2026-12-30T22:10:00"

    private val plan = Scenario(
        "cloud-plan-from-afar", "M5", evening(), "${TODAY}T10:00:00",
        steps = steps {
            at(PLAN, CloudOn(), SetAlarm(42, "07:00"))
            at(AWAY, Isolate(P, true))
            at("2026-12-30T23:00:00", SetAlarm(43, "06:30"))
            at("2026-12-30T23:00:05", ExpectRevision(B, 43), ExpectRevision(O, 43))
            at("2026-12-30T23:00:06", ExpectReceipt(P, B, TODAY, "${TODAY}T06:30:00"), ExpectReceipt(P, O, TODAY, "${TODAY}T06:35:00"))
            at("2026-12-30T23:00:07", ExpectOutbox(P, B, Kind.ALARM_UPSERT, 0), ExpectOutbox(P, O, Kind.ALARM_UPSERT, 0))
            at("${TODAY}T06:30:10", ExpectSound(B, true), Stop(P, TODAY))
            at("${TODAY}T06:30:12", ExpectSound(B, false), ExpectPhase(O, TODAY, Phase.DISMISSED))
            at("${TODAY}T09:00:00", ExpectUnconfirmed(P, TODAY, emptySet()), ExpectPosts(60))
        },
    )

    private val asleep = Scenario(
        "cloud-never-there-together", "M5", evening(), "2027-01-06T10:00:00",
        steps = steps {
            at(PLAN, CloudOn(), SetAlarm(42, "07:00"))
            at(AWAY, Isolate(P, true), CloudOffline(B, true))
            at("2026-12-30T23:00:00", SetAlarm(43, "06:30"))
            at("2026-12-30T23:30:00", CloudOffline(P, true))
            at("2026-12-31T03:00:00", ExpectRevision(B, 42), CloudOffline(B, false))
            at("2026-12-31T03:00:05", ExpectRevision(B, 43), ExpectOutbox(P, B, Kind.ALARM_UPSERT, 1))
            at("2026-12-31T03:30:00", CloudOffline(B, true))
            at("2026-12-31T04:00:00", CloudOffline(P, false))
            at("2026-12-31T04:00:05", ExpectOutbox(P, B, Kind.ALARM_UPSERT, 0), ExpectReceipt(P, B, TODAY, "${TODAY}T06:30:00"))
            // They take turns for days. They must not ask each other for ever.
            for (day in 1..5) {
                at("2027-01-0${day}T12:00:00", CloudOffline(P, true), CloudOffline(B, false))
                at("2027-01-0${day}T18:00:00", CloudOffline(B, true), CloudOffline(P, false))
            }
            at("2027-01-06T09:00:00", CloudOffline(B, false), ExpectPosts(700))
        },
    )

    private val stop = Scenario(
        "cloud-stop-between-stations", "T02 through the relay", evening(), "${TODAY}T10:00:00",
        steps = steps {
            at(PLAN, CloudOn(), SetAlarm(42, "07:00"))
            at("2026-12-30T22:30:00", Partition(B, O, true))
            at("${TODAY}T07:00:10", Stop(B, TODAY))
            at("${TODAY}T07:06:00", ExpectRings(O, TODAY, emptyList()), ExpectPhase(O, TODAY, Phase.DISMISSED))
        },
    )

    private val t16 = Scenario(
        "t16-cloud-after-ttl", "T16", evening(), "2027-01-04T10:00:00",
        steps = steps {
            at(PLAN, CloudOn(), SetAlarm(42, "07:00"))
            at("2026-12-30T22:30:00", Isolate(P, true), CloudOffline(P, true))
            at("2026-12-30T22:31:00", SetAlarm(43, "06:30"))
            at("${TODAY}T06:31:00", ExpectSound(P, true), Stop(P, TODAY))
            at("${TODAY}T07:00:10", ExpectSound(B, true), Stop(B, TODAY))
            at("2027-01-02T12:00:00", ExpectRevision(B, 42), CloudOffline(P, false))
            at("2027-01-02T12:02:00", ExpectRevision(B, 43), ExpectRevision(O, 43), ExpectSound(B, false), ExpectReceipt(P, O, NEXT, "${NEXT}T06:35:00"))
            at("${NEXT}T07:06:00", ExpectRings(B, NEXT, listOf("${NEXT}T06:30:00")), ExpectRings(O, NEXT, listOf("${NEXT}T06:35:00")), ExpectRings(P, TODAY, listOf("${TODAY}T06:30:00")))
        },
    )

    private val overflow = Scenario(
        "t15-cloud-full-mailbox", "T15", evening().copy(snapshotPageRecords = 2), "${NEXT}T10:00:00",
        steps = steps {
            at(PLAN, CloudOn(limit = 12), SetAlarm(42, "07:00"))
            at(AWAY, Isolate(P, true), CloudOffline(B, true))
            for (number in 0..9) at("2026-12-30T23:0$number:00", SetAlarm(43L + number, "06:3$number"))
            at("2026-12-31T01:00:00", ExpectRevision(B, 42), CloudOffline(B, false))
            at("2026-12-31T01:05:00", ExpectRevision(B, 52), ExpectReceipt(P, B, TODAY, "${TODAY}T06:39:00"), ExpectLosses(1..4))
        },
    )

    /** Not even one answer fits. The stations must not ask without a pause, and must ring by the plan they have. */
    private val tiny = Scenario(
        "t15-cloud-tiny-mailbox", "T15", evening().copy(snapshotPageRecords = 2), "${TODAY}T10:00:00",
        steps = steps {
            at(PLAN, CloudOn(limit = 2), SetAlarm(42, "07:00"))
            at(AWAY, Isolate(P, true))
            at("2026-12-30T23:00:00", SetAlarm(43, "06:30"))
            at("${TODAY}T06:30:10", ExpectRevision(B, 43), ExpectSound(B, true), Stop(B, TODAY))
            at("${TODAY}T09:00:00", ExpectLosses(1..300), ExpectPosts(5_000))
        },
    )

    /** The frame was sealed for the previous membership while the station was offline. */
    private val epoch = Scenario(
        "cloud-old-epoch", "M5", evening(), "${TODAY}T10:00:00",
        steps = steps {
            at(PLAN, CloudOn(), SetAlarm(42, "07:00"))
            at(AWAY, Isolate(P, true), CloudOffline(B, true))
            at("2026-12-30T23:00:00", SetAlarm(43, "06:30"))
            at("2026-12-30T23:30:00", SetMembers(listOf(P, B, O), epoch = 2, members = listOf(P, B, O)))
            at("2026-12-31T01:00:00", CloudOffline(B, false))
            at("2026-12-31T01:02:00", ExpectRevision(B, 43), ExpectReceipt(P, B, TODAY, "${TODAY}T06:30:00"))
        },
    )

    /** The phone still holds the plan when the composition changes, and has to seal it again. */
    private val held = Scenario(
        "cloud-held-over-change", "M5", evening(), "${TODAY}T10:00:00",
        steps = steps {
            at(PLAN, CloudOn(), SetAlarm(42, "07:00"))
            at(AWAY, Isolate(P, true), CloudOffline(P, true))
            at("2026-12-30T23:00:00", SetAlarm(43, "06:30"))
            at("2026-12-30T23:30:00", SetMembers(listOf(P, B, O), epoch = 2, members = listOf(P, B, O)))
            at("2026-12-31T01:00:00", ExpectRevision(B, 42), CloudOffline(P, false))
            at("2026-12-31T01:00:05", ExpectRevision(B, 43), ExpectRevision(O, 43), ExpectReceipt(P, B, TODAY, "${TODAY}T06:30:00"))
        },
    )

    /** The owner removes the office tablet from afar: nothing more goes to it, and B follows the plan. */
    private val revoked = Scenario(
        "cloud-revoked-station", "M5", evening(), "${TODAY}T10:00:00", converges = false,
        steps = steps {
            at(PLAN, CloudOn(), SetAlarm(42, "07:00"))
            at(AWAY, Isolate(P, true), Isolate(O, true))
            at("2026-12-30T22:30:00", SetMembers(listOf(P, B), epoch = 2, members = listOf(P, B)))
            // The removal is a change of the plan, too.
            at("2026-12-30T23:00:00", SetAlarm(44, "06:30"))
            at("2026-12-30T23:02:00", ExpectRevision(B, 44), ExpectRevision(O, 42), ExpectPosts(40))
        },
    )

    private val crashes = CrashPoint.entries.flatMap { point ->
        listOf(false, true).map { reboot ->
            Scenario(
                "cloud-crash-${point.name.lowercase().replace('_', '-')}${if (reboot) "-reboot" else ""}", "M5", evening(), "${TODAY}T10:00:00",
                steps = steps {
                    at(PLAN, CloudOn(), SetAlarm(42, "07:00"))
                    at(AWAY, Isolate(P, true))
                    at("2026-12-30T22:59:59", Crash(B, CrashPlan(point, reboot)))
                    at("2026-12-30T23:00:00", SetAlarm(43, "06:30"))
                    at("2026-12-30T23:05:00", ExpectRevision(B, 43), ExpectReceipt(P, B, TODAY, "${TODAY}T06:30:00"))
                },
            )
        }
    }

    val all: List<Scenario> = crashes + listOf(epoch, held, revoked, plan, asleep, stop, t16, overflow, tiny)
}
