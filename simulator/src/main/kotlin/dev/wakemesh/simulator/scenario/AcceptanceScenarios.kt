package dev.wakemesh.simulator.scenario

import dev.wakemesh.domain.model.Phase
import dev.wakemesh.domain.model.PresenceRule
import dev.wakemesh.domain.model.PresenceSource
import dev.wakemesh.domain.model.PresenceStatus
import dev.wakemesh.domain.model.ResultCode
import dev.wakemesh.protocol.Kind
import dev.wakemesh.simulator.net.Station.B
import dev.wakemesh.simulator.net.Station.O
import dev.wakemesh.simulator.net.Station.P
import dev.wakemesh.simulator.node.CrashPlan
import dev.wakemesh.simulator.node.CrashPoint
import dev.wakemesh.simulator.scenario.Step.*

/** RFC section 22, the part that does not need hardware. */
object AcceptanceScenarios {
    private const val PLAN = "2026-12-30T22:00:00"

    private val t01 = Scenario(
        "t01-autonomous", "T01", evening(), "${TODAY}T09:00:00", converges = false,
        steps = steps {
            at(PLAN, SetAlarm(42, "07:00"))
            at("2026-12-30T22:00:10", ExpectReceipt(P, B, TODAY, "${TODAY}T07:00:00"), ExpectReceipt(P, O, TODAY, "${TODAY}T07:05:00"))
            at("2026-12-30T22:10:00", PowerOff(P), Isolate(B, true), Isolate(O, true))
            at("${TODAY}T07:05:05", ExpectRings(B, TODAY, listOf("${TODAY}T07:00:00")), ExpectRings(O, TODAY, listOf("${TODAY}T07:05:00")))
            at("${TODAY}T07:20:00", ExpectPhase(B, TODAY, Phase.TIMED_OUT), ExpectPhase(O, TODAY, Phase.TIMED_OUT))
        },
    )

    private val t02 = Scenario(
        "t02-stop-without-phone", "T02", evening(), "${NEXT}T09:00:00",
        steps = steps {
            at(PLAN, SetAlarm(42, "07:00"))
            at("2026-12-30T22:10:00", PowerOff(P))
            at("${TODAY}T07:00:10", Stop(B, TODAY))
            at("${TODAY}T07:10:00", ExpectPhase(O, TODAY, Phase.DISMISSED), ExpectRings(O, TODAY, emptyList()), ExpectPhase(O, NEXT, Phase.ARMED))
            // The Stop has expired in the Outbox, P learns the outcome from the snapshot.
            at("2027-01-02T20:00:00", PowerOn(P))
            at("2027-01-02T20:01:00", ExpectPhase(P, TODAY, Phase.DISMISSED), ExpectUnconfirmed(B, TODAY, emptySet()))
            at("${NEXT}T07:05:05", ExpectRings(B, NEXT, listOf("${NEXT}T07:00:00")), ExpectRings(O, NEXT, listOf("${NEXT}T07:05:00")))
        },
    )

    private val t03 = Scenario(
        "t03-duplicate-snooze", "T03", evening(profile = DUPLICATING), "${TODAY}T10:00:00",
        steps = steps {
            at(PLAN, SetAlarm(42, "07:00"))
            at("${TODAY}T07:01:00", Snooze(B, TODAY, 600))
            at("${TODAY}T07:01:30", Replay(Kind.ALARM_SNOOZE, B, O), Replay(Kind.ALARM_SNOOZE, B, P))
            at("${TODAY}T07:02:00", ExpectTimers(B, TODAY, listOf("${TODAY}T07:11:00")), ExpectTimers(O, TODAY, listOf("${TODAY}T07:16:00")))
            at("${TODAY}T07:06:00", ExpectRings(O, TODAY, emptyList()))
            at("${TODAY}T07:16:05", ExpectRings(O, TODAY, listOf("${TODAY}T07:16:00")), Stop(O, TODAY))
        },
    )

    private val t04 = Scenario(
        "t04-partition-at-stop", "T04", evening(), "${TODAY}T10:00:00",
        steps = steps {
            at(PLAN, SetAlarm(42, "07:00"))
            at("${TODAY}T07:01:00", Isolate(O, true), Stop(B, TODAY))
            at("${TODAY}T07:01:05", ExpectUnconfirmed(B, TODAY, setOf(O)), ExpectPhase(P, TODAY, Phase.DISMISSED))
            at("${TODAY}T07:05:05", ExpectSound(O, true))
            at("${TODAY}T07:06:00", Isolate(O, false))
            at("${TODAY}T07:06:05", ExpectSound(O, false), ExpectPhase(O, TODAY, Phase.DISMISSED), ExpectUnconfirmed(B, TODAY, emptySet()))
            at("${TODAY}T09:00:00", ExpectRings(O, TODAY, listOf("${TODAY}T07:05:00")))
        },
    )

    private val t05 = Scenario(
        "t05-stop-against-snooze", "T05", evening(), "${NEXT}T09:00:00",
        steps = steps {
            at(PLAN, SetAlarm(42, "07:00"))
            at("${TODAY}T07:05:30", Isolate(B, true), Isolate(O, true))
            at("${TODAY}T07:06:00", Snooze(O, TODAY, 600), Stop(B, TODAY))
            at("${TODAY}T07:06:05", ExpectPhase(O, TODAY, Phase.SNOOZED), ExpectPhase(B, TODAY, Phase.DISMISSED))
            // B gets the Snooze after its Stop, O gets the Stop after its Snooze.
            at("${TODAY}T07:08:00", Isolate(B, false), Isolate(O, false))
            at("${TODAY}T07:08:10", ExpectPhase(O, TODAY, Phase.DISMISSED), ExpectPhase(B, TODAY, Phase.DISMISSED), ExpectPhase(P, TODAY, Phase.DISMISSED))
            at("${NEXT}T06:59:00", Replay(Kind.ALARM_DISMISS, B, O), Replay(Kind.ALARM_SNOOZE, O, B))
            at("${NEXT}T07:05:05", ExpectRings(B, NEXT, listOf("${NEXT}T07:00:00")), ExpectRings(O, NEXT, listOf("${NEXT}T07:05:00")))
        },
    )

    private val t09Spring = Scenario(
        "t09-dst-gap", "T09", evening("2027-03-25T20:00:00"), "2027-03-26T12:00:00",
        steps = steps {
            at("2027-03-25T21:00:00", SetAlarm(1, "02:30", weekdays = listOf(5)))
            // 02:30 does not exist on 26.03.2027: the first valid minute is 03:00 (+03:00).
            at("2027-03-25T21:00:10", ExpectTimers(B, "2027-03-26", listOf("2027-03-26T00:00:00Z")))
            at("2027-03-26T00:06:00Z", ExpectRings(B, "2027-03-26", listOf("2027-03-26T00:00:00Z")), Stop(B, "2027-03-26"))
        },
    )

    private val t09Autumn = Scenario(
        "t09-dst-overlap", "T09", evening("2027-10-30T20:00:00"), "2027-10-31T12:00:00",
        steps = steps {
            at("2027-10-30T21:00:00", SetAlarm(1, "01:30", weekdays = listOf(7)))
            at("2027-10-30T21:30:00", SetZone(P, "America/New_York"))
            at("2027-10-30T22:36:00Z", ExpectRings(P, "2027-10-31", listOf("2027-10-30T22:30:00Z")), Stop(P, "2027-10-31"))
            // 01:30 comes a second time an hour later and must stay silent.
            at("2027-10-31T01:00:00Z", ExpectRings(B, "2027-10-31", listOf("2027-10-30T22:30:00Z")), ExpectRings(P, "2027-10-31", listOf("2027-10-30T22:30:00Z")))
        },
    )

    private val t09Midnight = Scenario(
        "t09-snooze-over-midnight", "T09", evening("2026-12-30T21:00:00"), "${TODAY}T10:00:00",
        steps = steps {
            at("2026-12-30T21:30:00", SetAlarm(1, "23:55"))
            at("2026-12-30T23:56:00", Snooze(B, "2026-12-30", 600))
            at("2026-12-30T23:56:10", ExpectTimers(B, "2026-12-30", listOf("${TODAY}T00:06:00")), ExpectTimers(O, "2026-12-30", listOf("${TODAY}T00:11:00")))
            at("${TODAY}T00:06:10", ExpectSound(B, true), Stop(B, "2026-12-30"))
            at("${TODAY}T00:12:00", ExpectPhase(O, "2026-12-30", Phase.DISMISSED), ExpectTimers(B, TODAY, listOf("${TODAY}T23:55:00")))
        },
    )

    private val t10Stale = Scenario(
        "t10-stale-snapshot", "T10", evening(), "${TODAY}T10:00:00",
        steps = steps {
            at(PLAN, SetAlarm(42, "07:00"), SetAlarm(7, "06:00", alarm = 2))
            at("2026-12-30T22:01:00", Partition(P, B, true))
            at("2026-12-30T22:01:10", Partition(P, B, false))
            at("2026-12-30T22:02:00", DeleteAlarm(8, alarm = 2), SetAlarm(43, "07:10"))
            at("2026-12-30T22:02:30", ExpectRevision(B, 8, deleted = true, alarm = 2), ExpectRevision(B, 43))
            // The newest snapshot of P is still fresh, but older than both changes.
            at("2026-12-30T22:03:00", Replay(Kind.SNAPSHOT, P, B, index = -1), Replay(Kind.ALARM_UPSERT, P, B))
            at("2026-12-30T22:03:10", ExpectRevision(B, 8, deleted = true, alarm = 2), ExpectRevision(B, 43), ExpectTimers(B, TODAY, listOf("${TODAY}T07:10:00")))
            at("${TODAY}T07:10:10", ExpectRings(B, TODAY, emptyList(), alarm = 2), ExpectRings(B, TODAY, listOf("${TODAY}T07:10:00")), Stop(B, TODAY))
        },
    )

    private fun crash(name: String, point: CrashPoint, reboot: Boolean) = Scenario(
        "t10-crash-$name", "T10", evening(), "${TODAY}T10:00:00",
        steps = steps {
            at("2026-12-30T21:59:59", Crash(B, CrashPlan(point, reboot)))
            at(PLAN, SetAlarm(42, "07:00"))
            at("2026-12-30T22:01:00", ExpectTimers(B, TODAY, listOf("${TODAY}T07:00:00")), ExpectReceipt(P, B, TODAY, "${TODAY}T07:00:00"))
            // Once more while ringing: the sound comes back, the occurrence does not ring twice.
            at("${TODAY}T07:00:30", KillProcess(B))
            at("${TODAY}T07:00:40", ExpectSound(B, true))
            at("${TODAY}T07:01:00", Reboot(B))
            at("${TODAY}T07:02:00", ExpectSound(B, true), ExpectRings(B, TODAY, listOf("${TODAY}T07:00:00")), Stop(B, TODAY))
        },
    )

    private val t12Discharged = Scenario(
        "t12-phone-discharged-at-home", "T12", evening(), "${TODAY}T10:00:00", converges = false,
        steps = steps {
            at(PLAN, SetAlarm(42, "07:00", homePresence = PresenceRule.HOME_ONLY))
            at("${TODAY}T02:42:00", Presence(PresenceStatus.HOME_CONFIRMED, PresenceSource.AUTOMATIC, seq = 1, hours = 1))
            at("${TODAY}T02:43:00", PowerOff(P))
            at("${TODAY}T07:05:05", ExpectRings(B, TODAY, listOf("${TODAY}T07:00:00")), ExpectRings(O, TODAY, listOf("${TODAY}T07:05:00")))
        },
    )

    private val t12Away = Scenario(
        "t12-confirmed-exit", "T12", evening(), "${TODAY}T10:00:00",
        steps = steps {
            at(PLAN, SetAlarm(42, "07:00", homePresence = PresenceRule.HOME_ONLY))
            at("${TODAY}T05:30:00", Partition(P, O, true))
            at("${TODAY}T06:00:00", Presence(PresenceStatus.AWAY_CONFIRMED, PresenceSource.AUTOMATIC, seq = 1, hours = 10))
            // O was unreachable until the message had expired; the synchronization brings the state.
            at("${TODAY}T06:30:00", Partition(P, O, false))
            at("${TODAY}T07:06:00", ExpectRings(P, TODAY, listOf("${TODAY}T07:00:00")), ExpectPhase(B, TODAY, Phase.SUPPRESSED), ExpectPhase(O, TODAY, Phase.SUPPRESSED))
            at("${TODAY}T07:07:00", Stop(P, TODAY))
        },
    )

    private val t12Unreachable = Scenario(
        "t12-exit-not-delivered", "T12, R6", evening(), "${TODAY}T10:00:00",
        steps = steps {
            at(PLAN, SetAlarm(42, "07:00", homePresence = PresenceRule.HOME_ONLY))
            at("${TODAY}T05:30:00", Isolate(O, true))
            at("${TODAY}T06:00:00", Presence(PresenceStatus.AWAY_CONFIRMED, PresenceSource.MANUAL, seq = 1, hours = 48))
            at("${TODAY}T07:06:00", ExpectPhase(B, TODAY, Phase.SUPPRESSED), ExpectRings(O, TODAY, listOf("${TODAY}T07:05:00")))
            at("${TODAY}T07:07:00", Isolate(O, false), Stop(P, TODAY))
        },
    )

    private val t15Snapshot = Scenario(
        "t15-truncated-snapshot", "T15", evening().copy(snapshotPageRecords = 1), "${NEXT}T06:00:00",
        steps = steps {
            at(PLAN, SetAlarm(42, "07:00"), SetAlarm(7, "06:00", alarm = 2))
            at("2026-12-30T22:01:00", Isolate(B, true))
            at("2026-12-30T22:02:00", DeleteAlarm(8, alarm = 2), SetAlarm(43, "07:10"))
            // Both changes expire in 24 h; only one page of the snapshot arrives.
            at("2026-12-31T21:59:59", Drop(Kind.ALARM_UPSERT, P, B, 1000), Drop(Kind.ALARM_DELETE, P, B, 1000), Drop(Kind.SNAPSHOT, P, B, 4))
            at("${TODAY}T22:01:59", Isolate(B, false))
            at("${TODAY}T22:02:00.500", ExpectRevision(B, 42), ExpectRevision(B, 7, alarm = 2), ExpectTimers(B, NEXT, listOf("${NEXT}T07:00:00")))
            at("${TODAY}T22:05:00", ExpectRevision(B, 43), ExpectRevision(B, 8, deleted = true, alarm = 2), ExpectTimers(B, NEXT, listOf("${NEXT}T07:10:00")))
        },
    )

    private val t15Revoked = Scenario(
        "t15-revoked-peer", "T15", evening(), "${TODAY}T10:00:00", converges = false,
        steps = steps {
            at(PLAN, SetAlarm(42, "07:00"))
            at("2026-12-30T22:30:00", SetMembers(listOf(P, B), epoch = 2, members = listOf(P, B)))
            at("${TODAY}T07:05:10", ExpectSound(B, true), Stop(O, TODAY))
            at("${TODAY}T07:06:00", ExpectSound(B, true), ExpectPhase(B, TODAY, Phase.RINGING), ExpectUnconfirmed(O, TODAY, setOf(P, B)))
            // An old frame of a member that has not yet learned the new epoch is refused as well.
            at("${TODAY}T07:07:00", SetMembers(listOf(B), epoch = 3, members = listOf(P, B)), Stop(P, TODAY))
            at("${TODAY}T07:07:10", ExpectSound(B, true), ExpectPhase(P, TODAY, Phase.DISMISSED))
            at("${TODAY}T07:08:00", Stop(B, TODAY))
        },
    )

    private val t16 = Scenario(
        "t16-outbox-after-ttl", "T16", evening(), "2027-01-04T10:00:00",
        steps = steps {
            at(PLAN, SetAlarm(42, "07:00"))
            at("2026-12-30T22:30:00", Isolate(P, true))
            at("2026-12-30T22:31:00", SetAlarm(43, "06:30"))
            at("${TODAY}T06:31:00", ExpectSound(P, true), Stop(P, TODAY))
            at("${TODAY}T07:00:10", ExpectSound(B, true), Stop(B, TODAY))
            at("2027-01-02T12:00:00", ExpectRevision(B, 42), Isolate(P, false))
            at("2027-01-02T12:01:00", ExpectRevision(B, 43), ExpectRevision(O, 43), ExpectSound(B, false), ExpectReceipt(P, O, NEXT, "${NEXT}T06:35:00"))
            at("${NEXT}T07:06:00", ExpectRings(B, NEXT, listOf("${NEXT}T06:30:00")), ExpectRings(O, NEXT, listOf("${NEXT}T06:35:00")), ExpectRings(P, TODAY, listOf("${TODAY}T06:30:00")))
        },
    )

    private val clockJump = Scenario(
        "clock-jump", "R1 after a wrong clock", evening(), "${TODAY}T10:00:00",
        steps = steps {
            at(PLAN, SetAlarm(42, "07:00"))
            at("2026-12-30T23:00:00", SetClock(B, "${TODAY}T12:00:00"))
            at("2026-12-30T23:10:00", SetClock(B, "2026-12-30T23:10:00"))
            at("${TODAY}T07:00:10", ExpectRings(B, TODAY, listOf("${TODAY}T07:00:00")), Stop(B, TODAY))
            at("${TODAY}T07:01:00", SetClock(B, "${TODAY}T06:30:00"))
            at("${TODAY}T07:20:00", SetClock(B, "${TODAY}T07:20:00"))
            at("${TODAY}T09:00:00", ExpectRings(B, TODAY, listOf("${TODAY}T07:00:00")))
        },
    )

    private val publicStop = Scenario(
        "locked-screen-rights", "R3", evening(), "${TODAY}T10:00:00",
        steps = steps {
            at(PLAN, SetAlarm(42, "07:00"))
            at("2026-12-30T23:00:00", Stop(B, TODAY, ResultCode.REJECTED), Stop(B, NEXT, ResultCode.REJECTED), Snooze(B, TODAY, 60, ResultCode.REJECTED))
            at("${TODAY}T07:00:10", Stop(B, NEXT, ResultCode.REJECTED), Stop(B, TODAY))
        },
    )

    val all: List<Scenario> = listOf(
        DemoScenarios.main, DemoScenarios.partition, t01, t02, t03, t04, t05, t09Spring, t09Autumn, t09Midnight, t10Stale,
        crash("before-commit", CrashPoint.BEFORE_COMMIT, reboot = false),
        crash("after-commit", CrashPoint.AFTER_COMMIT, reboot = false),
        crash("after-commit-reboot", CrashPoint.AFTER_COMMIT, reboot = true),
        crash("after-arm", CrashPoint.AFTER_ARM, reboot = false),
        crash("after-arm-reboot", CrashPoint.AFTER_ARM, reboot = true),
        t12Discharged, t12Away, t12Unreachable, t15Snapshot, t15Revoked, t16, clockJump, publicStop,
    ) + ChangeScenarios.all + ModelScenarios.all + CloudScenarios.all
}
