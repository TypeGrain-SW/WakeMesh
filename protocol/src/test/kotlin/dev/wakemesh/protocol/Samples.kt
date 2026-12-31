package dev.wakemesh.protocol

import dev.wakemesh.protocol.fixtures.Scenario
import dev.wakemesh.protocol.v1.Ack
import dev.wakemesh.protocol.v1.AlarmDelete
import dev.wakemesh.protocol.v1.AlarmRevision
import dev.wakemesh.protocol.v1.AlarmSkip
import dev.wakemesh.protocol.v1.AlarmTriggered
import dev.wakemesh.protocol.v1.DeviceStatus
import dev.wakemesh.protocol.v1.Hello
import dev.wakemesh.protocol.v1.OccurrenceOutcome
import dev.wakemesh.protocol.v1.PresenceUpdate
import dev.wakemesh.protocol.v1.ProtocolVersion
import dev.wakemesh.protocol.v1.Snapshot
import dev.wakemesh.protocol.v1.SnapshotRecord
import dev.wakemesh.protocol.v1.SyncRequest

/** One valid payload per kind. */
object Samples {
    const val OTHER_ALARM = "30000000-0000-4000-8000-000000000002"
    const val SNAPSHOT = "50000000-0000-4000-8000-000000000001"

    val header = Scenario.header(100, Scenario.B, Scenario.O, Scenario.T0701)

    fun hello(): Hello.Builder = Hello.newBuilder()
        .addSupportedVersions(ProtocolVersion.newBuilder().setMajor(1).setMinor(0))
        .addCapabilities("lan")
        .setDeviceRole("BEDROOM")
        .setEpoch(1)

    fun status(): DeviceStatus.Builder = DeviceStatus.newBuilder()
        .setSeq(7)
        .setPowerMode("EXTERNAL_POWER")
        .setReadiness("READY")
        .setLastSyncUtcMs(Scenario.PLANNED_AT)

    fun syncRequest(): SyncRequest.Builder = SyncRequest.newBuilder()
        .addRevisionVector(AlarmRevision.newBuilder().setAlarmId(Scenario.ALARM).setRevision(41))
        .addActiveIds(Scenario.OCCURRENCE)
        .setCursor("next")

    fun delete(alarmId: String = OTHER_ALARM): AlarmDelete.Builder =
        AlarmDelete.newBuilder().setAlarmId(alarmId).setRevision(43)

    fun outcome(): OccurrenceOutcome.Builder = OccurrenceOutcome.newBuilder()
        .setOccurrenceId(Scenario.OCCURRENCE)
        .setPlanRevision(42)
        .setRound(1)
        .setState("SNOOZED")
        .setResumeUtcMs(Scenario.T0711)

    fun snapshot(): Snapshot.Builder = Snapshot.newBuilder()
        .setSnapshotId(SNAPSHOT)
        .setWriterId(Scenario.P)
        .setWatermark(43)
        .setPage(1)
        .setTotal(1)
        .addRecords(SnapshotRecord.newBuilder().setAlarm(Scenario.upsert()))
        .addRecords(SnapshotRecord.newBuilder().setDeletion(delete()))
        .addRecords(SnapshotRecord.newBuilder().setOutcome(outcome()))

    fun triggered(): AlarmTriggered.Builder = AlarmTriggered.newBuilder()
        .setOccurrenceId(Scenario.OCCURRENCE)
        .setPlanRevision(42)
        .setAudioState("PLAYING")

    fun skip(): AlarmSkip.Builder =
        AlarmSkip.newBuilder().setOccurrenceId(Scenario.OCCURRENCE).setRevision(43).setSkip(false)

    fun presence(): PresenceUpdate.Builder = PresenceUpdate.newBuilder()
        .setOwnerId(Scenario.P)
        .setSeq(9)
        .setState("AWAY_CONFIRMED")
        .setObservedUtcMs(Scenario.T0700)
        .setValidUntilUtcMs(Scenario.T0711)
        .setManual(true)

    fun ack(result: String, reason: String = ""): Ack.Builder =
        Ack.newBuilder().setInReplyTo(Scenario.messageId(5)).setResult(result).setReason(reason).setRevision(42)

    val payloads: List<Payload> = listOf(
        Payload.Hello(hello().build()),
        Payload.Heartbeat(status().build()),
        Payload.DeviceStatus(status().build()),
        Payload.SyncRequest(syncRequest().build()),
        Payload.Snapshot(snapshot().build()),
        Payload.AlarmUpsert(Scenario.upsert()),
        Payload.AlarmDelete(delete().build()),
        Payload.AlarmArmed(Scenario.armed(0, Scenario.T0700)),
        Payload.AlarmTriggered(triggered().build()),
        Payload.AlarmDismiss(Scenario.action(0)),
        Payload.AlarmSnooze(Scenario.action(1, Scenario.T0711)),
        Payload.AlarmSkip(skip().build()),
        Payload.PresenceUpdate(presence().build()),
        Payload.Membership(Scenario.membership()),
        Payload.Ack(Scenario.applied(Scenario.messageId(5), Scenario.T0716)),
        Payload.Error(ack("REJECTED", "FORBIDDEN").build()),
    )
}
