package dev.wakemesh.domain.engine

import dev.wakemesh.domain.calendar.AlarmCalendar
import dev.wakemesh.domain.model.AlarmRecord
import dev.wakemesh.domain.model.AlarmSpec
import dev.wakemesh.domain.model.ArmState
import dev.wakemesh.domain.model.Effect
import dev.wakemesh.domain.model.EffectId
import dev.wakemesh.domain.model.EffectVersion
import dev.wakemesh.domain.model.Notice
import dev.wakemesh.domain.model.Occurrence
import dev.wakemesh.domain.model.OccurrenceId
import dev.wakemesh.domain.model.Phase
import dev.wakemesh.domain.model.TargetPlan
import java.time.LocalDate

/** Brings future occurrences in line with the record. Started ones keep their own revision. */
internal fun Reduction.materialize(record: AlarmRecord) {
    val planned = plannedDates(record)
    val existing = occurrencesOf(record.alarmId)
    val hadMismatch = existing.any { it.tzMismatch }
    for (occurrence in existing) {
        if (!occurrence.isStarted(now.utcMs) && occurrence.id.date !in planned) {
            release(occurrence)
            remove(occurrence.id)
        }
    }
    val spec = record.spec
    if (spec != null) {
        planned.forEach { (date, base) -> syncDate(record, spec, date, base) }
        val zoneDate = AlarmCalendar.localDate(now.utcMs, spec.zoneId)
        put(record.copy(materializedOn = zoneDate, stamps = record.stamps.filterKeys { it >= zoneDate.minusDays(2) }))
    }
    if (!hadMismatch && occurrencesOf(record.alarmId).any { it.tzMismatch }) {
        val version = EffectVersion(record.revision, round = 0, generation = 0)
        val id = EffectId("notice/${Notice.TZDATA_MISMATCH}/${record.alarmId}#${record.revision}")
        emit(Effect.Notify(id, version, Notice.TZDATA_MISMATCH, record.alarmId, occurrenceId = null))
    }
}

/** Extends horizons on a new local day and makes sure that the nearest signal of every alarm is armed. */
internal fun Reduction.ensureArmed() {
    for (record in state.alarms.values.toList()) {
        val spec = record.spec
        if (spec != null && record.materializedOn != AlarmCalendar.localDate(now.utcMs, spec.zoneId)) {
            materialize(record)
        }
    }
    val waiting = state.occurrences.values.filter { it.isWaiting }
    waiting.filter { it.baseUtcMs <= now.utcMs && isIdle(it) }.forEach(::settle)
    waiting.filter { it.baseUtcMs > now.utcMs }
        .groupBy { it.id.alarmId }
        .mapNotNull { (_, future) -> future.minByOrNull { it.baseUtcMs } }
        .filter(::isIdle)
        .forEach(::arm)
}

internal fun Reduction.prune() {
    val oldest = now.utcMs - Limits.RETENTION_MS
    state = state.copy(
        occurrences = state.occurrences.filterValues {
            it.phase == Phase.RINGING || maxOf(it.baseUtcMs, it.closedUtcMs ?: 0) >= oldest
        },
        inbox = state.inbox.filterValues { it.receivedUtcMs >= oldest },
    )
}

private fun Reduction.isIdle(occurrence: Occurrence) = localPlan(occurrence)?.armState == ArmState.IDLE

/** Dates to keep planned, with the author's labels first and local tzdata beyond them. */
private fun Reduction.plannedDates(record: AlarmRecord): Map<LocalDate, Long> {
    val spec = record.spec ?: return emptyMap()
    val concernsUs = spec.target(self) != null || state.household.ownerId == self
    if (!spec.enabled || !concernsUs) return emptyMap()
    val base = { date: LocalDate -> record.stamps[date] ?: AlarmCalendar.baseUtcMs(spec, date) }
    val earliest = maxOf(record.effectiveFromUtcMs, now.utcMs - Limits.WINDOW_MS)
    val today = AlarmCalendar.localDate(now.utcMs, spec.zoneId)
    val horizon = (-1L until Limits.HORIZON_DAYS)
        .map { today.plusDays(it) }
        .filter { AlarmCalendar.isScheduled(spec, it) }
        .associateWith(base)
        .filterValues { it >= earliest }
    // A distant one-shot or a long run of skips must not leave the alarm without a timer.
    val next = AlarmCalendar.next(spec, maxOf(now.utcMs, record.effectiveFromUtcMs - 1), record::isSkipped)
    return if (next == null) horizon else horizon + (next.date to base(next.date))
}

private fun Reduction.syncDate(record: AlarmRecord, spec: AlarmSpec, date: LocalDate, baseUtcMs: Long) {
    val id = OccurrenceId(spec.alarmId, date)
    val old = state.occurrences[id]
    if (old != null && old.isStarted(now.utcMs)) return
    val skipped = record.isSkipped(date)
    val unchanged = old != null && old.planRevision == spec.revision && old.baseUtcMs == baseUtcMs &&
        (old.phase == Phase.SKIPPED) == skipped
    if (unchanged) return
    if (old != null) release(old)
    put(
        Occurrence(
            id = id,
            planRevision = spec.revision,
            baseUtcMs = baseUtcMs,
            firstBaseUtcMs = minOf(baseUtcMs, old?.firstBaseUtcMs ?: baseUtcMs),
            snoozeSec = spec.snoozeSec,
            targets = targetPlans(spec, baseUtcMs),
            phase = when {
                skipped -> Phase.SKIPPED
                spec.target(self) == null -> Phase.OBSERVED
                else -> Phase.PENDING_ARM
            },
            tzMismatch = baseUtcMs != AlarmCalendar.baseUtcMs(spec, date),
            generation = (old?.generation ?: 0) + 1,
        ),
    )
}

private fun targetPlans(spec: AlarmSpec, baseUtcMs: Long) = spec.targets.associate {
    it.deviceId to TargetPlan(
        deviceId = it.deviceId,
        offsetSec = it.offsetSec,
        presenceRule = it.presence,
        unknownPolicy = spec.unknownPolicy,
        soundProfile = it.soundProfile,
        triggerUtcMs = baseUtcMs + it.offsetSec * 1000L,
    )
}
