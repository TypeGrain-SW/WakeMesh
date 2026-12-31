package dev.wakemesh.runtime.security

import dev.wakemesh.domain.model.Authority
import dev.wakemesh.domain.model.Input
import dev.wakemesh.domain.model.MessageId
import dev.wakemesh.domain.model.Origin
import dev.wakemesh.domain.model.PresenceSource
import dev.wakemesh.domain.model.Reply
import dev.wakemesh.domain.model.ResultCode
import dev.wakemesh.domain.model.State
import dev.wakemesh.domain.publicapi.PublicAction
import dev.wakemesh.domain.publicapi.PublicActionResult

/**
 * ACL of local commands (RFC 13) and the only place that creates [Authority.AUTHORIZED].
 *
 * The gate decides by session and policy, the Engine by household, authorship and phase. The Engine accepts any
 * action on a ringing occurrence, so Protected and Strict exist only here: Core must never build a local
 * [Input] in another way. Call [admit] in the serial Core handler, in the same step as `Engine.reduce`.
 */
class LocalCommandGate(private val sessions: SessionManager, private val ringTokens: RingTokens) {
    /** [state] and [policy] come from Core storage, [messageId] is a new random ID made by Core. */
    fun admit(
        caller: Caller,
        sessionId: String?,
        command: LocalCommand,
        state: State,
        policy: AlarmActionPolicy,
        messageId: MessageId,
    ): Admission {
        val session = sessions.session(caller, sessionId)
        if (command is LocalCommand.CurrentRing) return admitRing(command, session, state, policy, messageId)
        refuse(command, session, isOwner = state.self == state.household.ownerId)?.let { return Admission.Denied(it) }
        val origin = Origin.Local(Authority.AUTHORIZED, messageId)
        return when (command) {
            is LocalCommand.Perform -> Admission.Allowed
            is LocalCommand.StopOccurrence -> Admission.Submit(Input.LocalStop(origin, command.occurrenceId))
            is LocalCommand.SnoozeOccurrence ->
                Admission.Submit(Input.LocalSnooze(origin, command.occurrenceId, command.durationSec))
            is LocalCommand.UpsertAlarm -> Admission.Submit(Input.UpsertAlarm(origin, command.spec))
            is LocalCommand.DeleteAlarm ->
                Admission.Submit(Input.DeleteAlarm(origin, command.alarmId, command.revision))
            is LocalCommand.SkipOccurrence ->
                Admission.Submit(Input.SkipOccurrence(origin, command.occurrenceId, command.revision, command.skip))
            is LocalCommand.SetManualPresence ->
                Admission.Submit(Input.PresenceUpdate(origin, command.seq, PresenceSource.MANUAL, command.report))
        }
    }

    private fun admitRing(
        command: LocalCommand.CurrentRing,
        session: AccessSession?,
        state: State,
        policy: AlarmActionPolicy,
        messageId: MessageId,
    ): Admission {
        val id = ringTokens.resolve(command.token, state) ?: return Admission.Denied(DenyReason.STALE_RING)
        if (session == null && command.action !in policy.publicActions) return Admission.Denied(DenyReason.AUTH_REQUIRED)
        // PUBLIC even with a session: the Engine then accepts the action only while this occurrence rings.
        val origin = Origin.Local(Authority.PUBLIC, messageId)
        return Admission.Submit(
            when (command.action) {
                PublicAction.STOP -> Input.LocalStop(origin, id)
                PublicAction.SNOOZE -> Input.LocalSnooze(origin, id)
            },
        )
    }

    private fun refuse(command: LocalCommand, session: AccessSession?, isOwner: Boolean): DenyReason? {
        val needed = roleFor(command, isOwner)
        val fresh = command is LocalCommand.Perform && command.operation.fresh
        return when {
            session == null -> DenyReason.AUTH_REQUIRED
            session.role < needed -> DenyReason.ADMIN_REQUIRED
            fresh && !sessions.isFresh(session) -> DenyReason.FRESH_AUTH_REQUIRED
            else -> null
        }
    }

    private fun roleFor(command: LocalCommand, isOwner: Boolean): Role = when (command) {
        is LocalCommand.CurrentRing -> Role.PUBLIC
        is LocalCommand.StopOccurrence, is LocalCommand.SnoozeOccurrence -> Role.USER
        is LocalCommand.UpsertAlarm, is LocalCommand.DeleteAlarm,
        is LocalCommand.SkipOccurrence, is LocalCommand.SetManualPresence,
        -> scheduleRole(isOwner)
        is LocalCommand.Perform -> command.operation.role
    }
}

/**
 * The shared schedule is edited on the owner's phone. On a station only ADMIN may edit, within the
 * authorship rules of the Engine.
 */
internal fun scheduleRole(isOwner: Boolean): Role = if (isOwner) Role.USER else Role.ADMIN

/** What a locked screen may learn about a refusal. */
fun DenyReason.toPublicResult(): PublicActionResult = when (this) {
    DenyReason.STALE_RING -> PublicActionResult.STALE
    DenyReason.AUTH_REQUIRED, DenyReason.ADMIN_REQUIRED, DenyReason.FRESH_AUTH_REQUIRED ->
        PublicActionResult.AUTH_REQUIRED
}

/** [allConfirmed] is false when a peer has not acknowledged the action in time (RFC 9, R4). */
fun Reply.toPublicResult(allConfirmed: Boolean): PublicActionResult {
    val result = if (code == ResultCode.DUPLICATE) original ?: ResultCode.FAILED else code
    return when (result) {
        ResultCode.APPLIED ->
            if (allConfirmed) PublicActionResult.APPLIED else PublicActionResult.APPLIED_PARTIAL_DELIVERY
        ResultCode.STALE -> PublicActionResult.STALE
        ResultCode.DUPLICATE, ResultCode.REJECTED, ResultCode.FAILED -> PublicActionResult.FAILED
    }
}
