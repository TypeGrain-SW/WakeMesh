package dev.wakemesh.domain.model

/** Local state of an occurrence on this node (RFC section 7). */
enum class Phase {
    /** Planned; the system timer is not confirmed. */
    PENDING_ARM,
    ARMED,

    /** The scheduler refused the timer. The node is not ready. */
    DEGRADED,
    RINGING,

    /** Postponed. Readiness of the new timer is in [TargetPlan.armState]. */
    SNOOZED,

    /** This target was silenced by presence; it does not ring again for this occurrence. */
    SUPPRESSED,

    /** Stopped. Terminal and shared by all nodes. */
    DISMISSED,
    SKIPPED,

    /** The local ring limit expired. Other targets are not affected. */
    TIMED_OUT,

    /** The trigger was noticed too late. */
    MISSED,

    /** This node is not a target; it only follows the outcome. */
    OBSERVED,
}

/** IDLE: no timer requested. PENDING: requested, no result. */
enum class ArmState { IDLE, PENDING, ARMED, FAILED }

/** Plan of one target. For other devices [armState] is their last matching receipt. */
data class TargetPlan(
    val deviceId: DeviceId,
    val offsetSec: Int,
    val presenceRule: PresenceRule,
    val unknownPolicy: UnknownPolicy,
    val soundProfile: String,
    val triggerUtcMs: Long,
    val armState: ArmState = ArmState.IDLE,
)

/**
 * Snooze register. Concurrent snoozes are resolved by the lexicographic maximum.
 *
 * @property fromOffsetSec delay of the device where Snooze was pressed. It rings exactly at [resumeUtcMs], and the
 * delays of the others count from it.
 */
data class SnoozeVector(
    val round: Int,
    val resumeUtcMs: Long,
    val senderId: DeviceId,
    val messageId: MessageId,
    val fromOffsetSec: Int = 0,
) : Comparable<SnoozeVector> {
    /** When a target with the delay [offsetSec] rings in this round: never before [resumeUtcMs]. */
    fun ringUtcMs(offsetSec: Int): Long = ringUtcMs(resumeUtcMs, fromOffsetSec, offsetSec)

    /** The same postponement, whoever reports it. */
    fun isSameMoment(other: SnoozeVector): Boolean =
        round == other.round && resumeUtcMs == other.resumeUtcMs && fromOffsetSec == other.fromOffsetSec

    override fun compareTo(other: SnoozeVector): Int =
        compareValuesBy(this, other, { it.round }, { it.resumeUtcMs }, { it.fromOffsetSec }, { it.senderId.value }, { it.messageId.value })

    companion object {
        fun ringUtcMs(resumeUtcMs: Long, fromOffsetSec: Int, offsetSec: Int): Long =
            resumeUtcMs + maxOf(0, offsetSec - fromOffsetSec) * 1000L
    }
}

/** Start of the current local sound; the limit is measured monotonically within [started].bootId. */
data class Ringing(val started: TimeSample)

/**
 * Who stopped the occurrence. [planRevision] tells which time was stopped: a plan that later moved the date to
 * a later time is not covered. The smallest of concurrent Stops is kept, the newest revision first.
 */
data class Dismissal(val senderId: DeviceId, val messageId: MessageId, val planRevision: Long) : Comparable<Dismissal> {
    override fun compareTo(other: Dismissal): Int =
        compareValuesBy(this, other, { -it.planRevision }, { it.senderId.value }, { it.messageId.value })
}

/** Last local Stop or Snooze. [unconfirmed] nodes may still ring by the old plan (R4). */
data class Delivery(val messageId: MessageId, val unconfirmed: Set<DeviceId>)

/**
 * One occurrence as this node sees it.
 *
 * @property movedRevision [AlarmRecord.movedRevision] of this date: actions of older revisions are about another ring.
 * @property firstBaseUtcMs earliest base time known for this date since [movedRevision].
 * @property tzMismatch the author's UTC label differs from local tzdata.
 * @property generation grows with every change of the local plan; effects carry the expected value.
 */
data class Occurrence(
    val id: OccurrenceId,
    val planRevision: Long,
    val baseUtcMs: Long,
    val firstBaseUtcMs: Long,
    val snoozeSec: Int,
    val targets: Map<DeviceId, TargetPlan>,
    val phase: Phase,
    val tzMismatch: Boolean = false,
    val generation: Long = 0,
    val snooze: SnoozeVector? = null,
    val ringing: Ringing? = null,
    val armFailure: ArmFailure? = null,
    val dismissal: Dismissal? = null,
    val delivery: Delivery? = null,
    val closedUtcMs: Long? = null,
    /** When this node accepted the current snooze; measures it across wall clock changes. */
    val snoozedAt: TimeSample? = null,
    val movedRevision: Long = 0,
) {
    init {
        require((phase == Phase.RINGING) == (ringing != null)) { "ringing is set only in RINGING" }
        require((phase == Phase.DISMISSED) == (dismissal != null)) { "dismissal is set only in DISMISSED" }
    }

    val round: Int get() = snooze?.round ?: 0

    /** True while a timer is expected to start the sound on this node. */
    val isWaiting: Boolean
        get() = phase == Phase.PENDING_ARM || phase == Phase.ARMED || phase == Phase.DEGRADED || phase == Phase.SNOOZED

    val version: EffectVersion get() = EffectVersion(planRevision, round, generation)
}
