package dev.wakemesh.runtime.core

import dev.wakemesh.domain.calendar.AlarmCalendar
import dev.wakemesh.domain.engine.PresenceEvaluator
import dev.wakemesh.domain.model.AlarmRecord
import dev.wakemesh.domain.model.AlarmSpec
import dev.wakemesh.domain.model.ArmState
import dev.wakemesh.domain.model.DeviceId
import dev.wakemesh.domain.model.Occurrence
import dev.wakemesh.domain.model.Phase
import dev.wakemesh.domain.model.PresenceRule
import dev.wakemesh.domain.model.PresenceStatus
import dev.wakemesh.domain.model.State
import dev.wakemesh.domain.model.TargetPlan
import dev.wakemesh.protocol.MemberRight
import dev.wakemesh.protocol.knownRights
import dev.wakemesh.protocol.v1.Member
import dev.wakemesh.runtime.security.Role
import dev.wakemesh.runtime.security.scheduleRole
import java.time.LocalDate
import java.time.ZoneId

/** ARMED needs a confirmed system timer of exactly the current revision (R2). */
enum class ArmedStatus { ARMED, OLDER_REVISION, FAILED, UNKNOWN }

enum class AlarmRisk { NONE, MAY_NOT_RING, MAY_RING_EXTRA, UNKNOWN }

/** One device where the alarm rings. */
data class TargetView(
    val deviceId: String,
    /** For another device: its receipt. */
    val armed: ArmedStatus,
    val risk: AlarmRisk,
    /** The next ring falls into the time when the owner is away, and this device rings only when the owner is at home. */
    val isSilent: Boolean = false,
)

data class AlarmView(
    val spec: AlarmSpec,
    /** Revision to send back with an edit. */
    val revision: Long,
    val targets: List<TargetView>,
    /** Date of the next ring. Null when there is none or when it has started, so that it cannot be skipped. */
    val nextDate: LocalDate?,
    val nextUtcMs: Long?,
    val skippedDates: List<LocalDate>,
    /** False for an alarm of another device: only its author changes or skips it. */
    val canChange: Boolean,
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
    /** Null for this device and for one that was removed. */
    val contact: PeerContact?,
    /** In the local network: of this device now, of another one when it was last seen. */
    val address: String?,
    /** It has not confirmed the new signing key of the phone, so it still trusts the old one. */
    val awaitsKey: Boolean = false,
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
    /** The phone has taken this station out of its group, and the person has not dismissed the notice. */
    val wasRemoved: Boolean = false,
    /** The owner has said to be away until then. Null when not away. */
    val awayUntilUtcMs: Long? = null,
    val cloud: CloudUse = CloudUse.UNAVAILABLE,
)

internal object PrivateViewBuilder {
    fun build(view: CoreView, zone: ZoneId, nowUtcMs: Long, role: Role, addressOf: (DeviceId) -> String?): PrivateView = PrivateView(
        selfId = view.state.self.value,
        zone = zone,
        issues = issues(view),
        alarms = view.state.alarms.values
            .filter { isShown(it, view.state) }
            .mapNotNull { record -> record.spec?.let { alarm(record, it, view, nowUtcMs) } }
            .sortedWith(compareBy({ it.spec.localTime }, { it.spec.alarmId.value })),
        canEdit = role >= scheduleRole(isOwner = view.state.self == view.state.household.ownerId),
        devices = view.group?.let { devices(it, view, addressOf) }.orEmpty(),
        wasRemoved = view.wasRemoved,
        awayUntilUtcMs = view.state.presence.manual
            ?.takeIf { it.status == PresenceStatus.AWAY_CONFIRMED && nowUtcMs < it.validUntilUtcMs }?.validUntilUtcMs,
        cloud = view.cloud,
    )

    /**
     * The author tells only the targets about changes, so a station that was taken out has an outdated copy.
     * It is shown only while a ring that had already started for the group is still ahead here.
     */
    private fun isShown(record: AlarmRecord, state: State): Boolean =
        record.spec?.target(state.self) != null || state.household.ownerId == state.self || canChange(record, state) ||
            state.occurrences.values.any { it.id.alarmId == record.alarmId && it.isWaiting && state.self in it.targets }

    private fun canChange(record: AlarmRecord, state: State): Boolean =
        record.writerId == state.self || record.writerId !in state.household.members

    private fun devices(node: NodeGroup, view: CoreView, addressOf: (DeviceId) -> String?): List<DeviceView> {
        fun Member.toView(ownerId: String?, isLeaving: Boolean, contact: PeerContact?) = DeviceView(
            deviceId = deviceId,
            role = role,
            isSelf = deviceId == node.deviceId,
            isOwner = deviceId == ownerId,
            canControlRing = MemberRight.CONTROL_ACTIVE in knownRights,
            isLeaving = isLeaving,
            contact = contact,
            address = addressOf(DeviceId(deviceId)),
            awaitsKey = deviceId in view.awaitKey,
        )

        val document = node.group?.verified()?.document
        val members = document?.membersList.orEmpty().map { it.toView(document?.ownerId, isLeaving = false, view.peers[it.deviceId]) }
        val leaving = node.farewells.mapNotNull { (id, last) ->
            last.verified()?.document?.membersList?.find { it.deviceId == id }?.toView(ownerId = null, isLeaving = true, contact = null)
        }
        // The phone that is left alone has nothing to show about itself.
        val shown = members.takeIf { it.size > 1 }.orEmpty() + leaving
        return shown.sortedWith(compareBy({ !it.isOwner }, { it.isLeaving }, { it.role }, { it.deviceId }))
    }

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
        // OBSERVED: the alarm of this phone that rings only on other devices.
        val next = state.occurrences.values
            .filter { it.id.alarmId == spec.alarmId && (it.isWaiting || it.phase == Phase.OBSERVED) }
            .mapNotNull { occurrence -> occurrence.nextRing(state.self, nowUtcMs)?.let { occurrence to it } }
            .minByOrNull { (_, ringUtcMs) -> ringUtcMs }
        return AlarmView(
            spec = spec,
            revision = record.latestRevision,
            targets = spec.targets.map { target(it.deviceId, next?.first, spec.revision, view) },
            nextDate = next?.first?.takeIf { it.baseUtcMs > nowUtcMs }?.id?.date,
            nextUtcMs = next?.second,
            skippedDates = record.skips.filterValues { it.skipped }.keys
                .filter { AlarmCalendar.isScheduled(spec, it) && AlarmCalendar.baseUtcMs(spec, it) > nowUtcMs }
                .sorted(),
            canChange = canChange(record, state),
        )
    }

    /** On this device, or the earliest one that is still ahead on the others. */
    private fun Occurrence.nextRing(self: DeviceId, nowUtcMs: Long): Long? =
        (targets[self]?.let(::listOf) ?: targets.values).map { it.triggerUtcMs }.filter { it > nowUtcMs }.minOrNull()

    private fun target(id: DeviceId, next: Occurrence?, revision: Long, view: CoreView): TargetView {
        val isSelf = id == view.state.self
        // What the other device has told later takes back its receipt (R2).
        val isTakenBack = !isSelf && id.value in view.notReady
        val armed = next?.takeUnless { isTakenBack }?.let { armedStatus(it, id, isSelf, revision) } ?: ArmedStatus.UNKNOWN
        val plan = next?.targets?.get(id)
        val isSilent = plan != null && !plan.mayRing(view.state)
        val told = if (plan == null || plan.presenceRule == PresenceRule.ALWAYS) PlanDelivery.CONFIRMED else view.peers[id.value]?.presence
        val risk = when {
            next == null -> AlarmRisk.UNKNOWN
            // No sound is needed there, so only a device that does not know it is a risk.
            isSilent -> if (isSelf) AlarmRisk.NONE else silentRisk(told, armed)
            isSelf -> ownRisk(armed, view)
            // Without a receipt the other device may not have this plan at all.
            armed != ArmedStatus.ARMED -> AlarmRisk.MAY_NOT_RING
            // It may still believe that the owner is away.
            told == PlanDelivery.WAITING -> AlarmRisk.MAY_NOT_RING
            told == PlanDelivery.UNKNOWN -> AlarmRisk.UNKNOWN
            // The receipt stays true without a connection (R2), but nobody knows what has happened there since.
            view.peers[id.value]?.isConnected == true && id.value !in view.unclear -> AlarmRisk.NONE
            else -> AlarmRisk.UNKNOWN
        }
        return TargetView(id.value, armed, risk, isSilent)
    }

    private fun TargetPlan.mayRing(state: State): Boolean =
        PresenceEvaluator.shouldRing(presenceRule, unknownPolicy, PresenceEvaluator.evaluate(state.presence, triggerUtcMs))

    /** The device also needs the plan that tells it to be silent: by an older one it may ring. */
    private fun silentRisk(told: PlanDelivery?, armed: ArmedStatus): AlarmRisk = when {
        told == PlanDelivery.WAITING || armed == ArmedStatus.OLDER_REVISION -> AlarmRisk.MAY_RING_EXTRA
        told != PlanDelivery.CONFIRMED || armed == ArmedStatus.UNKNOWN -> AlarmRisk.UNKNOWN
        else -> AlarmRisk.NONE
    }

    private fun ownRisk(armed: ArmedStatus, view: CoreView): AlarmRisk = when {
        armed == ArmedStatus.UNKNOWN -> AlarmRisk.UNKNOWN
        armed == ArmedStatus.ARMED && view.storageOk && view.facts.exactAlarms && view.facts.audible -> AlarmRisk.NONE
        else -> AlarmRisk.MAY_NOT_RING
    }

    private fun armedStatus(next: Occurrence, id: DeviceId, isSelf: Boolean, revision: Long): ArmedStatus {
        val arm = next.targets[id]?.armState
        return when {
            isSelf && next.phase == Phase.DEGRADED || arm == ArmState.FAILED -> ArmedStatus.FAILED
            arm != ArmState.ARMED -> ArmedStatus.UNKNOWN
            next.planRevision != revision -> ArmedStatus.OLDER_REVISION
            else -> ArmedStatus.ARMED
        }
    }
}
