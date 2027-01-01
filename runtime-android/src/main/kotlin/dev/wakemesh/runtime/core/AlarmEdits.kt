package dev.wakemesh.runtime.core

import dev.wakemesh.domain.model.AlarmId
import dev.wakemesh.domain.model.AlarmSpec
import dev.wakemesh.domain.model.AlarmTarget
import dev.wakemesh.domain.model.DeviceId
import dev.wakemesh.domain.model.OccurrenceId
import dev.wakemesh.domain.model.PresenceReport
import dev.wakemesh.domain.model.PresenceRule
import dev.wakemesh.domain.model.PresenceStatus
import dev.wakemesh.domain.model.Reason
import dev.wakemesh.domain.model.Reply
import dev.wakemesh.domain.model.ResultCode
import dev.wakemesh.domain.model.State
import dev.wakemesh.domain.model.UnknownPolicy
import dev.wakemesh.runtime.security.LocalCommand
import java.time.DateTimeException
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

/** Request of the private UI. Revisions, IDs and authorship are filled in by the core. */
sealed interface AlarmEdit {
    data class Save(
        val alarmId: String?,
        val baseRevision: Long,
        val enabled: Boolean,
        val time: LocalTime,
        /** Null keeps the zone of the alarm, or takes the one of the station for a new alarm. */
        val zone: ZoneId?,
        val weekdays: Set<DayOfWeek>,
        val oneShotDate: LocalDate?,
        val offsetsSec: Map<String, Int>,
        val snoozeSec: Int,
        val label: String,
        /** Targets that stay silent while the owner is away. */
        val homeOnly: Set<String> = emptySet(),
    ) : AlarmEdit

    data class Remove(val alarmId: String, val baseRevision: Long) : AlarmEdit

    data class Skip(val alarmId: String, val date: LocalDate, val skip: Boolean) : AlarmEdit

    /** The owner is away until the start of [returnDate], or is at home when it is null. */
    data class Away(val returnDate: LocalDate?) : AlarmEdit
}

internal sealed interface PreparedEdit {
    data class Ready(val command: LocalCommand) : PreparedEdit

    data class Refused(val result: EditResult) : PreparedEdit
}

/** Turns requests into commands for the gate, and engine replies into answers for the user. */
internal object AlarmEdits {
    const val MAX_LABEL = 80

    /** Until the end of the next year, as far as the calendar of the application goes. */
    private const val MAX_AWAY_DAYS = 731L

    fun prepare(edit: AlarmEdit, state: State, zone: ZoneId, nowUtcMs: Long, newId: () -> String): PreparedEdit = try {
        when (edit) {
            is AlarmEdit.Save -> save(edit, state, zone, newId)
            is AlarmEdit.Remove -> withRecord(edit.alarmId, state) { latest ->
                if (latest != edit.baseRevision) null else LocalCommand.DeleteAlarm(AlarmId(edit.alarmId), latest + 1)
            }
            is AlarmEdit.Skip -> withRecord(edit.alarmId, state) { latest ->
                LocalCommand.SkipOccurrence(OccurrenceId(AlarmId(edit.alarmId), edit.date), latest + 1, edit.skip)
            }
            is AlarmEdit.Away -> away(edit.returnDate, state, zone, nowUtcMs)
        }
    } catch (_: IllegalArgumentException) {
        // The domain types check ranges themselves.
        PreparedEdit.Refused(EditResult.INVALID)
    } catch (_: DateTimeException) {
        PreparedEdit.Refused(EditResult.INVALID)
    }

    fun result(command: LocalCommand, reply: Reply): EditResult = when (reply.code) {
        ResultCode.APPLIED -> EditResult.SAVED
        ResultCode.STALE -> EditResult.CONFLICT
        ResultCode.REJECTED -> refusal(command, reply.reason)
        ResultCode.DUPLICATE, ResultCode.FAILED -> EditResult.FAILED
    }

    private fun refusal(command: LocalCommand, reason: Reason?): EditResult = when (reason) {
        Reason.SKIP_LIMIT -> EditResult.SKIP_LIMIT
        Reason.REVISION_CONFLICT, Reason.UNKNOWN_PLAN -> EditResult.CONFLICT
        Reason.INVALID_STATE -> if (command is LocalCommand.SkipOccurrence) EditResult.IN_PAST else EditResult.CONFLICT
        Reason.INVALID_PLAN -> if (command is LocalCommand.UpsertAlarm) withoutDates(command.spec) else EditResult.INVALID
        else -> EditResult.FAILED
    }

    /** The engine refuses a plan without future dates. */
    private fun withoutDates(spec: AlarmSpec): EditResult =
        if (spec.oneShotDate == null) EditResult.INVALID else EditResult.IN_PAST

    /**
     * The alarms of the day of the return ring again, also those of another zone than the one of the phone. Without a date the new word ends at once: after that nothing is
     * known about the owner, and then the alarms ring.
     */
    private fun away(returnDate: LocalDate?, state: State, zone: ZoneId, nowUtcMs: Long): PreparedEdit {
        val seq = state.presence.manualSeq + 1
        if (returnDate == null) {
            // WM/1 has no report without a duration.
            val atHome = PresenceReport(PresenceStatus.HOME_CONFIRMED, nowUtcMs, nowUtcMs + 1)
            return PreparedEdit.Ready(LocalCommand.SetManualPresence(seq, atHome))
        }
        val today = Instant.ofEpochMilli(nowUtcMs).atZone(zone).toLocalDate()
        if (returnDate <= today) return PreparedEdit.Refused(EditResult.IN_PAST)
        if (returnDate > today.plusDays(MAX_AWAY_DAYS)) return PreparedEdit.Refused(EditResult.INVALID)
        val zones = state.alarms.values.mapNotNull { it.spec?.zoneId } + zone
        val until = zones.minOf { returnDate.atStartOfDay(it).toInstant().toEpochMilli() }
        // Where the alarm rings that day has begun.
        if (until <= nowUtcMs) return PreparedEdit.Refused(EditResult.IN_PAST)
        return PreparedEdit.Ready(LocalCommand.SetManualPresence(seq, PresenceReport(PresenceStatus.AWAY_CONFIRMED, nowUtcMs, until)))
    }

    private fun save(edit: AlarmEdit.Save, state: State, zone: ZoneId, newId: () -> String): PreparedEdit {
        val label = edit.label.trim()
        if (label.length > MAX_LABEL) return PreparedEdit.Refused(EditResult.INVALID)
        val existing = edit.alarmId?.let { state.alarms[AlarmId(it)] }
        if (edit.alarmId != null && (existing?.spec == null || existing.latestRevision != edit.baseRevision)) {
            return PreparedEdit.Refused(EditResult.CONFLICT)
        }
        if (!edit.offsetsSec.keys.containsAll(edit.homeOnly)) return PreparedEdit.Refused(EditResult.INVALID)
        val known = existing?.spec
        val targets = edit.offsetsSec.map { (id, offset) ->
            val device = DeviceId(id)
            if (device !in state.household.members) return PreparedEdit.Refused(EditResult.INVALID)
            // Sounds are not editable yet, so an edit must not reset them.
            val target = known?.target(device)?.copy(offsetSec = offset) ?: AlarmTarget(device, offset)
            target.copy(presence = presenceRule(id in edit.homeOnly, target.presence))
        }
        val spec = AlarmSpec(
            alarmId = AlarmId(edit.alarmId ?: newId()),
            revision = (existing?.latestRevision ?: 0) + 1,
            writerId = state.self,
            zoneId = edit.zone ?: known?.zoneId ?: zone,
            localTime = edit.time,
            targets = targets,
            weekdays = edit.weekdays,
            oneShotDate = edit.oneShotDate,
            enabled = edit.enabled,
            unknownPolicy = known?.unknownPolicy ?: UnknownPolicy.RING,
            snoozeSec = edit.snoozeSec,
            privateLabel = label.ifEmpty { null },
        )
        return PreparedEdit.Ready(LocalCommand.UpsertAlarm(spec))
    }

    /** AWAY_ONLY cannot be chosen yet, so an edit must not reset it. */
    private fun presenceRule(isHomeOnly: Boolean, known: PresenceRule): PresenceRule = when {
        isHomeOnly -> PresenceRule.HOME_ONLY
        known == PresenceRule.HOME_ONLY -> PresenceRule.ALWAYS
        else -> known
    }

    /** A null command means that the edited revision is outdated. */
    private fun withRecord(alarmId: String, state: State, command: (Long) -> LocalCommand?): PreparedEdit {
        val record = state.alarms[AlarmId(alarmId)]?.takeIf { !it.deleted }
        val ready = record?.let { command(it.latestRevision) } ?: return PreparedEdit.Refused(EditResult.CONFLICT)
        return PreparedEdit.Ready(ready)
    }
}
