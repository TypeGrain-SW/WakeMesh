package dev.wakemesh.runtime.core.ipc

import dev.wakemesh.domain.model.AlarmSpec
import dev.wakemesh.domain.model.PresenceRule
import dev.wakemesh.domain.publicapi.PublicAction
import dev.wakemesh.domain.publicapi.PublicMode
import dev.wakemesh.domain.publicapi.PublicReadiness
import dev.wakemesh.domain.publicapi.PublicRinging
import dev.wakemesh.domain.publicapi.PublicStationState
import dev.wakemesh.runtime.core.AlarmEdit
import dev.wakemesh.runtime.core.AlarmView
import dev.wakemesh.runtime.core.DeviceView
import dev.wakemesh.runtime.core.PrivateView
import dev.wakemesh.runtime.core.PublicSnapshot
import dev.wakemesh.runtime.core.TargetView
import java.time.DateTimeException
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

private const val ABSENT = -1

/** Copies the public values one by one; a new field of the state does not cross the process by itself. */
fun PublicSnapshot.toParcel() = PublicStateParcel().also {
    it.mode = station.mode.name
    it.readiness = station.readiness.name
    it.batteryPercent = station.batteryPercent ?: ABSENT
    it.externalPower = when (station.externalPower) {
        true -> 1
        false -> 0
        null -> ABSENT
    }
    it.ringToken = station.ringing?.token
    it.canStop = station.ringing?.allowedActions?.contains(PublicAction.STOP) == true
    it.canSnooze = station.ringing?.allowedActions?.contains(PublicAction.SNOOZE) == true
    it.snoozeSec = station.ringing?.snoozeSec ?: 0
    it.snoozedUntilUtcMs = station.snoozedUntilUtcMs ?: ABSENT.toLong()
    it.nextAlarmUtcMs = station.nextAlarmUtcMs ?: ABSENT.toLong()
    it.otherStationMayRing = otherStationMayRing
}

fun PublicStateParcel.toSnapshot() = PublicSnapshot(
    station = PublicStationState(
        mode = PublicMode.valueOf(mode),
        readiness = PublicReadiness.valueOf(readiness),
        batteryPercent = batteryPercent.takeIf { it != ABSENT },
        externalPower = externalPower.takeIf { it != ABSENT }?.let { it == 1 },
        ringing = ringToken?.let { PublicRinging(it, actions(), snoozeSec) },
        snoozedUntilUtcMs = snoozedUntilUtcMs.takeIf { it != ABSENT.toLong() },
        nextAlarmUtcMs = nextAlarmUtcMs.takeIf { it != ABSENT.toLong() },
    ),
    otherStationMayRing = otherStationMayRing,
)

private fun PublicStateParcel.actions(): Set<PublicAction> =
    setOfNotNull(PublicAction.STOP.takeIf { canStop }, PublicAction.SNOOZE.takeIf { canSnooze })

fun PrivateView.toParcel() = ScheduleParcel().also { parcel ->
    parcel.selfId = selfId
    parcel.zoneId = zone.id
    parcel.issues = issues.map { it.name }.toTypedArray()
    parcel.alarms = alarms.map { it.toParcel() }.toTypedArray()
    parcel.canEdit = canEdit
    parcel.devices = devices.map { it.toParcel() }.toTypedArray()
    parcel.wasRemoved = wasRemoved
    parcel.awayUntilUtcMs = awayUntilUtcMs ?: ABSENT.toLong()
    parcel.cloud = cloud.name
}

private fun DeviceView.toParcel() = DeviceParcel().also {
    it.deviceId = deviceId
    it.role = role
    it.isSelf = isSelf
    it.isOwner = isOwner
    it.canControlRing = canControlRing
    it.isLeaving = isLeaving
    it.isConnected = contact?.isConnected == true
    it.lastContactUtcMs = contact?.lastUtcMs ?: ABSENT.toLong()
    it.plans = contact?.plans?.name
    it.hasOtherGroup = contact?.hasOtherGroup == true
    it.address = address
    it.awaitsKey = awaitsKey
}

private fun AlarmView.toParcel() = AlarmViewParcel().also {
    it.alarm = spec.toParcel(revision)
    it.targets = targets.map { target -> target.toParcel() }.toTypedArray()
    it.nextDate = nextDate?.toString()
    it.nextUtcMs = nextUtcMs ?: ABSENT.toLong()
    it.skippedDates = skippedDates.map(LocalDate::toString).toTypedArray()
    it.canChange = canChange
}

private fun TargetView.toParcel() = TargetParcel().also {
    it.deviceId = deviceId
    it.armed = armed.name
    it.risk = risk.name
    it.isSilent = isSilent
}

private fun AlarmSpec.toParcel(shownRevision: Long) = AlarmParcel().also {
    it.alarmId = alarmId.value
    it.baseRevision = shownRevision
    it.enabled = enabled
    it.minuteOfDay = localTime.hour * MINUTES_PER_HOUR + localTime.minute
    it.zoneId = zoneId.id
    it.isoDays = weekdays.map(DayOfWeek::getValue).sorted().toIntArray()
    it.oneShotDate = oneShotDate?.toString()
    it.targetIds = targets.map { target -> target.deviceId.value }.toTypedArray()
    it.targetOffsetsSec = targets.map { target -> target.offsetSec }.toIntArray()
    it.homeOnlyIds = targets.filter { target -> target.presence == PresenceRule.HOME_ONLY }.map { target -> target.deviceId.value }.toTypedArray()
    it.snoozeSec = snoozeSec
    it.label = privateLabel.orEmpty()
}

/** Null when a value is malformed. Ranges and meaning are checked by the core. */
fun AlarmParcel.toEdit(): AlarmEdit.Save? = try {
    require(targetIds.size == targetOffsetsSec.size) { "targets do not match" }
    AlarmEdit.Save(
        alarmId = alarmId,
        baseRevision = baseRevision,
        enabled = enabled,
        time = LocalTime.of(minuteOfDay / MINUTES_PER_HOUR, minuteOfDay % MINUTES_PER_HOUR),
        zone = zoneId?.let(ZoneId::of),
        weekdays = isoDays.map(DayOfWeek::of).toSet(),
        oneShotDate = oneShotDate?.let(LocalDate::parse),
        offsetsSec = targetIds.zip(targetOffsetsSec.asIterable()).toMap(),
        snoozeSec = snoozeSec,
        label = label.orEmpty(),
        homeOnly = homeOnlyIds.toSet(),
    )
} catch (_: DateTimeException) {
    null
} catch (_: IllegalArgumentException) {
    null
}

private const val MINUTES_PER_HOUR = 60
