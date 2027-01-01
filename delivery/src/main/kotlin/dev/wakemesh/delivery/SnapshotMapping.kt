package dev.wakemesh.delivery

import dev.wakemesh.domain.calendar.AlarmCalendar
import dev.wakemesh.domain.engine.Limits
import dev.wakemesh.domain.model.AlarmId
import dev.wakemesh.domain.model.AlarmRecord
import dev.wakemesh.domain.model.AlarmSpec
import dev.wakemesh.domain.model.DeviceId
import dev.wakemesh.domain.model.Input
import dev.wakemesh.domain.model.MessageId
import dev.wakemesh.domain.model.Occurrence
import dev.wakemesh.domain.model.OccurrenceId
import dev.wakemesh.domain.model.OccurrenceStamp
import dev.wakemesh.domain.model.Origin
import dev.wakemesh.domain.model.Phase
import dev.wakemesh.domain.model.SnoozeVector
import dev.wakemesh.domain.model.State
import dev.wakemesh.protocol.OutcomeState
import dev.wakemesh.protocol.v1.AlarmRevision
import dev.wakemesh.protocol.v1.OccurrenceOutcome
import dev.wakemesh.protocol.v1.SnapshotRecord
import dev.wakemesh.protocol.v1.SyncRequest
import java.util.UUID

/**
 * Full state of the author [State.self]: own alarms, tombstones and shared outcomes.
 *
 * Losses: the author of a Stop or Snooze is replaced by the snapshot writer. Local outcomes (MISSED,
 * TIMED_OUT, SUPPRESSED) do not concern other nodes and are left out.
 */
fun State.toSnapshotRecords(nowUtcMs: Long): List<SnapshotRecord> {
    val own = alarms.values.filter { it.writerId == self }.map { record ->
        val spec = record.spec
        val builder = SnapshotRecord.newBuilder()
        if (spec == null) {
            builder.setDeletion(toWireDelete(record.alarmId, record.revision))
        } else {
            builder.setAlarm(toWire(spec, stampsOf(record, spec, nowUtcMs)))
        }
        builder.build()
    }
    return own + occurrences.values.mapNotNull { it.toOutcome() }.map { SnapshotRecord.newBuilder().setOutcome(it).build() }
}

/**
 * Records of a complete snapshot as inputs, plans first. Message IDs are derived from the snapshot,
 * so a repeated page set is a duplicate and a new snapshot is not. A record missing from the
 * snapshot deletes nothing.
 */
fun snapshotInputs(
    state: State,
    writer: DeviceId,
    snapshotId: String,
    sentUtcMs: Long,
    epoch: Long,
    records: List<SnapshotRecord>,
): List<Input> {
    fun origin(key: String) = Origin.Remote(
        writer,
        MessageId(UUID.nameUUIDFromBytes("snapshot|$snapshotId|$key".toByteArray()).toString()),
        epoch,
        sentUtcMs,
    )
    val plans = records.mapNotNull { record ->
        when (record.recordCase) {
            SnapshotRecord.RecordCase.ALARM -> record.alarm.toInput(origin(record.alarm.spec.alarmId))
            SnapshotRecord.RecordCase.DELETION -> Input.DeleteAlarm(
                origin(record.deletion.alarmId),
                AlarmId(record.deletion.alarmId),
                record.deletion.revision,
            )
            else -> null
        }
    }
    val outcomes = records.filter { it.hasOutcome() }.mapNotNull { record ->
        record.outcome.toInput(state, origin(record.outcome.occurrenceId))
    }
    return plans + outcomes
}

/**
 * True when the writer of [outcomes] already knows the last local action on [occurrence]. A Stop of a time that
 * the author has moved since says nothing about the present ring.
 */
fun isCovered(occurrence: Occurrence, outcomes: List<OccurrenceOutcome>): Boolean {
    val outcome = outcomes.firstOrNull { it.occurrenceId == occurrence.id.toString() } ?: return false
    if (outcome.state == OutcomeState.DISMISSED.name) return outcome.planRevision >= occurrence.movedRevision
    val snooze = occurrence.snooze ?: return false
    return occurrence.phase != Phase.DISMISSED && outcome.state == OutcomeState.SNOOZED.name &&
        outcome.planRevision >= occurrence.movedRevision &&
        outcome.compareMoment(snooze) >= 0
}

fun State.toSyncRequest(): SyncRequest = SyncRequest.newBuilder()
    .addAllRevisionVector(
        alarms.values.map { AlarmRevision.newBuilder().setAlarmId(it.alarmId.value).setRevision(it.latestRevision).build() },
    )
    .addAllActiveIds(
        occurrences.values.filter { it.phase == Phase.RINGING || it.phase == Phase.SNOOZED }.map { it.id.toString() },
    )
    .build()

/**
 * Labels of the plan, dates planned later, when a wrong author clock was corrected, and future dates
 * with a skip register. Each one carries the state and the revision of its register. An old plan has more dates
 * than fit: the future ones come first, then the latest past ones.
 */
private fun State.stampsOf(record: AlarmRecord, spec: AlarmSpec, nowUtcMs: Long): List<OccurrenceStamp> {
    val planned = occurrences.values
        .filter { it.id.alarmId == record.alarmId && it.planRevision == record.revision }
        .associate { it.id.date to it.baseUtcMs }
    val marked = record.skips.keys.filter { AlarmCalendar.isScheduled(spec, it) }
        .associateWith { AlarmCalendar.baseUtcMs(spec, it) }
        .filterValues { it > nowUtcMs }
    val (future, past) = (marked + planned + record.stamps).entries.sortedBy { it.key }.partition { it.value > nowUtcMs }
    return (future + past.reversed()).take(Limits.MAX_STAMPS).sortedBy { it.key }.map { (date, base) ->
        val mark = record.skips[date]
        OccurrenceStamp(date, base, mark?.skipped == true, mark?.revision, record.moves[date])
    }
}

private fun Occurrence.toOutcome(): OccurrenceOutcome? {
    val vector = snooze
    val state = when {
        phase == Phase.DISMISSED -> OutcomeState.DISMISSED
        vector != null -> OutcomeState.SNOOZED
        else -> return null
    }
    val builder = OccurrenceOutcome.newBuilder()
        .setOccurrenceId(id.toString())
        // A Stop belongs to the time that it has stopped, whatever plan came later.
        .setPlanRevision(dismissal?.planRevision ?: planRevision)
        .setRound(round)
        .setState(state.name)
    if (state == OutcomeState.SNOOZED && vector != null) {
        builder.setResumeUtcMs(vector.resumeUtcMs)
        if (vector.fromOffsetSec > 0) builder.setFromOffsetSec(vector.fromOffsetSec)
    }
    return builder.build()
}

/** A snooze that is known already is not repeated. Rounds of a later plan may start anew, so the engine decides. */
private fun OccurrenceOutcome.toInput(state: State, origin: Origin.Remote): Input? {
    val id = occurrenceId(occurrenceId)
    val known = state.occurrences[id]
    if (this.state == OutcomeState.DISMISSED.name) {
        val covered = known?.dismissal?.let { it.planRevision >= planRevision } == true
        return if (covered) null else Input.RemoteStop(origin, id, planRevision, round)
    }
    if (this.state != OutcomeState.SNOOZED.name) return null
    val vector = known?.snooze
    val newer = vector == null || planRevision > known.planRevision || compareMoment(vector) > 0
    return if (newer) Input.RemoteSnooze(origin, id, planRevision, round, resumeUtcMs, fromOffsetSec) else null
}

/** The order of [SnoozeVector] without the author: a snapshot does not tell who pressed Snooze. */
private fun OccurrenceOutcome.compareMoment(vector: SnoozeVector): Int =
    compareValuesBy(
        Triple(round, resumeUtcMs, fromOffsetSec),
        Triple(vector.round, vector.resumeUtcMs, vector.fromOffsetSec),
        { it.first },
        { it.second },
        { it.third },
    )

