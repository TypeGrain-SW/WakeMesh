package dev.wakemesh.delivery

import dev.wakemesh.domain.model.AlarmId
import dev.wakemesh.domain.model.AlarmSpec
import dev.wakemesh.domain.model.AlarmTarget
import dev.wakemesh.domain.model.DeviceId
import java.time.DayOfWeek
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

internal const val GROUP = "10000000-0000-4000-8000-000000000001"
internal val PHONE = DeviceId("20000000-0000-4000-8000-000000000001")
internal val BEDROOM = DeviceId("20000000-0000-4000-8000-000000000002")
internal val OFFICE = DeviceId("20000000-0000-4000-8000-000000000003")
internal val ALARM = AlarmId("30000000-0000-4000-8000-000000000001")
private val ZONE = ZoneId.of("Asia/Jerusalem")

/** Local time of the alarm zone. */
internal fun at(text: String): Long = LocalDateTime.parse(text).atZone(ZONE).toInstant().toEpochMilli()

internal fun alarmSpec(weekdays: Set<DayOfWeek>) = AlarmSpec(
    alarmId = ALARM,
    revision = 42,
    writerId = PHONE,
    zoneId = ZONE,
    localTime = LocalTime.of(7, 0),
    targets = listOf(AlarmTarget(PHONE), AlarmTarget(BEDROOM), AlarmTarget(OFFICE, offsetSec = 300)),
    weekdays = weekdays,
    privateLabel = "Private label of the test",
)
