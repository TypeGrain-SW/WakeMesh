package dev.wakemesh.runtime.storage

import dev.wakemesh.domain.model.AlarmId
import dev.wakemesh.domain.model.AlarmRecord
import dev.wakemesh.domain.model.AlarmSpec
import dev.wakemesh.domain.model.AlarmTarget
import dev.wakemesh.domain.model.Delivery
import dev.wakemesh.domain.model.DeviceId
import dev.wakemesh.domain.model.Dismissal
import dev.wakemesh.domain.model.Household
import dev.wakemesh.domain.model.MessageId
import dev.wakemesh.domain.model.Occurrence
import dev.wakemesh.domain.model.OccurrenceId
import dev.wakemesh.domain.model.PresenceReport
import dev.wakemesh.domain.model.PresenceState
import dev.wakemesh.domain.model.Ringing
import dev.wakemesh.domain.model.SkipMark
import dev.wakemesh.domain.model.SnoozeVector
import dev.wakemesh.domain.model.TargetPlan
import dev.wakemesh.domain.model.TimeSample
import java.time.DayOfWeek
import java.time.LocalTime
import java.time.ZoneId

/** Node fields that have no table of their own. */
internal data class NodeHeader(val household: Household, val presence: PresenceState, val bootId: String?)

/**
 * Payloads of the state tables. Every version is frozen by a golden test: change a format only by adding
 * a new version and keeping the old reader. A row of an older version stays readable and is written in the
 * current one with its next change.
 *
 * Version 2 adds [AlarmSpec.movedRevision], [Occurrence.movedRevision] and [Dismissal.planRevision].
 * Version 3 adds [AlarmRecord.moves] and the same mark in the labels of an unsent plan.
 * Version 4 adds [SnoozeVector.fromOffsetSec], also in an unsent Snooze.
 */
internal object StateCodec {
    const val VERSION = 4

    fun encode(value: NodeHeader) = encodePayload(VERSION) {
        with(value.household) {
            text(ownerId.value)
            long(membershipEpoch)
            list(members) { text(it.value) }
            list(controllers) { text(it.value) }
        }
        with(value.presence) {
            long(manualSeq)
            long(automaticSeq)
            listOf(manual, automatic, localContact).forEach { optional(it, ::report) }
        }
        optional(value.bootId, ::text)
    }

    fun decodeHeader(bytes: ByteArray): NodeHeader = decodeVersioned(bytes) {
        val household = Household(
            ownerId = deviceId(),
            membershipEpoch = long(),
            members = list(::deviceId).toSet(),
            controllers = list(::deviceId).toSet(),
        )
        val presence = PresenceState(long(), long(), optional(::report), optional(::report), optional(::report))
        NodeHeader(household, presence, optional(::text))
    }

    fun encode(value: AlarmRecord) = encodePayload(VERSION) {
        text(value.alarmId.value)
        text(value.writerId.value)
        long(value.revision)
        optional(value.spec, ::spec)
        list(value.stamps.entries) { (date, utcMs) ->
            date(date)
            long(utcMs)
        }
        list(value.skips.entries) { (date, mark) ->
            date(date)
            long(mark.revision)
            bool(mark.skipped)
        }
        long(value.effectiveFromUtcMs)
        optional(value.materializedOn, ::date)
        long(value.authoredUtcMs)
        long(value.lastGeneration)
        list(value.moves.entries) { (date, revision) ->
            date(date)
            long(revision)
        }
    }

    fun decodeAlarm(bytes: ByteArray): AlarmRecord = decodeVersioned(bytes) { version ->
        AlarmRecord(
            alarmId = AlarmId(text()),
            writerId = deviceId(),
            revision = long(),
            spec = optional { spec(version) },
            stamps = list { date() to long() }.toMap(),
            skips = list { date() to SkipMark(long(), bool()) }.toMap(),
            effectiveFromUtcMs = long(),
            materializedOn = optional(::date),
            authoredUtcMs = long(),
            lastGeneration = long(),
            moves = if (version >= DATE_MOVES) list { date() to long() }.toMap() else emptyMap(),
        )
    }

    fun encode(value: Occurrence) = encodePayload(VERSION) {
        occurrenceId(value.id)
        long(value.planRevision)
        long(value.baseUtcMs)
        long(value.firstBaseUtcMs)
        int(value.snoozeSec)
        list(value.targets.values, ::targetPlan)
        enum(value.phase)
        bool(value.tzMismatch)
        long(value.generation)
        optional(value.snooze, ::snooze)
        optional(value.ringing) { time(it.started) }
        optional(value.armFailure, ::enum)
        optional(value.dismissal) {
            text(it.senderId.value)
            text(it.messageId.value)
            long(it.planRevision)
        }
        optional(value.delivery) { delivery ->
            text(delivery.messageId.value)
            list(delivery.unconfirmed) { text(it.value) }
        }
        optional(value.closedUtcMs, ::long)
        optional(value.snoozedAt, ::time)
        long(value.movedRevision)
    }

    fun decodeOccurrence(bytes: ByteArray): Occurrence = decodeVersioned(bytes) { version ->
        val id = occurrenceId()
        val planRevision = long()
        Occurrence(
            id = id,
            planRevision = planRevision,
            baseUtcMs = long(),
            firstBaseUtcMs = long(),
            snoozeSec = int(),
            targets = list(::targetPlan).associateBy { it.deviceId },
            phase = enum(),
            tzMismatch = bool(),
            generation = long(),
            snooze = optional { snooze(hasOffset = version >= SNOOZE_OFFSETS) },
            ringing = optional { Ringing(time()) },
            armFailure = optional { enum() },
            dismissal = optional {
                Dismissal(deviceId(), MessageId(text()), if (version >= MOVED_DATES) long() else planRevision)
            },
            delivery = optional { Delivery(MessageId(text()), list(::deviceId).toSet()) },
            closedUtcMs = optional(::long),
            snoozedAt = optional(::time),
            movedRevision = if (version >= MOVED_DATES) long() else 0,
        )
    }
}

/** First version with the revision of the last move to a later time. */
private const val MOVED_DATES = 2

/** First version with that revision for every date. */
internal const val DATE_MOVES = 3

/** First version with the delay that a Snooze counts from. */
internal const val SNOOZE_OFFSETS = 4

/** For [StateCodec] and [EffectCodec], which share the format of the schedule and therefore the version. */
internal fun <T> decodeVersioned(bytes: ByteArray, read: FieldReader.(version: Int) -> T): T = decodePayload(bytes) { version ->
    if (version !in 1..StateCodec.VERSION) unsupportedVersion(version)
    read(version)
}

internal fun FieldWriter.occurrenceId(id: OccurrenceId) {
    text(id.alarmId.value)
    date(id.date)
}

internal fun FieldReader.occurrenceId() = OccurrenceId(AlarmId(text()), date())

internal fun FieldReader.deviceId() = DeviceId(text())

internal fun FieldWriter.time(value: TimeSample) {
    long(value.utcMs)
    long(value.monotonicMs)
    text(value.bootId)
}

internal fun FieldReader.time() = TimeSample(long(), long(), text())

internal fun FieldWriter.snooze(value: SnoozeVector, hasOffset: Boolean = true) {
    int(value.round)
    long(value.resumeUtcMs)
    text(value.senderId.value)
    text(value.messageId.value)
    if (hasOffset) int(value.fromOffsetSec)
}

internal fun FieldReader.snooze(hasOffset: Boolean) =
    SnoozeVector(int(), long(), deviceId(), MessageId(text()), if (hasOffset) int() else 0)

internal fun FieldWriter.report(value: PresenceReport) {
    enum(value.status)
    long(value.observedUtcMs)
    long(value.validUntilUtcMs)
}

internal fun FieldReader.report() = PresenceReport(enum(), long(), long())

internal fun FieldWriter.spec(value: AlarmSpec) {
    text(value.alarmId.value)
    long(value.revision)
    text(value.writerId.value)
    text(value.zoneId.id)
    int(value.localTime.toSecondOfDay())
    list(value.targets) {
        text(it.deviceId.value)
        int(it.offsetSec)
        enum(it.presence)
        text(it.soundProfile)
    }
    list(value.weekdays) { int(it.value) }
    optional(value.oneShotDate, ::date)
    bool(value.enabled)
    enum(value.unknownPolicy)
    int(value.snoozeSec)
    optional(value.privateLabel, ::text)
    long(value.movedRevision)
}

internal fun FieldReader.spec(version: Int) = AlarmSpec(
    alarmId = AlarmId(text()),
    revision = long(),
    writerId = deviceId(),
    zoneId = ZoneId.of(text()),
    localTime = LocalTime.ofSecondOfDay(int().toLong()),
    targets = list { AlarmTarget(deviceId(), int(), enum(), text()) },
    weekdays = list { DayOfWeek.of(int()) }.toSet(),
    oneShotDate = optional(::date),
    enabled = bool(),
    unknownPolicy = enum(),
    snoozeSec = int(),
    privateLabel = optional(::text),
    movedRevision = if (version >= MOVED_DATES) long() else 0,
)

private fun FieldWriter.targetPlan(value: TargetPlan) {
    text(value.deviceId.value)
    int(value.offsetSec)
    enum(value.presenceRule)
    enum(value.unknownPolicy)
    text(value.soundProfile)
    long(value.triggerUtcMs)
    enum(value.armState)
}

private fun FieldReader.targetPlan() = TargetPlan(deviceId(), int(), enum(), enum(), text(), long(), enum())
