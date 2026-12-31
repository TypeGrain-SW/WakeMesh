package dev.wakemesh.runtime.security

import dev.wakemesh.domain.model.AlarmId
import dev.wakemesh.domain.model.AlarmSpec
import dev.wakemesh.domain.model.Input
import dev.wakemesh.domain.model.OccurrenceId
import dev.wakemesh.domain.model.PresenceReport
import dev.wakemesh.domain.publicapi.PublicAction

/** Which actions on the current ring need no confirmation (RFC 13). */
enum class AlarmActionPolicy(val publicActions: Set<PublicAction>) {
    NORMAL(setOf(PublicAction.STOP, PublicAction.SNOOZE)),
    PROTECTED(setOf(PublicAction.SNOOZE)),
    STRICT(emptySet()),
}

/** Everything a local client may ask Core to do. A new command must be added to the table in [LocalCommandGate]. */
sealed interface LocalCommand {
    /** The only commands of a locked screen. They name a ring by its opaque token, never by a date. */
    data class CurrentRing(val action: PublicAction, val token: String) : LocalCommand

    data class StopOccurrence(val occurrenceId: OccurrenceId) : LocalCommand

    data class SnoozeOccurrence(val occurrenceId: OccurrenceId, val durationSec: Int? = null) : LocalCommand

    data class UpsertAlarm(val spec: AlarmSpec) : LocalCommand

    data class DeleteAlarm(val alarmId: AlarmId, val revision: Long) : LocalCommand

    data class SkipOccurrence(val occurrenceId: OccurrenceId, val revision: Long, val skip: Boolean) : LocalCommand

    data class SetManualPresence(val seq: Long, val report: PresenceReport) : LocalCommand

    /** Work of Core outside the Engine. */
    data class Perform(val operation: Operation) : LocalCommand
}

enum class Operation(internal val role: Role, internal val fresh: Boolean = false) {
    /** Plans and presence. Alarm names exist only on the author's device: WM/1 does not carry them (ADR-003). */
    VIEW_PRIVATE_STATE(Role.USER),
    EDIT_LOCAL_PREFERENCES(Role.USER),
    VIEW_DIAGNOSTICS(Role.ADMIN),
    MANAGE_MEMBERS(Role.ADMIN, fresh = true),

    /** Alarm action policy, next alarm on the public screen, session settings. */
    CHANGE_PROTECTION(Role.ADMIN, fresh = true),
    SERVICE_MENU(Role.ADMIN, fresh = true),
    EXIT_KIOSK(Role.ADMIN, fresh = true),
}

sealed interface Admission {
    /** Pass [input] to the Engine: it still checks authorship, phase, revision and duplicates. */
    data class Submit(val input: Input) : Admission

    /** Core may execute the [LocalCommand.Perform] operation. */
    data object Allowed : Admission

    /** The Engine must not be called. */
    data class Denied(val reason: DenyReason) : Admission
}

enum class DenyReason {
    /** The ring token belongs to a finished ring or an older round. */
    STALE_RING,
    AUTH_REQUIRED,
    ADMIN_REQUIRED,
    FRESH_AUTH_REQUIRED,
}
