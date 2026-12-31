package dev.wakemesh.domain.model

import java.time.LocalDate

/** Group composition. [ownerId] is the only author of the shared schedule. */
data class Household(
    val ownerId: DeviceId,
    val membershipEpoch: Long,
    val members: Set<DeviceId>,
    /** Non-target devices that may stop or snooze an active occurrence. The owner always may. */
    val controllers: Set<DeviceId> = emptySet(),
) {
    init {
        require(ownerId in members) { "owner must be a member" }
        require(members.containsAll(controllers)) { "controllers must be members" }
    }
}

/** Skip register of one date. The larger revision wins. */
data class SkipMark(val revision: Long, val skipped: Boolean)

/**
 * Last accepted schedule, or a tombstone when [spec] is null.
 *
 * @property effectiveFromUtcMs dates with an earlier base time are not created.
 * @property materializedOn date in the alarm zone when the horizon was last extended.
 * @property moves [movedRevision] of the dates where it is not [AlarmSpec.movedRevision].
 */
data class AlarmRecord(
    val alarmId: AlarmId,
    val writerId: DeviceId,
    val revision: Long,
    val spec: AlarmSpec?,
    val stamps: Map<LocalDate, Long> = emptyMap(),
    val skips: Map<LocalDate, SkipMark> = emptyMap(),
    val effectiveFromUtcMs: Long = 0,
    val materializedOn: LocalDate? = null,
    /** Author's clock when the plan was written. A value in the future reveals a wrong clock. */
    val authoredUtcMs: Long = 0,
    /** Highest generation of removed occurrences, so that a recreated one never repeats a version. */
    val lastGeneration: Long = 0,
    val moves: Map<LocalDate, Long> = emptyMap(),
) {
    val deleted: Boolean get() = spec == null

    /** A new local edit must use a greater revision. */
    val latestRevision: Long get() = maxOf(revision, skips.values.maxOfOrNull { it.revision } ?: 0)

    fun isSkipped(date: LocalDate): Boolean = skips[date]?.skipped == true

    /**
     * Last revision that moved [date] to a later time. An unknown one counts as moved by the last move of the alarm:
     * an old Stop is refused then, and an extra ring is better than a missed one (R4).
     */
    fun movedRevision(date: LocalDate): Long = moves[date] ?: spec?.movedRevision ?: 0
}

data class InboxKey(val senderId: DeviceId, val messageId: MessageId)

data class InboxEntry(val reply: Reply, val receivedUtcMs: Long)

enum class PresenceStatus { HOME_CONFIRMED, HOME_PROBABLE, LEAVING, RETURNING, AWAY_CONFIRMED, UNKNOWN }

/** MANUAL has priority until its end and is not limited by the automatic lifetime. */
enum class PresenceSource { MANUAL, AUTOMATIC }

data class PresenceReport(val status: PresenceStatus, val observedUtcMs: Long, val validUntilUtcMs: Long)

/** Observations about the owner. [localContact] is a trusted home contact seen by this node. */
data class PresenceState(
    val manualSeq: Long = 0,
    val automaticSeq: Long = 0,
    val manual: PresenceReport? = null,
    val automatic: PresenceReport? = null,
    val localContact: PresenceReport? = null,
)

/**
 * Complete immutable engine state of one node. Persist it together with [pendingEffects] in one
 * transaction, execute the effects after commit and return [Input.EffectCompleted].
 */
data class State(
    val self: DeviceId,
    val household: Household,
    val alarms: Map<AlarmId, AlarmRecord> = emptyMap(),
    val occurrences: Map<OccurrenceId, Occurrence> = emptyMap(),
    val inbox: Map<InboxKey, InboxEntry> = emptyMap(),
    val pendingEffects: Map<EffectId, Effect> = emptyMap(),
    val presence: PresenceState = PresenceState(),
    val bootId: String? = null,
) {
    /** Check right before executing an effect: a superseded effect must not run. */
    fun isCurrent(effect: Effect): Boolean = pendingEffects[effect.id] == effect
}
