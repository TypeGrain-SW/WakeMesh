package dev.wakemesh.domain.model

/** State version an effect was created for. */
data class EffectVersion(val planRevision: Long, val round: Int, val generation: Long)

enum class Notice { MISSED, TIMED_OUT, ARM_FAILED, AUDIO_FAILED, TZDATA_MISMATCH }

/**
 * Declarative action to run after commit. Execution must be idempotent by [id]; check
 * [State.isCurrent] right before running.
 */
sealed interface Effect {
    val id: EffectId
    val version: EffectVersion

    data class ArmTimer(
        override val id: EffectId,
        override val version: EffectVersion,
        val plan: LocalPlan,
    ) : Effect

    data class CancelTimer(
        override val id: EffectId,
        override val version: EffectVersion,
        val key: TriggerKey,
    ) : Effect

    /** Starting an occurrence that already plays must not restart or double the sound. */
    data class StartAudio(
        override val id: EffectId,
        override val version: EffectVersion,
        val occurrenceId: OccurrenceId,
        val soundProfile: String,
        val maxDurationMs: Long,
    ) : Effect

    /** Stops the sound of this occurrence only. */
    data class StopAudio(
        override val id: EffectId,
        override val version: EffectVersion,
        val occurrenceId: OccurrenceId,
    ) : Effect

    /** Puts [message] into the Outbox for every recipient. */
    data class Broadcast(
        override val id: EffectId,
        override val version: EffectVersion,
        val messageId: MessageId,
        val recipients: Set<DeviceId>,
        val message: Outbound,
    ) : Effect

    data class Notify(
        override val id: EffectId,
        override val version: EffectVersion,
        val notice: Notice,
        val alarmId: AlarmId,
        val occurrenceId: OccurrenceId?,
    ) : Effect

    /** Same revision with different content: ask [peer] for a full snapshot. */
    data class RequestSnapshot(
        override val id: EffectId,
        override val version: EffectVersion,
        val peer: DeviceId,
    ) : Effect
}

/** Business payload of a message; encoding belongs to the protocol module. */
sealed interface Outbound {
    data class Upsert(val spec: AlarmSpec, val stamps: List<OccurrenceStamp>) : Outbound
    data class Delete(val alarmId: AlarmId, val revision: Long) : Outbound
    data class Skip(val occurrenceId: OccurrenceId, val revision: Long, val skip: Boolean) : Outbound
    data class Stop(val occurrenceId: OccurrenceId, val planRevision: Long, val round: Int) : Outbound
    data class Snooze(
        val occurrenceId: OccurrenceId,
        val planRevision: Long,
        val round: Int,
        val resumeUtcMs: Long,
        val fromOffsetSec: Int = 0,
    ) : Outbound

    data class Armed(
        val occurrenceId: OccurrenceId,
        val planRevision: Long,
        val round: Int,
        val triggerUtcMs: Long,
    ) : Outbound

    /** The player accepted the start. This does not prove audible sound (R5). */
    data class Triggered(val occurrenceId: OccurrenceId, val planRevision: Long, val round: Int) : Outbound

    data class Presence(val seq: Long, val source: PresenceSource, val report: PresenceReport) : Outbound
}
