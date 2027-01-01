package dev.wakemesh.app.ui.schedule

import dev.wakemesh.app.ui.pairing.LinkedDevice
import dev.wakemesh.runtime.core.CloudUse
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

    /** The owner is away until the start of [returnDate], or at home when it is null. */
    suspend fun setAway(returnDate: LocalDate?): EditResult

    /** The person has read that the phone has removed this station. */
    suspend fun dismissRemoval(): EditResult

    /** The user has just done something here. Without it the session ends after 30 s. */
    fun touch()
}

data class ScheduleSnapshot(
    val zone: ZoneId,
    val selfId: String,
    val alarms: List<AlarmItem>,
    val issues: Set<ReadinessIssue> = emptySet(),
    /** False on a station: editing there needs one more confirmation. */
    val canEdit: Boolean = true,
    val devices: List<LinkedDevice> = emptyList(),
    /** The phone has removed this station, and the person has not dismissed the notice. */
    val wasRemoved: Boolean = false,
    /** The owner has said to be away until then. The time may already be over. */
    val awayUntilUtcMs: Long? = null,
    val cloud: CloudUse = CloudUse.UNAVAILABLE,
) {
    val isStation: Boolean get() = devices.any { it.isSelf && !it.isOwner }

    /** Where an alarm that is set here can ring. A station sets alarms only for itself. */
    val stationIds: List<String> get() = listOf(selfId) + if (isStation) emptyList() else others.map { it.deviceId }

    val others: List<LinkedDevice> get() = devices.filter { !it.isSelf && !it.isLeaving }

    /** At least one alarm of this device, for example one taken over from a removed station. */
    val mayNotRing: Boolean
        get() = alarms.any { alarm -> alarm.status.any { it.deviceId == selfId && it.risk == RiskState.MAY_NOT_RING } }
}

data class AlarmItem(
    val draft: AlarmDraft,
    val status: List<StationStatus>,
    /** Date of the next ring. Null when there is none or when it has started, so that it cannot be skipped. */
    val nextDate: LocalDate? = null,
    val nextUtcMs: Long? = null,
    /** Future dates that the user has skipped. */
    val skippedDates: List<LocalDate> = emptyList(),
    /** False for an alarm of another device: it is changed there. */
    val canChange: Boolean = true,
)

/** With the last contact of the device these are three separate facts (RFC 14). The UI derives none from another. */
data class StationStatus(
    val deviceId: String,
    val armed: ArmedState,
    val risk: RiskState,
    /** It does not ring next time because the owner is away. */
    val isSilent: Boolean = false,
)

/** ARMED needs a receipt for exactly the current revision (R2). UNKNOWN is missing data, not a failure. */
enum class ArmedState { ARMED, OLDER_REVISION, FAILED, UNKNOWN }

enum class RiskState { NONE, MAY_NOT_RING, MAY_RING_EXTRA, UNKNOWN }
