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
internal fun Reduction.materialize(stored: AlarmRecord) {
    var record = withCorrectedStart(stored)
    val planned = plannedDates(record)
    val existing = occurrencesOf(record.alarmId)
    val hadMismatch = existing.any { it.tzMismatch }
    for (occurrence in existing) {
        if (!occurrence.isStarted(now.utcMs) && occurrence.id.date !in planned && !startedForAuthor(record, occurrence)) {
            release(occurrence)
            remove(occurrence.id)
            record = record.copy(lastGeneration = maxOf(record.lastGeneration, occurrence.generation))
        }
    }
    val spec = record.spec
    if (spec != null) {
        planned.forEach { (date, base) -> syncDate(record, spec, date, base) }
        val zoneDate = AlarmCalendar.localDate(now.utcMs, spec.zoneId)
        val oldest = zoneDate.minusDays(2)
        put(
            record.copy(
                materializedOn = zoneDate,
                stamps = record.stamps.filterKeys { it >= oldest },
                moves = record.moves.filterKeys { it >= oldest },
            ),
        )
    }
    if (!hadMismatch && occurrencesOf(record.alarmId).any { it.tzMismatch }) {
        val version = EffectVersion(record.revision, round = 0, generation = 0)
        val id = EffectId("notice/${Notice.TZDATA_MISMATCH}/${record.alarmId}#${record.revision}")
        emit(Effect.Notify(id, version, Notice.TZDATA_MISMATCH, record.alarmId, occurrenceId = null))
    }
}

/**
 * A plan written under a fast clock starts too late: its first label lies behind real dates. Once the
 * author's clock is known to be ahead, the plan covers the time from now on (R1).
 */
private fun Reduction.withCorrectedStart(record: AlarmRecord): AlarmRecord {
    // A small difference is usual. Reacting to it would ring on a date that the author left out after Stop.
    if (record.authoredUtcMs <= now.utcMs + Limits.EARLY_RETRY_MS) return record
    return record.copy(effectiveFromUtcMs = minOf(record.effectiveFromUtcMs, now.utcMs), authoredUtcMs = now.utcMs)
}

/** Extends horizons on a new local day and makes sure that the nearest signal of every alarm is armed. */
internal fun Reduction.ensureArmed() {
    reopenClosedTooEarly()
    replaceMoved()
    for (record in orderedAlarms()) {
        val spec = record.spec
        if (spec != null && record.materializedOn != AlarmCalendar.localDate(now.utcMs, spec.zoneId)) {
            materialize(record)
        }
    }
    val waiting = orderedOccurrences().filter { it.isWaiting }
    waiting.filter { it.baseUtcMs <= now.utcMs && isIdle(it) || isDueWithoutTimer(it) }.forEach(::settle)
    waiting.filter { it.baseUtcMs > now.utcMs }
        .groupBy { it.id.alarmId }
        .mapNotNull { (_, future) -> future.minByOrNull { it.baseUtcMs } }
        .filter(::isIdle)
        .forEach(::arm)
}

/**
 * A wrong clock may have closed or started an occurrence before its real time. Once the clock is corrected and
 * the time is ahead again, the occurrence is planned anew (R1). The clock never reopens a Stop.
 */
private fun Reduction.reopenClosedTooEarly() {
    val premature = orderedOccurrences().filter(::isClosedTooEarly)
    for (occurrence in premature) {
        val phase = if (occurrence.round > 0) Phase.SNOOZED else Phase.PENDING_ARM
        val reopened = withArmState(stopSound(occurrence), ArmState.IDLE)
        put(reopened.copy(phase = phase, generation = occurrence.generation + 1, closedUtcMs = null))
    }
    // The plan may have changed while the occurrence looked finished.
    premature.map { it.id.alarmId }.distinct().mapNotNull { state.alarms[it] }.forEach(::materialize)
}

private fun Reduction.isClosedTooEarly(occurrence: Occurrence): Boolean {
    val plan = localPlan(occurrence) ?: return false
    val latest = now.utcMs + Limits.SKEW_MS
    return when (occurrence.phase) {
        Phase.MISSED, Phase.TIMED_OUT -> plan.triggerUtcMs > latest
        // After a reboot the clock may have lost the time, so a ring from the previous boot goes on.
        Phase.RINGING -> occurrence.ringing?.started?.bootId == now.bootId && plan.triggerUtcMs > latest
        // A snooze moves the trigger of a suppressed target too, and it must stay silent then.
        Phase.SUPPRESSED -> occurrence.baseUtcMs > latest
        else -> false
    }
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

/** The scheduler refused this signal and its time has come, so any input starts it. */
private fun Reduction.isDueWithoutTimer(occurrence: Occurrence): Boolean {
    val plan = localPlan(occurrence) ?: return false
    return plan.armState == ArmState.FAILED && plan.triggerUtcMs <= now.utcMs
}

/** Dates to keep planned, with the author's labels first and local tzdata beyond them. */
internal fun Reduction.plannedDates(record: AlarmRecord): Map<LocalDate, Long> {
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

/** The author left out a date that had already started there: a slower clock must not cancel it here. */
private fun startedForAuthor(record: AlarmRecord, occurrence: Occurrence): Boolean =
    occurrence.phase != Phase.SKIPPED && !record.isSkipped(occurrence.id.date) && occurrence.baseUtcMs <= record.authoredUtcMs

private fun Reduction.syncDate(record: AlarmRecord, spec: AlarmSpec, date: LocalDate, baseUtcMs: Long) {
    val id = OccurrenceId(spec.alarmId, date)
    val old = state.occurrences[id]
    val skipped = record.isSkipped(date)
    // A cancelled Skip may become known after T: the own ring or the end of a snooze may still be ahead.
    val restored = old?.phase == Phase.SKIPPED && !skipped
    if (old != null && old.isStarted(now.utcMs) && !restored) return
    val unchanged = old != null && old.planRevision == spec.revision && old.baseUtcMs == baseUtcMs &&
        old.movedRevision == record.movedRevision(date) && (old.phase == Phase.SKIPPED) == skipped
    if (unchanged) return
    if (old != null) release(old)
    val next = newOccurrence(record, spec, date, baseUtcMs, old)
    put(next)
    // A Snooze learned during the Skip belongs to this ring, unless the author has moved the date since.
    val snooze = old?.snooze?.takeIf { restored && record.movedRevision(date) <= old.planRevision }
    if (snooze != null) mergeSnooze(next, snooze)
}

/** Round 0 of [date] by the current plan. Of [old] only the versions and the open delivery are kept. */
internal fun Reduction.newOccurrence(
    record: AlarmRecord,
    spec: AlarmSpec,
    date: LocalDate,
    baseUtcMs: Long,
    old: Occurrence?,
): Occurrence {
    // Actions of the revisions before the last move are refused, so their times do not matter.
    val movedRevision = record.movedRevision(date)
    val firstBase = old?.takeIf { movedRevision <= it.planRevision }?.firstBaseUtcMs ?: baseUtcMs
    return Occurrence(
        id = OccurrenceId(spec.alarmId, date),
        planRevision = spec.revision,
        movedRevision = movedRevision,
        baseUtcMs = baseUtcMs,
        firstBaseUtcMs = minOf(baseUtcMs, firstBase),
        snoozeSec = spec.snoozeSec,
        targets = targetPlans(spec, baseUtcMs),
        phase = when {
            record.isSkipped(date) -> Phase.SKIPPED
            spec.target(self) == null -> Phase.OBSERVED
            else -> Phase.PENDING_ARM
        },
        tzMismatch = baseUtcMs != AlarmCalendar.baseUtcMs(spec, date),
        generation = maxOf(old?.generation ?: 0, record.lastGeneration) + 1,
        delivery = old?.delivery,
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
