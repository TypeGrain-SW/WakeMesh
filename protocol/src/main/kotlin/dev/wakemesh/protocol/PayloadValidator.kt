package dev.wakemesh.protocol

import dev.wakemesh.protocol.v1.Ack
import dev.wakemesh.protocol.v1.AlarmArmed
import dev.wakemesh.protocol.v1.AlarmDelete
import dev.wakemesh.protocol.v1.AlarmSkip
import dev.wakemesh.protocol.v1.AlarmTriggered
import dev.wakemesh.protocol.v1.DeviceStatus
import dev.wakemesh.protocol.v1.Hello
import dev.wakemesh.protocol.v1.OccurrenceAction
import dev.wakemesh.protocol.v1.OccurrenceOutcome
import dev.wakemesh.protocol.v1.PresenceUpdate
import dev.wakemesh.protocol.v1.Snapshot
import dev.wakemesh.protocol.v1.SnapshotRecord
import dev.wakemesh.protocol.v1.SyncRequest

private val ROUNDS = 0..Wm1.MAX_SNOOZE_ROUND
private val SNOOZE_ROUNDS = 1..Wm1.MAX_SNOOZE_ROUND

/** Checks one message on its own. Rules that need stored state belong to the domain. */
internal class PayloadValidator(private val supportedCapabilities: Set<String>) {
    private val alarms = AlarmValidator(supportedCapabilities)

    fun validate(payload: Payload, messageId: String): WireError? = when (payload) {
        is Payload.Hello -> hello(payload.message)
        is Payload.Heartbeat -> deviceStatus(payload.message)
        is Payload.DeviceStatus -> deviceStatus(payload.message)
        is Payload.SyncRequest -> syncRequest(payload.message)
        is Payload.Snapshot -> snapshot(payload.message)
        is Payload.AlarmUpsert -> alarms.upsert(payload.message, prefix = "")
        is Payload.AlarmDelete -> alarmDelete(payload.message, prefix = "")
        is Payload.AlarmArmed -> alarmArmed(payload.message)
        is Payload.AlarmTriggered -> alarmTriggered(payload.message)
        is Payload.AlarmDismiss -> dismiss(payload.message)
        is Payload.AlarmSnooze -> snooze(payload.message)
        is Payload.AlarmSkip -> alarmSkip(payload.message)
        is Payload.PresenceUpdate -> presenceUpdate(payload.message)
        is Payload.Membership -> validateMembership(payload.message)
        is Payload.Ack -> ack(payload.message, messageId)
        is Payload.Error -> ack(payload.message, messageId)
            ?: ensure(!payload.message.confirmsApplied, "result", "ERROR cannot confirm an action")
    }

    private fun hello(hello: Hello): WireError? =
        checkRequired(hello.requiredCapabilitiesList, supportedCapabilities, "required_capabilities")
            ?: ensure(hello.supportedVersionsCount > 0, "supported_versions", "is missing")
            ?: ensure(hello.supportedVersionsList.all { it.major > 0 && it.minor >= 0 }, "supported_versions", "is out of range")
            ?: checkUnique(hello.supportedVersionsList.map { it.major }, "supported_versions")
            ?: checkCapabilities(hello.capabilitiesList, "capabilities")
            ?: checkKnown<DeviceRole>(hello.deviceRole, "device_role")
            ?: checkPositive(hello.epoch, "epoch")

    private fun deviceStatus(status: DeviceStatus): WireError? =
        checkPositive(status.seq, "seq")
            ?: checkKnown<PowerMode>(status.powerMode, "power_mode")
            ?: checkKnown<Readiness>(status.readiness, "readiness")
            ?: if (status.hasLastSyncUtcMs()) checkUtcMs(status.lastSyncUtcMs, "last_sync_utc_ms") else null

    private fun syncRequest(request: SyncRequest): WireError? =
        firstError(request.revisionVectorList, "revision_vector") { entry, field ->
            checkUuid(entry.alarmId, "$field.alarm_id") ?: checkPositive(entry.revision, "$field.revision")
        }
            ?: checkUnique(request.revisionVectorList.map { it.alarmId }, "revision_vector")
            ?: firstError(request.activeIdsList, "active_ids", ::checkOccurrenceId)
            ?: checkUnique(request.activeIdsList, "active_ids")
            ?: ensure(request.cursor.length <= Wm1.MAX_CURSOR_CHARS, "cursor", "is too long")

    private fun snapshot(snapshot: Snapshot): WireError? =
        checkUuid(snapshot.snapshotId, "snapshot_id")
            ?: checkUuid(snapshot.writerId, "writer_id")
            ?: checkNotNegative(snapshot.watermark, "watermark")
            ?: checkRange(snapshot.total, 1..Wm1.MAX_SNAPSHOT_PAGES, "total")
            ?: checkRange(snapshot.page, 1..snapshot.total, "page")
            ?: firstError(snapshot.recordsList, "records") { record, field ->
                snapshotRecord(record, snapshot.writerId, field)
            }
            ?: checkUnique(snapshot.recordsList.map { it.key() }, "records")

    private fun snapshotRecord(record: SnapshotRecord, writerId: String, field: String): WireError? =
        when (record.recordCase) {
            SnapshotRecord.RecordCase.ALARM ->
                alarms.upsert(record.alarm, "$field.alarm.")
                    ?: ensure(record.alarm.spec.writerId == writerId, "$field.alarm.spec.writer_id", "is not the snapshot writer")
            SnapshotRecord.RecordCase.DELETION -> alarmDelete(record.deletion, "$field.deletion.")
            SnapshotRecord.RecordCase.OUTCOME -> outcome(record.outcome, "$field.outcome.")
            // Skipping an unknown record would make an incomplete snapshot look complete.
            SnapshotRecord.RecordCase.RECORD_NOT_SET, null -> invalid(field, "has no known record")
        }

    private fun outcome(outcome: OccurrenceOutcome, prefix: String): WireError? {
        val snoozed = outcome.state == OutcomeState.SNOOZED.name
        return checkOccurrenceId(outcome.occurrenceId, "${prefix}occurrence_id")
            ?: checkPositive(outcome.planRevision, "${prefix}plan_revision")
            ?: checkRange(outcome.round, if (snoozed) SNOOZE_ROUNDS else ROUNDS, "${prefix}round")
            ?: checkKnown<OutcomeState>(outcome.state, "${prefix}state")
            ?: checkResume(outcome.hasResumeUtcMs(), outcome.resumeUtcMs, snoozed, "${prefix}resume_utc_ms")
            ?: checkFromOffset(outcome.hasFromOffsetSec(), outcome.fromOffsetSec, snoozed, "${prefix}from_offset_sec")
    }

    private fun alarmDelete(delete: AlarmDelete, prefix: String): WireError? =
        checkUuid(delete.alarmId, "${prefix}alarm_id") ?: checkPositive(delete.revision, "${prefix}revision")

    private fun alarmArmed(armed: AlarmArmed): WireError? =
        checkUuid(armed.alarmId, "alarm_id")
            ?: checkOccurrenceId(armed.occurrenceId, "occurrence_id")
            ?: ensure(armed.occurrenceId.startsWith(armed.alarmId), "occurrence_id", "belongs to another alarm")
            ?: checkPositive(armed.revision, "revision")
            ?: checkRange(armed.round, ROUNDS, "round")
            ?: checkUtcMs(armed.triggerUtcMs, "trigger_utc_ms")

    private fun alarmTriggered(triggered: AlarmTriggered): WireError? =
        checkOccurrenceId(triggered.occurrenceId, "occurrence_id")
            ?: checkPositive(triggered.planRevision, "plan_revision")
            ?: checkRange(triggered.round, ROUNDS, "round")
            ?: checkKnown<AudioState>(triggered.audioState, "audio_state")

    private fun dismiss(action: OccurrenceAction) = occurrenceAction(action, ROUNDS, resumeRequired = false)

    private fun snooze(action: OccurrenceAction) = occurrenceAction(action, SNOOZE_ROUNDS, resumeRequired = true)

    private fun occurrenceAction(action: OccurrenceAction, rounds: IntRange, resumeRequired: Boolean): WireError? =
        checkOccurrenceId(action.occurrenceId, "occurrence_id")
            ?: checkPositive(action.planRevision, "plan_revision")
            ?: checkRange(action.round, rounds, "round")
            ?: checkResume(action.hasResumeUtcMs(), action.resumeUtcMs, resumeRequired, "resume_utc_ms")
            ?: checkFromOffset(action.hasFromOffsetSec(), action.fromOffsetSec, resumeRequired, "from_offset_sec")

    private fun checkResume(present: Boolean, value: Long, required: Boolean, field: String): WireError? = when {
        present && !required -> invalid(field, "is allowed only for a snooze")
        !present && required -> invalid(field, "is missing")
        present -> checkUtcMs(value, field)
        else -> null
    }

    private fun checkFromOffset(present: Boolean, value: Int, allowed: Boolean, field: String): WireError? = when {
        !present -> null
        !allowed -> invalid(field, "is allowed only for a snooze")
        else -> checkRange(value, 0..Wm1.MAX_OFFSET_SEC, field)
    }

    private fun alarmSkip(skip: AlarmSkip): WireError? =
        checkOccurrenceId(skip.occurrenceId, "occurrence_id")
            ?: checkPositive(skip.revision, "revision")
            ?: ensure(skip.hasSkip(), "skip", "is missing")

    private fun presenceUpdate(update: PresenceUpdate): WireError? =
        checkUuid(update.ownerId, "owner_id")
            ?: checkPositive(update.seq, "seq")
            ?: checkKnown<PresenceState>(update.state, "state")
            ?: checkUtcMs(update.observedUtcMs, "observed_utc_ms")
            ?: checkUtcMs(update.validUntilUtcMs, "valid_until_utc_ms")
            ?: ensure(update.validUntilUtcMs > update.observedUtcMs, "valid_until_utc_ms", "must be after observed_utc_ms")

    private fun ack(ack: Ack, messageId: String): WireError? =
        checkUuid(ack.inReplyTo, "in_reply_to")
            ?: ensure(ack.inReplyTo != messageId, "in_reply_to", "points to the message itself")
            ?: checkKnown<AckResult>(ack.result, "result")
            ?: ackReason(ack)
            ?: checkNotNegative(ack.revision, "revision")
            ?: armedTime(ack)

    private fun ackReason(ack: Ack): WireError? {
        if (ack.reason.isNotEmpty()) {
            return checkKnown<AckReason>(ack.reason, "reason")
                ?: ensure(ack.result != AckResult.APPLIED.name, "reason", "contradicts APPLIED")
        }
        val needsReason = ack.result == AckResult.REJECTED.name || ack.result == AckResult.FAILED.name
        return ensure(!needsReason, "reason", "is missing")
    }

    private fun armedTime(ack: Ack): WireError? {
        if (!ack.hasArmedUtcMs()) return null
        return ensure(ack.confirmsApplied, "armed_utc_ms", "contradicts the result")
            ?: checkUtcMs(ack.armedUtcMs, "armed_utc_ms")
    }
}

/** Checked before the other fields: an unknown capability may change their meaning. */
internal fun checkRequired(required: List<String>, supported: Set<String>, field: String): WireError? =
    checkCapabilities(required, field)
        ?: unsupported(field, "requires an unknown capability").takeIf { !supported.containsAll(required) }

/** An alarm and its tombstone share a key: one snapshot cannot contain both. */
internal fun SnapshotRecord.key(): String = when (recordCase) {
    SnapshotRecord.RecordCase.ALARM -> alarm.spec.alarmId
    SnapshotRecord.RecordCase.DELETION -> deletion.alarmId
    SnapshotRecord.RecordCase.OUTCOME -> outcome.occurrenceId
    SnapshotRecord.RecordCase.RECORD_NOT_SET, null -> ""
}
