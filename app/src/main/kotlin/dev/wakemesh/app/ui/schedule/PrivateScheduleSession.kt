package dev.wakemesh.app.ui.schedule

import kotlinx.coroutines.flow.StateFlow
import java.time.ZoneId

/**
 * TEMPORARY contract of the private client. A07 replaces it with the session issued by Core.
 *
 * An instance exists only while the user is authenticated. Core checks every call again: holding
 * this object is a condition for showing the UI, not a permission.
 */
interface PrivateScheduleSession {
    /** Null until Core has sent the first snapshot. */
    val schedule: StateFlow<ScheduleSnapshot?>

    /** Success means that Core recorded the change, not that stations have armed it. */
    suspend fun save(draft: AlarmDraft): SaveResult
}

enum class SaveResult { SAVED, REVISION_CONFLICT, SESSION_ENDED, FAILED }

data class ScheduleSnapshot(val zone: ZoneId, val stations: List<Station>, val alarms: List<AlarmItem>)

data class Station(val deviceId: String, val name: String)

data class AlarmItem(val draft: AlarmDraft, val status: List<StationStatus>)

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
