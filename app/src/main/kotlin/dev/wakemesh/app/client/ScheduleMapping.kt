package dev.wakemesh.app.client

import dev.wakemesh.app.ui.schedule.AlarmDraft
import dev.wakemesh.app.ui.schedule.AlarmItem
import dev.wakemesh.app.ui.schedule.ArmedState
import dev.wakemesh.app.ui.schedule.RepeatMode
import dev.wakemesh.app.ui.schedule.RiskState
import dev.wakemesh.app.ui.schedule.ScheduleSnapshot
import dev.wakemesh.app.ui.schedule.Station
import dev.wakemesh.app.ui.schedule.StationStatus
import dev.wakemesh.runtime.core.ReadinessIssue
import dev.wakemesh.runtime.core.ipc.AlarmParcel
import dev.wakemesh.runtime.core.ipc.AlarmViewParcel
import dev.wakemesh.runtime.core.ipc.ScheduleParcel
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

private const val MINUTES_PER_HOUR = 60

internal fun ScheduleParcel.toSnapshot() = ScheduleSnapshot(
    zone = ZoneId.of(zoneId),
    // Pairing (A08) adds the other stations.
    stations = listOf(Station(selfId, name = null)),
    alarms = alarms.map { it.toItem(selfId) },
    issues = issues.map(ReadinessIssue::valueOf).toSet(),
    canEdit = canEdit,
    devices = devices.map { it.toLinked() },
)

private fun AlarmViewParcel.toItem(selfId: String) = AlarmItem(
    draft = alarm.toDraft(),
    status = listOf(StationStatus(selfId, ArmedState.valueOf(armed), null, RiskState.valueOf(risk))),
    nextDate = nextDate?.let(LocalDate::parse),
    nextUtcMs = nextUtcMs.takeIf { it >= 0 },
    skippedDates = skippedDates.map(LocalDate::parse),
)

private fun AlarmParcel.toDraft() = AlarmDraft(
    alarmId = alarmId,
    baseRevision = baseRevision,
    enabled = enabled,
    time = LocalTime.of(minuteOfDay / MINUTES_PER_HOUR, minuteOfDay % MINUTES_PER_HOUR),
    zone = zoneId?.let(ZoneId::of),
    repeat = if (oneShotDate == null) RepeatMode.WEEKLY else RepeatMode.ONCE,
    isoDays = isoDays.toSet(),
    oneShotDate = oneShotDate?.let(LocalDate::parse),
    targets = targetIds.zip(targetOffsetsSec.asIterable()).toMap(),
    snoozeSec = snoozeSec,
    label = label,
)

/** Expects a normalized draft: exactly one repeat mode is filled in. */
internal fun AlarmDraft.toParcel() = AlarmParcel().also {
    val stations = targets.toList()
    it.alarmId = alarmId
    it.baseRevision = baseRevision ?: 0
    it.enabled = enabled
    it.minuteOfDay = time.hour * MINUTES_PER_HOUR + time.minute
    it.zoneId = zone?.id
    it.isoDays = isoDays.sorted().toIntArray()
    it.oneShotDate = oneShotDate?.toString()
    it.targetIds = stations.map { (id, _) -> id }.toTypedArray()
    it.targetOffsetsSec = stations.map { (_, offset) -> offset }.toIntArray()
    it.snoozeSec = snoozeSec
    it.label = label
}
