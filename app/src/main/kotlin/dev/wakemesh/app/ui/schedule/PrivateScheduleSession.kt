package dev.wakemesh.app.ui.schedule

import dev.wakemesh.app.ui.pairing.LinkedDevice
import dev.wakemesh.runtime.core.EditResult
import dev.wakemesh.runtime.core.ReadinessIssue
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.flow.StateFlow

/**
 * Private access that Core has granted after a system confirmation. Core checks every call again:
 * holding this object is a condition for showing the UI, not a permission.
 */
interface PrivateScheduleSession {
    /** Null until Core has sent the first snapshot. */
    val schedule: StateFlow<ScheduleSnapshot?>

    /** SAVED means that Core recorded the change, not that a timer is set: see [StationStatus]. */
    suspend fun save(draft: AlarmDraft): EditResult

    suspend fun delete(alarmId: String, baseRevision: Long): EditResult

    suspend fun setSkipped(alarmId: String, date: LocalDate, skipped: Boolean): EditResult

    /** The user has just done something here. Without it the session ends after 30 s. */
    fun touch()
}

data class ScheduleSnapshot(
    val zone: ZoneId,
    val stations: List<Station>,
    val alarms: List<AlarmItem>,
    val issues: Set<ReadinessIssue> = emptySet(),
    /** False on a station: editing there needs one more confirmation. */
    val canEdit: Boolean = true,
    val devices: List<LinkedDevice> = emptyList(),
) {
    /** At least one alarm of this device, for example one taken over from a removed station. */
    val mayNotRing: Boolean get() = alarms.any { alarm -> alarm.status.any { it.risk == RiskState.MAY_NOT_RING } }
}

/** [name] is null for this device: the UI names it in its own language. */
data class Station(val deviceId: String, val name: String?)

data class AlarmItem(
    val draft: AlarmDraft,
    val status: List<StationStatus>,
    /** Next date that will ring. Null when the alarm is off or has no dates left. */
    val nextDate: LocalDate? = null,
    val nextUtcMs: Long? = null,
    /** Future dates that the user has skipped. */
    val skippedDates: List<LocalDate> = emptyList(),
)

/** Three separate facts (RFC 14). None of them may be derived from another in the UI. */
data class StationStatus(
    val deviceId: String,
    val armed: ArmedState,
    /** Null means that this station has never been heard from. */
    val lastContactUtcMs: Long?,
    val risk: RiskState,
)

/** ARMED needs a receipt for exactly the current revision (R2). UNKNOWN is missing data, not a failure. */
enum class ArmedState { ARMED, OLDER_REVISION, FAILED, UNKNOWN }

enum class RiskState { NONE, MAY_NOT_RING, MAY_RING_EXTRA, UNKNOWN }
