package dev.wakemesh.domain.engine

import dev.wakemesh.domain.calendar.AlarmCalendar
import dev.wakemesh.domain.model.AlarmRecord
import dev.wakemesh.domain.model.AlarmSpec
import dev.wakemesh.domain.model.DeviceId
import dev.wakemesh.domain.model.Effect
import dev.wakemesh.domain.model.EffectId
import dev.wakemesh.domain.model.EffectVersion
import dev.wakemesh.domain.model.Input
import dev.wakemesh.domain.model.OccurrenceStamp
import dev.wakemesh.domain.model.Origin
import dev.wakemesh.domain.model.Outbound
import dev.wakemesh.domain.model.Phase
import dev.wakemesh.domain.model.Reason
import dev.wakemesh.domain.model.Reply
import dev.wakemesh.domain.model.SkipMark
import java.time.LocalDate
import kotlin.math.abs

internal fun Reduction.upsert(input: Input.UpsertAlarm): Reply {
    if (!mayWrite(input.origin, input.spec)) return rejected(Reason.FORBIDDEN)
    val existing = state.alarms[input.spec.alarmId]
    val local = input.origin is Origin.Local
    val plan = if (local) withMoves(input.spec, existing) else MovedPlan(input.spec, movesOf(input.stamps))
    val spec = plan.spec
    if (existing != null) refuseRevision(existing, input.origin, spec)?.let { return it }

    val stamps = if (local && input.stamps.isEmpty()) authorStamps(plan, existing) else input.stamps
    if (!areValid(spec, stamps)) return rejected(Reason.INVALID_PLAN)
    // A past one-shot would be accepted and never ring.
    if (local && spec.enabled && stamps.none { it.baseUtcMs > now.utcMs }) return rejected(Reason.INVALID_PLAN)

    val labels = stamps.associate { it.date to it.baseUtcMs }
    val record = if (existing != null && existing.revision == spec.revision) {
        if (labels.any { (date, utc) -> (existing.stamps[date] ?: utc) != utc }) return conflict(input.origin, spec.revision)
        // A repeated plan may carry a Skip or its cancellation whose own message was lost. The larger revision wins.
        val marks = marksOf(spec.revision, stamps)
        if (marks.any { (date, mark) -> existing.skips[date].let { it?.revision == mark.revision && it != mark } }) {
            return conflict(input.origin, spec.revision)
        }
        val newer = marks.filter { (date, mark) -> mark.revision > (existing.skips[date]?.revision ?: 0) }
        existing.copy(stamps = existing.stamps + labels, skips = existing.skips + newer, moves = existing.moves + plan.moves)
    } else {
        AlarmRecord(
            alarmId = spec.alarmId,
            writerId = spec.writerId,
            revision = spec.revision,
            spec = spec,
            stamps = labels,
            skips = mergedSkips(spec.revision, existing, stamps, local),
            effectiveFromUtcMs = firstPlanned(stamps, authoredAt(input.origin)) ?: acceptedFrom(input.origin),
            authoredUtcMs = authoredAt(input.origin),
            lastGeneration = existing?.lastGeneration ?: 0,
            moves = plan.moves,
        )
    }
    put(record)
    materialize(record)
    if (local) {
        publish(input.origin, spec.revision, targetsOf(existing) + targetsOf(record), Outbound.Upsert(spec, stamps))
    }
    return APPLIED
}

internal fun Reduction.delete(input: Input.DeleteAlarm): Reply {
    val existing = state.alarms[input.alarmId]
    if (!mayReplace(input.origin, existing)) return rejected(Reason.FORBIDDEN)
    if (existing == null && input.origin is Origin.Local) return rejected(Reason.UNKNOWN_PLAN)
    if (existing != null) {
        if (existing.deleted && existing.revision == input.revision) return APPLIED
        if (input.revision < existing.revision) return stale(Reason.OUTDATED)
        if (input.revision == existing.revision) return conflict(input.origin, input.revision)
    }
    // The tombstone is stored even for an unknown alarm: a late older UPSERT must not create it.
    val authored = authoredAt(input.origin)
    val tombstone = AlarmRecord(input.alarmId, senderOf(input.origin), input.revision, spec = null, authoredUtcMs = authored)
    put(tombstone)
    materialize(tombstone)
    if (input.origin is Origin.Local) {
        publish(input.origin, input.revision, targetsOf(existing), Outbound.Delete(input.alarmId, input.revision))
    }
    return APPLIED
}

internal fun Reduction.skip(input: Input.SkipOccurrence): Reply {
    val id = input.occurrenceId
    val local = input.origin is Origin.Local
    val record = state.alarms[id.alarmId]
        ?: return if (local) rejected(Reason.UNKNOWN_PLAN) else failed(Reason.UNKNOWN_PLAN)
    if (!mayReplace(input.origin, record)) return rejected(Reason.FORBIDDEN)
    val spec = record.spec ?: return stale(Reason.OUTDATED)
    val mark = record.skips[id.date]
    val newest = if (local) record.latestRevision else record.revision
    if (input.revision <= newest || mark != null && input.revision < mark.revision) return stale(Reason.OUTDATED)
    if (mark != null && input.revision == mark.revision) {
        return if (mark.skipped == input.skip) APPLIED else conflict(input.origin, input.revision)
    }
    if (!AlarmCalendar.isScheduled(spec, id.date)) {
        // The skip may have overtaken the plan that adds this date.
        return if (local) rejected(Reason.INVALID_PLAN) else failed(Reason.UNKNOWN_PLAN)
    }
    val base = record.stamps[id.date] ?: AlarmCalendar.baseUtcMs(spec, id.date)
    // Sent in time by the author's clock: either ours is fast or the message is late.
    val sentInTime = input.origin is Origin.Remote && input.origin.sentUtcMs < base
    // A late cancellation can only add a ring, so it is not refused.
    val restores = !input.skip && sentInTime && state.occurrences[id]?.phase == Phase.SKIPPED
    // Only a future date may be skipped: a late Skip never silences a started occurrence.
    if (!restores && (base <= now.utcMs || state.occurrences[id]?.isStarted(now.utcMs) == true)) {
        // Not a final answer: the clock may be corrected.
        return if (sentInTime) failed(Reason.CLOCK_SKEW) else rejected(Reason.INVALID_STATE)
    }

    // Every future skip must fit into the next plan next to the dates of the horizon.
    if (local && input.skip && futureSkips(record, spec) >= Limits.MAX_FUTURE_SKIPS) return rejected(Reason.SKIP_LIMIT)

    val updated = record.copy(skips = record.skips + (id.date to SkipMark(input.revision, input.skip)))
    put(updated)
    materialize(updated)
    if (local) publish(input.origin, input.revision, targetsOf(record), Outbound.Skip(id, input.revision, input.skip))
    return APPLIED
}

private fun Reduction.futureSkips(record: AlarmRecord, spec: AlarmSpec): Int =
    record.skips.count { (date, mark) -> mark.skipped && AlarmCalendar.baseUtcMs(spec, date) > now.utcMs }

private fun Reduction.refuseRevision(existing: AlarmRecord, origin: Origin, spec: AlarmSpec): Reply? {
    val revision = spec.revision
    val newest = if (origin is Origin.Local) existing.latestRevision else existing.revision
    return when {
        revision < existing.revision -> stale(Reason.OUTDATED)
        existing.deleted && revision == existing.revision -> stale(Reason.OUTDATED)
        existing.deleted -> rejected(Reason.INVALID_STATE)
        revision == existing.revision && existing.spec != spec -> conflict(origin, revision)
        revision > existing.revision && revision <= newest -> stale(Reason.OUTDATED)
        else -> null
    }
}

/** The stored plan stays in force; the author is asked for the full state. */
private fun Reduction.conflict(origin: Origin, revision: Long): Reply {
    if (origin is Origin.Remote) {
        val version = EffectVersion(revision, round = 0, generation = 0)
        emit(Effect.RequestSnapshot(EffectId("snapshot/${origin.messageId}"), version, origin.senderId))
    }
    return rejected(Reason.REVISION_CONFLICT)
}

/**
 * Labels of the author: dates whose time is still ahead. A label does not revive a date that has rung, only a
 * move to a later time does. Every future skip is repeated: only an explicit command cancels it.
 */
private fun Reduction.authorStamps(plan: MovedPlan, existing: AlarmRecord?): List<OccurrenceStamp> {
    val spec = plan.spec
    val marks = existing?.skips.orEmpty()
    val skipped = { date: LocalDate -> marks[date]?.skipped == true }
    val planned = if (spec.enabled) {
        val horizon = AlarmCalendar.materialize(spec, now.utcMs + 1, Limits.HORIZON_DAYS)
        val next = AlarmCalendar.next(spec, now.utcMs, skipped)
        (horizon + listOfNotNull(next)).distinct()
            .map { OccurrenceStamp(it.date, it.baseUtcMs, skipped(it.date), marks[it.date]?.revision) }
    } else {
        emptyList()
    }
    val labelled = planned.map { it.date }.toSet()
    val others = marks.filterKeys { it !in labelled && AlarmCalendar.isScheduled(spec, it) }.toSortedMap()
        .map { (date, mark) -> OccurrenceStamp(date, AlarmCalendar.baseUtcMs(spec, date), mark.skipped, mark.revision) }
    val (otherSkips, otherCancelled) = others.partition { it.skipped }
    // Skips that look past are sent too, because this clock may be fast. They only use the free places.
    val (future, past) = otherSkips.partition { it.baseUtcMs > now.utcMs }
    // Only a repeated plan needs a cancelled skip that is newer than it. A past one would look like a planned date.
    val cancelled = otherCancelled.filter { it.baseUtcMs > now.utcMs && marks.getValue(it.date).revision > spec.revision }
    val extra = (future + cancelled + past.reversed()).take(Limits.MAX_STAMPS - planned.size)
    // WM/1 requires labels in date order.
    return (planned + extra).sortedBy { it.date }.map { it.copy(movedRevision = plan.moves[it.date]) }
}

private fun areValid(spec: AlarmSpec, stamps: List<OccurrenceStamp>): Boolean =
    stamps.distinctBy { it.date }.size == stamps.size && stamps.all {
        AlarmCalendar.isScheduled(spec, it.date) && (it.movedRevision ?: 0) <= spec.movedRevision &&
            abs(it.baseUtcMs - AlarmCalendar.baseUtcMs(spec, it.date)) <= Limits.MAX_STAMP_SHIFT_MS
    }

private fun movesOf(stamps: List<OccurrenceStamp>): Map<LocalDate, Long> =
    stamps.mapNotNull { stamp -> stamp.movedRevision?.let { stamp.date to it } }.toMap()

/** Revision of every skip register that the labels carry. */
private fun marksOf(planRevision: Long, stamps: List<OccurrenceStamp>): Map<LocalDate, SkipMark> =
    stamps.mapNotNull { stamp ->
        val revision = stamp.skipRevision ?: planRevision.takeIf { stamp.skipped }
        revision?.let { stamp.date to SkipMark(it, stamp.skipped) }
    }.toMap()

/**
 * A full plan replaces older skips with its own; newer Skip messages survive. The author also keeps
 * skips that the plan cannot carry now, for example on a weekday that was switched off.
 */
private fun mergedSkips(
    revision: Long,
    existing: AlarmRecord?,
    stamps: List<OccurrenceStamp>,
    local: Boolean,
): Map<LocalDate, SkipMark> {
    val own = marksOf(revision, stamps)
    val known = existing?.skips.orEmpty()
    val kept = if (local) known.filterValues { it.skipped } else emptyMap()
    return kept + own + known.filter { (date, mark) -> mark.revision > maxOf(revision, own[date]?.revision ?: 0) }
}

/** A skip older than the plan itself says nothing about the date from which the plan is in force. */
private fun firstPlanned(stamps: List<OccurrenceStamp>, authoredUtcMs: Long): Long? =
    stamps.filter { !it.skipped || it.baseUtcMs > authoredUtcMs }.minOfOrNull { it.baseUtcMs }

/** Without labels a delayed plan still covers the time since it was sent. */
private fun Reduction.acceptedFrom(origin: Origin): Long =
    if (origin is Origin.Remote) minOf(origin.sentUtcMs, now.utcMs) else now.utcMs

private fun Reduction.authoredAt(origin: Origin): Long = if (origin is Origin.Remote) origin.sentUtcMs else now.utcMs

private fun targetsOf(record: AlarmRecord?): Set<DeviceId> =
    record?.spec?.targets?.map { it.deviceId }?.toSet().orEmpty()

private fun Reduction.publish(origin: Origin, revision: Long, recipients: Set<DeviceId>, message: Outbound) =
    broadcast(origin.messageId, EffectVersion(revision, round = 0, generation = 0), recipients, message)
