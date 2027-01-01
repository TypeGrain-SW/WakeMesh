package dev.wakemesh.domain.model

/** PUBLIC: locked screen. AUTHORIZED: a confirmed session, may edit and control active occurrences. */
enum class Authority { PUBLIC, AUTHORIZED }

/** Who asks for a change. The caller authenticates it; the engine checks the rights. */
sealed interface Origin {
    val messageId: MessageId

    data class Local(val authority: Authority, override val messageId: MessageId) : Origin

    /** [senderId] must come from the authenticated channel, not from the payload. */
    data class Remote(
        val senderId: DeviceId,
        override val messageId: MessageId,
        val membershipEpoch: Long,
        val sentUtcMs: Long,
    ) : Origin
}

/** [processLost] reasons also restart the sound of a ringing occurrence. */
enum class ReconcileReason(val processLost: Boolean) {
    BOOT(true),
    PROCESS_RESTART(true),
    APP_UPDATED(true),
    TIME_SET(false),
    TIMEZONE_CHANGED(false),
    PERMISSION_CHANGED(false),
    PERIODIC(false),
}

/** Everything that can happen to a node. */
sealed interface Input {
    /**
     * Composition already verified by the security layer. Of the same owner only a greater epoch is applied.
     * Another owner means that the person at this node has paired it with another phone.
     *
     * The owner also takes the members that are gone out of its alarms. An alarm that nobody else would ring for
     * then rings on the owner itself: an extra ring is better than a missed one (R4).
     */
    data class UpdateHousehold(val household: Household) : Input

    /**
     * The owner has removed this station; the security layer has verified it. The sounds and the plans of the others
     * end here and are forgotten completely: after a new pairing the same plans must be accepted again. The alarms
     * that this node has written itself stay.
     */
    data object LeaveGroup : Input

    /** For a local edit [stamps] are normally empty: the engine materializes them. */
    data class UpsertAlarm(
        val origin: Origin,
        val spec: AlarmSpec,
        val stamps: List<OccurrenceStamp> = emptyList(),
    ) : Input

    data class DeleteAlarm(val origin: Origin, val alarmId: AlarmId, val revision: Long) : Input

    /** [skip] = false cancels an earlier Skip. Both need a new plan revision. */
    data class SkipOccurrence(
        val origin: Origin,
        val occurrenceId: OccurrenceId,
        val revision: Long,
        val skip: Boolean,
    ) : Input

    data class LocalStop(val origin: Origin.Local, val occurrenceId: OccurrenceId) : Input

    /** Null [durationSec] means the plan default. The duration is counted from the press. */
    data class LocalSnooze(
        val origin: Origin.Local,
        val occurrenceId: OccurrenceId,
        val durationSec: Int? = null,
    ) : Input

    data class RemoteStop(
        val origin: Origin.Remote,
        val occurrenceId: OccurrenceId,
        val planRevision: Long,
        val round: Int,
    ) : Input

    data class RemoteSnooze(
        val origin: Origin.Remote,
        val occurrenceId: OccurrenceId,
        val planRevision: Long,
        val round: Int,
        val resumeUtcMs: Long,
        /** See [SnoozeVector.fromOffsetSec]. */
        val fromOffsetSec: Int = 0,
    ) : Input

    /** ALARM_ARMED receipt of another target. */
    data class PeerArmed(
        val origin: Origin.Remote,
        val occurrenceId: OccurrenceId,
        val planRevision: Long,
        val round: Int,
        val triggerUtcMs: Long,
    ) : Input

    /** ACK of a local Stop or Snooze. */
    data class PeerAck(
        val origin: Origin.Remote,
        val inReplyTo: MessageId,
        val code: ResultCode,
        /** Result of the first processing when [code] is DUPLICATE. Unknown means not confirmed. */
        val original: ResultCode? = null,
    ) : Input

    /** Presence of the owner. An older or equal [seq] of the same source is ignored. */
    data class PresenceUpdate(
        val origin: Origin,
        val seq: Long,
        val source: PresenceSource,
        val report: PresenceReport,
    ) : Input

    /** Trusted home contact with the owner's phone, seen by this node itself. */
    data class LocalHomeContact(val observedUtcMs: Long, val validUntilUtcMs: Long) : Input

    /** System timer callback. It is checked against the current plan before any sound. */
    data class TimerFired(val key: TriggerKey) : Input

    /** The player reports that the ring limit has expired. */
    data class RingTimeout(val occurrenceId: OccurrenceId) : Input

    /** Result of an executed effect. A repeated or outdated result changes nothing. */
    data class EffectCompleted(
        val effectId: EffectId,
        val version: EffectVersion,
        val result: EffectResult,
    ) : Input

    data class Reconcile(val reason: ReconcileReason) : Input
}

sealed interface EffectResult {
    /** Result of [Effect.ArmTimer]. */
    data class Arm(val result: ArmResult) : EffectResult

    /** The effect is done; for [Effect.Broadcast] it means "stored in the Outbox", not delivered. */
    data object Done : EffectResult

    /** The effect stays pending and is repeated by [Input.Reconcile]. */
    data object Failed : EffectResult
}
