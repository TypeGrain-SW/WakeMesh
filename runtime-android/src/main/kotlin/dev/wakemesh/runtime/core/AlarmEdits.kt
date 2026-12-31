package dev.wakemesh.runtime.core

import dev.wakemesh.domain.calendar.AlarmCalendar
import dev.wakemesh.domain.model.AlarmId
import dev.wakemesh.domain.model.AlarmSpec
import dev.wakemesh.domain.model.AlarmTarget
import dev.wakemesh.domain.model.DeviceId
import dev.wakemesh.domain.model.OccurrenceId
import dev.wakemesh.domain.model.Reason
import dev.wakemesh.domain.model.Reply
import dev.wakemesh.domain.model.ResultCode
import dev.wakemesh.domain.model.State
import dev.wakemesh.domain.model.UnknownPolicy
import dev.wakemesh.runtime.security.LocalCommand
import java.time.DateTimeException
import java.time.DayOfWeek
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
    ) : AlarmEdit

    data class Remove(val alarmId: String, val baseRevision: Long) : AlarmEdit

    data class Skip(val alarmId: String, val date: LocalDate, val skip: Boolean) : AlarmEdit
}

internal sealed interface PreparedEdit {
    data class Ready(val command: LocalCommand) : PreparedEdit

    data class Refused(val result: EditResult) : PreparedEdit
}

/** Turns requests into commands for the gate, and engine replies into answers for the user. */
internal object AlarmEdits {
    const val MAX_LABEL = 80

    fun prepare(edit: AlarmEdit, state: State, zone: ZoneId, newId: () -> String): PreparedEdit = try {
        when (edit) {
            is AlarmEdit.Save -> save(edit, state, zone, newId)
            is AlarmEdit.Remove -> withRecord(edit.alarmId, state) { latest ->
                if (latest != edit.baseRevision) null else LocalCommand.DeleteAlarm(AlarmId(edit.alarmId), latest + 1)
            }
            is AlarmEdit.Skip -> withRecord(edit.alarmId, state) { latest ->
                LocalCommand.SkipOccurrence(OccurrenceId(AlarmId(edit.alarmId), edit.date), latest + 1, edit.skip)
            }
        }
    } catch (_: IllegalArgumentException) {
        // The domain types check ranges themselves.
        PreparedEdit.Refused(EditResult.INVALID)
    } catch (_: DateTimeException) {
        PreparedEdit.Refused(EditResult.INVALID)
    }

    fun result(command: LocalCommand, reply: Reply, nowUtcMs: Long): EditResult = when (reply.code) {
        ResultCode.APPLIED -> EditResult.SAVED
        ResultCode.STALE -> EditResult.CONFLICT
        ResultCode.REJECTED -> refusal(command, reply.reason, nowUtcMs)
        ResultCode.DUPLICATE, ResultCode.FAILED -> EditResult.FAILED
    }

    private fun refusal(command: LocalCommand, reason: Reason?, nowUtcMs: Long): EditResult = when (reason) {
        Reason.SKIP_LIMIT -> EditResult.SKIP_LIMIT
        Reason.REVISION_CONFLICT, Reason.UNKNOWN_PLAN -> EditResult.CONFLICT
        Reason.INVALID_STATE -> if (command is LocalCommand.SkipOccurrence) EditResult.IN_PAST else EditResult.CONFLICT
        Reason.INVALID_PLAN -> if (command is LocalCommand.UpsertAlarm) withoutDates(command.spec, nowUtcMs) else EditResult.INVALID
        else -> EditResult.FAILED
    }

    /** The engine refuses a plan without future dates. A future one-shot is refused only when its date has started. */
    private fun withoutDates(spec: AlarmSpec, nowUtcMs: Long): EditResult {
        val date = spec.oneShotDate ?: return EditResult.INVALID
        return if (AlarmCalendar.baseUtcMs(spec, date) > nowUtcMs) EditResult.ALREADY_RANG else EditResult.IN_PAST
    }

    private fun save(edit: AlarmEdit.Save, state: State, zone: ZoneId, newId: () -> String): PreparedEdit {
        val label = edit.label.trim()
        if (label.length > MAX_LABEL) return PreparedEdit.Refused(EditResult.INVALID)
        val existing = edit.alarmId?.let { state.alarms[AlarmId(it)] }
        if (edit.alarmId != null && (existing?.spec == null || existing.latestRevision != edit.baseRevision)) {
            return PreparedEdit.Refused(EditResult.CONFLICT)
        }
        val known = existing?.spec
        val targets = edit.offsetsSec.map { (id, offset) ->
            val device = DeviceId(id)
            if (device !in state.household.members) return PreparedEdit.Refused(EditResult.INVALID)
            // Presence rules and sounds are not editable yet, so an edit must not reset them.
            known?.target(device)?.copy(offsetSec = offset) ?: AlarmTarget(device, offset)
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

    /** A null command means that the edited revision is outdated. */
    private fun withRecord(alarmId: String, state: State, command: (Long) -> LocalCommand?): PreparedEdit {
        val record = state.alarms[AlarmId(alarmId)]?.takeIf { !it.deleted }
        val ready = record?.let { command(it.latestRevision) } ?: return PreparedEdit.Refused(EditResult.CONFLICT)
        return PreparedEdit.Ready(ready)
    }
}
