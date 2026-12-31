package dev.wakemesh.runtime.core

import dev.wakemesh.domain.calendar.AlarmCalendar
import dev.wakemesh.domain.model.AlarmRecord
import dev.wakemesh.domain.model.AlarmSpec
import dev.wakemesh.domain.model.ArmState
import dev.wakemesh.domain.model.Occurrence
import dev.wakemesh.domain.model.Phase
import dev.wakemesh.domain.model.State
import dev.wakemesh.runtime.security.Role
import dev.wakemesh.runtime.security.scheduleRole
import java.time.LocalDate
import java.time.ZoneId

/** ARMED needs a confirmed system timer of exactly the current revision (R2). */
enum class ArmedStatus { ARMED, OLDER_REVISION, FAILED, UNKNOWN }

enum class AlarmRisk { NONE, MAY_NOT_RING, UNKNOWN }

data class AlarmView(
    val spec: AlarmSpec,
    /** Revision to send back with an edit. */
    val revision: Long,
    val armed: ArmedStatus,
    val risk: AlarmRisk,
    val nextDate: LocalDate?,
    val nextUtcMs: Long?,
    val skippedDates: List<LocalDate>,
)

/** Private data of one station for a confirmed session. */
data class PrivateView(
    val selfId: String,
    val zone: ZoneId,
    val issues: Set<ReadinessIssue>,
    val alarms: List<AlarmView>,
    /** False on a station until the person confirms again for ADMIN. */
    val canEdit: Boolean,
)

internal object PrivateViewBuilder {
    fun build(view: CoreView, zone: ZoneId, nowUtcMs: Long, role: Role): PrivateView = PrivateView(
        selfId = view.state.self.value,
        zone = zone,
        issues = issues(view),
        alarms = view.state.alarms.values
            .mapNotNull { record -> record.spec?.let { alarm(record, it, view, nowUtcMs) } }
            .sortedWith(compareBy({ it.spec.localTime }, { it.spec.alarmId.value })),
        canEdit = role >= scheduleRole(isOwner = view.state.self == view.state.household.ownerId),
    )

    private fun issues(view: CoreView): Set<ReadinessIssue> = buildSet {
        if (!view.storageOk) add(ReadinessIssue.STORAGE_FAILED)
        if (!view.facts.exactAlarms) add(ReadinessIssue.EXACT_ALARMS_OFF)
        if (!view.facts.audible) add(ReadinessIssue.ALARMS_MUTED)
        if (!view.facts.notifications) add(ReadinessIssue.NOTIFICATIONS_OFF)
        if (!view.facts.fullScreen) add(ReadinessIssue.FULL_SCREEN_OFF)
        if (!view.facts.overApps) add(ReadinessIssue.OVER_APPS_OFF)
    }

    private fun alarm(record: AlarmRecord, spec: AlarmSpec, view: CoreView, nowUtcMs: Long): AlarmView {
        val state = view.state
        val next = state.occurrences.values
            .filter { it.id.alarmId == spec.alarmId && it.isWaiting && it.baseUtcMs > nowUtcMs }
            .minByOrNull { it.baseUtcMs }
        val armed = next?.let { armedStatus(it, state, spec.revision) } ?: ArmedStatus.UNKNOWN
        return AlarmView(
            spec = spec,
            revision = record.latestRevision,
            armed = armed,
            risk = when {
                armed == ArmedStatus.UNKNOWN -> AlarmRisk.UNKNOWN
                armed == ArmedStatus.ARMED && view.storageOk && view.facts.exactAlarms && view.facts.audible -> AlarmRisk.NONE
                else -> AlarmRisk.MAY_NOT_RING
            },
            nextDate = next?.id?.date,
            nextUtcMs = next?.let { it.targets[state.self]?.triggerUtcMs ?: it.baseUtcMs },
            skippedDates = record.skips.filterValues { it.skipped }.keys
                .filter { AlarmCalendar.isScheduled(spec, it) && AlarmCalendar.baseUtcMs(spec, it) > nowUtcMs }
                .sorted(),
        )
    }

    private fun armedStatus(next: Occurrence, state: State, revision: Long): ArmedStatus {
        val arm = next.targets[state.self]?.armState
        return when {
            next.phase == Phase.DEGRADED || arm == ArmState.FAILED -> ArmedStatus.FAILED
            arm != ArmState.ARMED -> ArmedStatus.UNKNOWN
            next.planRevision != revision -> ArmedStatus.OLDER_REVISION
            else -> ArmedStatus.ARMED
        }
    }
}
