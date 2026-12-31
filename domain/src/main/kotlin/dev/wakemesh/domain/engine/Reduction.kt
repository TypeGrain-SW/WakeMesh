package dev.wakemesh.domain.engine

import dev.wakemesh.domain.model.AlarmId
import dev.wakemesh.domain.model.AlarmRecord
import dev.wakemesh.domain.model.DeviceId
import dev.wakemesh.domain.model.Effect
import dev.wakemesh.domain.model.EffectId
import dev.wakemesh.domain.model.EffectVersion
import dev.wakemesh.domain.model.MessageId
import dev.wakemesh.domain.model.Notice
import dev.wakemesh.domain.model.Occurrence
import dev.wakemesh.domain.model.OccurrenceId
import dev.wakemesh.domain.model.Outbound
import dev.wakemesh.domain.model.Reason
import dev.wakemesh.domain.model.Reply
import dev.wakemesh.domain.model.ResultCode
import dev.wakemesh.domain.model.State
import dev.wakemesh.domain.model.TimeSample
import dev.wakemesh.domain.model.Transition

/**
 * Accumulator of a single reduce call. It lives only inside that call; every [State] it holds is
 * immutable, so the caller's state is never changed.
 */
internal class Reduction(var state: State, val now: TimeSample) {
    private val emitted = LinkedHashSet<EffectId>()

    val self: DeviceId get() = state.self

    fun put(occurrence: Occurrence) {
        state = state.copy(occurrences = state.occurrences + (occurrence.id to occurrence))
    }

    fun remove(id: OccurrenceId) {
        state = state.copy(occurrences = state.occurrences - id)
    }

    fun put(record: AlarmRecord) {
        state = state.copy(alarms = state.alarms + (record.alarmId to record))
    }

    /** Stable order: the result must not depend on how a store restored the maps. */
    fun orderedAlarms(): List<AlarmRecord> = state.alarms.values.sortedBy { it.alarmId.value }

    fun orderedOccurrences(): List<Occurrence> =
        state.occurrences.values.sortedWith(compareBy({ it.baseUtcMs }, { it.id.alarmId.value }, { it.id.date }))

    fun occurrencesOf(alarmId: AlarmId): List<Occurrence> =
        state.occurrences.values.filter { it.id.alarmId == alarmId }.sortedBy { it.id.date }

    fun emit(effect: Effect) {
        state = state.copy(pendingEffects = state.pendingEffects + (effect.id to effect))
        emitted.remove(effect.id)
        emitted.add(effect.id)
    }

    fun isEmitted(effect: Effect): Boolean = effect.id in emitted

    /** Removes superseded effects so that a replay cannot run them. */
    fun drop(predicate: (Effect) -> Boolean) {
        if (state.pendingEffects.values.none(predicate)) return
        state = state.copy(pendingEffects = state.pendingEffects.filterValues { !predicate(it) })
    }

    fun replayPending() {
        state.pendingEffects.values.sortedBy { it.id.value }.forEach(::emit)
    }

    fun broadcast(messageId: MessageId, version: EffectVersion, recipients: Set<DeviceId>, message: Outbound) {
        val others = recipients - self
        if (others.isEmpty()) return
        emit(Effect.Broadcast(EffectId("send/$messageId"), version, messageId, others, message))
    }

    fun notify(notice: Notice, occurrence: Occurrence) {
        val id = EffectId("notice/$notice/${occurrence.id}#${occurrence.generation}")
        emit(Effect.Notify(id, occurrence.version, notice, occurrence.id.alarmId, occurrence.id))
    }

    fun finish(reply: Reply): Transition {
        val effects = emitted.mapNotNull { state.pendingEffects[it] }.sortedBy(::executionOrder)
        return Transition(state, effects, reply)
    }

    /** Silence first, then timers, so that the next alarm is armed before any sound starts. */
    private fun executionOrder(effect: Effect): Int = when (effect) {
        is Effect.StopAudio -> 0
        is Effect.CancelTimer -> 1
        is Effect.ArmTimer -> 2
        is Effect.StartAudio -> 3
        is Effect.Broadcast -> 4
        is Effect.RequestSnapshot -> 5
        is Effect.Notify -> 6
    }
}

internal val APPLIED = Reply(ResultCode.APPLIED)

internal fun stale(reason: Reason) = Reply(ResultCode.STALE, reason)

internal fun rejected(reason: Reason) = Reply(ResultCode.REJECTED, reason)

internal fun failed(reason: Reason) = Reply(ResultCode.FAILED, reason)
