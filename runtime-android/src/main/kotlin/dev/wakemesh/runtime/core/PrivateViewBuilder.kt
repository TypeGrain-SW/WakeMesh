package dev.wakemesh.runtime.core

import dev.wakemesh.domain.calendar.AlarmCalendar
import dev.wakemesh.domain.model.AlarmRecord
import dev.wakemesh.domain.model.AlarmSpec
import dev.wakemesh.domain.model.ArmState
import dev.wakemesh.domain.model.Occurrence
import dev.wakemesh.domain.model.Phase
import dev.wakemesh.domain.model.State
import dev.wakemesh.protocol.MemberRight
import dev.wakemesh.protocol.knownRights
import dev.wakemesh.protocol.v1.Member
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

/** A device of the group, or a removed one that does not know it yet. */
data class DeviceView(
    val deviceId: String,
    /** As in the composition: it may be unknown to this version. */
    val role: String,
    val isSelf: Boolean,
    val isOwner: Boolean,
    val canControlRing: Boolean,
    /** It was removed, but may still ring by its old plan. */
    val isLeaving: Boolean,
)

/** Private data of one station for a confirmed session. */
data class PrivateView(
    val selfId: String,
    val zone: ZoneId,
    val issues: Set<ReadinessIssue>,
    val alarms: List<AlarmView>,
    /** False on a station until the person confirms again for ADMIN. */
    val canEdit: Boolean,
    /** Empty while this node is alone and nobody is leaving. */
    val devices: List<DeviceView>,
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
        devices = view.group?.let(::devices).orEmpty(),
    )

    private fun devices(node: NodeGroup): List<DeviceView> {
        val document = node.group?.verified()?.document
        val members = document?.membersList.orEmpty().map { it.toView(node, document?.ownerId, isLeaving = false) }
        val leaving = node.farewells.mapNotNull { (id, last) ->
            last.verified()?.document?.membersList?.find { it.deviceId == id }?.toView(node, ownerId = null, isLeaving = true)
        }
        // The phone that is left alone has nothing to show about itself.
        val shown = members.takeIf { it.size > 1 }.orEmpty() + leaving
        return shown.sortedWith(compareBy({ !it.isOwner }, { it.isLeaving }, { it.role }, { it.deviceId }))
    }

    private fun Member.toView(node: NodeGroup, ownerId: String?, isLeaving: Boolean) = DeviceView(
        deviceId = deviceId,
        role = role,
        isSelf = deviceId == node.deviceId,
        isOwner = deviceId == ownerId,
        canControlRing = MemberRight.CONTROL_ACTIVE in knownRights,
        isLeaving = isLeaving,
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
