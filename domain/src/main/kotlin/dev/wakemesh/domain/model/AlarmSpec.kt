package dev.wakemesh.domain.model

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

/** Presence filter of one target (RFC section 11). */
enum class PresenceRule { ALWAYS, HOME_ONLY, AWAY_ONLY }

/** What a presence-filtered target does when presence is not known. RING is Safety First. */
enum class UnknownPolicy { RING, SILENT }

/** One device that must ring, [offsetSec] after the base time. */
data class AlarmTarget(
    val deviceId: DeviceId,
    val offsetSec: Int = 0,
    val presence: PresenceRule = PresenceRule.ALWAYS,
    val soundProfile: String = DEFAULT_SOUND,
) {
    init {
        require(offsetSec in 0..MAX_OFFSET_SEC) { "offsetSec out of range" }
    }

    companion object {
        const val DEFAULT_SOUND = "default"
        const val MAX_OFFSET_SEC = 7_200
    }
}

/**
 * Schedule written by a single author. Exactly one of [weekdays] and [oneShotDate] is used.
 * [privateLabel] is private content: it must not reach public DTOs or device-protected storage.
 *
 * @property movedRevision last revision that moved any date to a later time, 0 when there was none. It opens a date
 * that has already rung, and a Stop or Snooze of an older revision does not touch the new ring. The engine of the
 * author fills it in; the value of a local edit is ignored.
 */
data class AlarmSpec(
    val alarmId: AlarmId,
    val revision: Long,
    val writerId: DeviceId,
    val zoneId: ZoneId,
    val localTime: LocalTime,
    val targets: List<AlarmTarget>,
    val weekdays: Set<DayOfWeek> = emptySet(),
    val oneShotDate: LocalDate? = null,
    val enabled: Boolean = true,
    val unknownPolicy: UnknownPolicy = UnknownPolicy.RING,
    val snoozeSec: Int = 600,
    val privateLabel: String? = null,
    val movedRevision: Long = 0,
) {
    init {
        require(revision > 0) { "revision must be positive" }
        require(movedRevision in 0..revision) { "movedRevision out of range" }
        require(weekdays.isEmpty() != (oneShotDate == null)) { "use either weekdays or oneShotDate" }
        require(localTime.second == 0 && localTime.nano == 0) { "localTime has minute precision" }
        require(targets.isNotEmpty()) { "targets are empty" }
        require(targets.distinctBy { it.deviceId }.size == targets.size) { "duplicate target" }
        require(snoozeSec in 1..MAX_SNOOZE_SEC) { "snoozeSec out of range" }
    }

    val maxOffsetSec: Int get() = targets.maxOf { it.offsetSec }

    fun target(deviceId: DeviceId): AlarmTarget? = targets.firstOrNull { it.deviceId == deviceId }

    companion object {
        const val MAX_SNOOZE_SEC = 900
    }
}

/**
 * UTC label of one date, materialized by the author. It wins over local tzdata inside the horizon.
 * [skipped] carries an existing Skip, so that a full UPSERT does not lose it. [skipRevision] is the revision
 * that set [skipped], also for a cancelled skip. Null: a skip is as old as the plan, no skip says nothing.
 * [movedRevision] is the last revision that moved this date to a later time. Null: the same as [AlarmSpec.movedRevision].
 */
data class OccurrenceStamp(
    val date: LocalDate,
    val baseUtcMs: Long,
    val skipped: Boolean = false,
    val skipRevision: Long? = null,
    val movedRevision: Long? = null,
) {
    init {
        require(skipRevision == null || skipRevision > 0) { "skipRevision must be positive" }
        require(movedRevision == null || movedRevision >= 0) { "movedRevision is negative" }
    }
}
