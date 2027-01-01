package dev.wakemesh.delivery

import dev.wakemesh.domain.model.AlarmId
import dev.wakemesh.domain.model.AlarmSpec
import dev.wakemesh.domain.model.AlarmTarget
import dev.wakemesh.domain.model.DeviceId
import dev.wakemesh.domain.model.Input
import dev.wakemesh.domain.model.OccurrenceId
import dev.wakemesh.domain.model.OccurrenceStamp
import dev.wakemesh.domain.model.Origin
import dev.wakemesh.domain.model.Outbound
import dev.wakemesh.domain.model.PresenceReport
import dev.wakemesh.domain.model.PresenceRule
import dev.wakemesh.domain.model.PresenceSource
import dev.wakemesh.domain.model.PresenceStatus
import dev.wakemesh.domain.model.UnknownPolicy
import dev.wakemesh.protocol.AudioState
import dev.wakemesh.protocol.Payload
import dev.wakemesh.protocol.v1.AlarmArmed
import dev.wakemesh.protocol.v1.AlarmDelete
import dev.wakemesh.protocol.v1.AlarmSkip
import dev.wakemesh.protocol.v1.AlarmTriggered
import dev.wakemesh.protocol.v1.AlarmUpsert
import dev.wakemesh.protocol.v1.Occurrence
import dev.wakemesh.protocol.v1.OccurrenceAction
import dev.wakemesh.protocol.v1.PresenceUpdate
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import dev.wakemesh.protocol.v1.AlarmSpec as WireSpec
import dev.wakemesh.protocol.v1.AlarmTarget as WireTarget

/**
 * Business messages, domain to WM/1. Domain IDs must already be canonical UUIDs.
 *
 * Losses: [AlarmSpec.privateLabel] is never sent; an audio start is reported as PLAYING.
 *
 * @param ownerId author of a presence report.
 */
fun Outbound.toPayload(ownerId: DeviceId): Payload = when (this) {
    is Outbound.Upsert -> Payload.AlarmUpsert(toWire(spec, stamps))
    is Outbound.Delete -> Payload.AlarmDelete(toWireDelete(alarmId, revision))
    is Outbound.Skip -> Payload.AlarmSkip(
        AlarmSkip.newBuilder().setOccurrenceId(occurrenceId.toString()).setRevision(revision).setSkip(skip).build(),
    )
    is Outbound.Stop -> Payload.AlarmDismiss(action(occurrenceId, planRevision, round).build())
    is Outbound.Snooze -> {
        val action = action(occurrenceId, planRevision, round).setResumeUtcMs(resumeUtcMs)
        if (fromOffsetSec > 0) action.setFromOffsetSec(fromOffsetSec)
        Payload.AlarmSnooze(action.build())
    }
    is Outbound.Armed -> Payload.AlarmArmed(
        AlarmArmed.newBuilder()
            .setAlarmId(occurrenceId.alarmId.value)
            .setOccurrenceId(occurrenceId.toString())
            .setRevision(planRevision)
            .setRound(round)
            .setTriggerUtcMs(triggerUtcMs)
            .build(),
    )
    is Outbound.Triggered -> Payload.AlarmTriggered(
        AlarmTriggered.newBuilder()
            .setOccurrenceId(occurrenceId.toString())
            .setPlanRevision(planRevision)
            .setRound(round)
            .setAudioState(AudioState.PLAYING.name)
            .build(),
    )
    is Outbound.Presence -> Payload.PresenceUpdate(
        PresenceUpdate.newBuilder()
            .setOwnerId(ownerId.value)
            .setSeq(seq)
            .setState(report.status.name)
            .setObservedUtcMs(report.observedUtcMs)
            .setValidUntilUtcMs(report.validUntilUtcMs)
            .setManual(source == PresenceSource.MANUAL)
            .build(),
    )
}

/**
 * A payload validated by WireCodec as an engine input. Null for kinds without a domain input:
 * session, status, sync, snapshot, membership, acknowledgement and ALARM_TRIGGERED.
 */
fun Payload.toInput(origin: Origin.Remote): Input? = when (this) {
    is Payload.AlarmUpsert -> message.toInput(origin)
    is Payload.AlarmDelete -> Input.DeleteAlarm(origin, AlarmId(message.alarmId), message.revision)
    is Payload.AlarmSkip ->
        Input.SkipOccurrence(origin, occurrenceId(message.occurrenceId), message.revision, message.skip)
    is Payload.AlarmDismiss ->
        Input.RemoteStop(origin, occurrenceId(message.occurrenceId), message.planRevision, message.round)
    is Payload.AlarmSnooze -> Input.RemoteSnooze(
        origin,
        occurrenceId(message.occurrenceId),
        message.planRevision,
        message.round,
        message.resumeUtcMs,
        message.fromOffsetSec,
    )
    is Payload.AlarmArmed -> Input.PeerArmed(
        origin,
        occurrenceId(message.occurrenceId),
        message.revision,
        message.round,
        message.triggerUtcMs,
    )
    is Payload.PresenceUpdate -> message.toInput(origin)
    is Payload.Hello, is Payload.Heartbeat, is Payload.DeviceStatus, is Payload.SyncRequest,
    is Payload.Snapshot, is Payload.AlarmTriggered, is Payload.Membership, is Payload.Ack, is Payload.Error,
    -> null
}

/** The message was validated, so the text is always a proper occurrence ID. */
fun occurrenceId(text: String): OccurrenceId = requireNotNull(OccurrenceId.parse(text)) { "not an occurrence ID" }

internal fun toWire(spec: AlarmSpec, stamps: List<OccurrenceStamp>): AlarmUpsert = AlarmUpsert.newBuilder()
    .setSpec(spec.toWire())
    .addAllOccurrences(
        stamps.sortedBy { it.date }.map {
            Occurrence.newBuilder()
                .setOccurrenceId(OccurrenceId(spec.alarmId, it.date).toString())
                .setBaseUtcMs(it.baseUtcMs)
                .setSkipped(it.skipped)
                .apply { it.skipRevision?.let(::setSkipRevision) }
                .apply { it.movedRevision?.let(::setMovedRevision) }
                .build()
        },
    )
    .build()

internal fun toWireDelete(alarmId: AlarmId, revision: Long): AlarmDelete =
    AlarmDelete.newBuilder().setAlarmId(alarmId.value).setRevision(revision).build()

internal fun AlarmUpsert.toInput(origin: Origin.Remote): Input.UpsertAlarm = Input.UpsertAlarm(
    origin,
    spec.toDomain(),
    occurrencesList.map {
        val skipRevision = if (it.hasSkipRevision()) it.skipRevision else null
        val movedRevision = if (it.hasMovedRevision()) it.movedRevision else null
        OccurrenceStamp(occurrenceId(it.occurrenceId).date, it.baseUtcMs, it.skipped, skipRevision, movedRevision)
    },
)

private fun AlarmSpec.toWire(): WireSpec = WireSpec.newBuilder()
    .setAlarmId(alarmId.value)
    .setRevision(revision)
    .setWriterId(writerId.value)
    .setEnabled(enabled)
    .setZoneId(zoneId.id)
    // Minute precision is guaranteed by the domain type, so the text is always HH:MM.
    .setLocalTime(localTime.toString())
    .addAllWeekdays(weekdays.map { it.value }.sorted())
    .setOneShotDate(oneShotDate?.toString().orEmpty())
    .setUnknownPolicy(unknownPolicy.name)
    .setSnoozeSec(snoozeSec)
    .addAllTargets(
        targets.map {
            WireTarget.newBuilder()
                .setDeviceId(it.deviceId.value)
                .setOffsetSec(it.offsetSec)
                .setPresence(it.presence.name)
                .setSoundProfile(it.soundProfile)
                .build()
        },
    )
    .also { if (movedRevision > 0) it.setMovedRevision(movedRevision) }
    .build()

private fun WireSpec.toDomain(): AlarmSpec = AlarmSpec(
    alarmId = AlarmId(alarmId),
    revision = revision,
    writerId = DeviceId(writerId),
    zoneId = ZoneId.of(zoneId),
    localTime = LocalTime.parse(localTime),
    targets = targetsList.map {
        AlarmTarget(
            DeviceId(it.deviceId),
            it.offsetSec,
            PresenceRule.valueOf(it.presence),
            it.soundProfile.ifEmpty { AlarmTarget.DEFAULT_SOUND },
        )
    },
    weekdays = weekdaysList.map(DayOfWeek::of).toSet(),
    oneShotDate = oneShotDate.ifEmpty { null }?.let(LocalDate::parse),
    enabled = enabled,
    unknownPolicy = UnknownPolicy.valueOf(unknownPolicy),
    snoozeSec = snoozeSec,
    movedRevision = if (hasMovedRevision()) movedRevision else 0,
)

private fun PresenceUpdate.toInput(origin: Origin.Remote): Input.PresenceUpdate = Input.PresenceUpdate(
    origin,
    seq,
    if (manual) PresenceSource.MANUAL else PresenceSource.AUTOMATIC,
    PresenceReport(status(state), observedUtcMs, validUntilUtcMs),
)

/** The domain has no separate OFFLINE_HOME: RFC section 11 treats it as HOME_PROBABLE. */
private fun status(wire: String): PresenceStatus =
    PresenceStatus.entries.firstOrNull { it.name == wire } ?: PresenceStatus.HOME_PROBABLE

private fun action(id: OccurrenceId, planRevision: Long, round: Int): OccurrenceAction.Builder =
    OccurrenceAction.newBuilder().setOccurrenceId(id.toString()).setPlanRevision(planRevision).setRound(round)
