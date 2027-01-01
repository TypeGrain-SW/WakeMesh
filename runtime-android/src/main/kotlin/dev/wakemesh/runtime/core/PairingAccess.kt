package dev.wakemesh.runtime.core

import dev.wakemesh.channel.pairing.PairingInvitation
import dev.wakemesh.protocol.DeviceRole
import dev.wakemesh.protocol.MemberRight
import dev.wakemesh.runtime.pairing.PairingManager
import dev.wakemesh.runtime.pairing.PairingState
import dev.wakemesh.runtime.security.Caller
import dev.wakemesh.runtime.security.Operation
import dev.wakemesh.runtime.security.SessionManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/** Connecting and the first answers, before the comparison is on the screen. */
private const val SETUP_MS = 15_000L

sealed interface PairingCommand {
    data class Invite(val withCode: Boolean) : PairingCommand

    data class JoinByCode(val code: String, val role: DeviceRole, val rights: Set<MemberRight>) : PairingCommand {
        override fun toString(): String = "JoinByCode"
    }

    data class JoinByAddress(
        val address: String,
        val port: Int,
        val role: DeviceRole,
        val rights: Set<MemberRight>,
    ) : PairingCommand

    data object Confirm : PairingCommand

    /** Says no after the comparison. */
    data object Decline : PairingCommand

    data object Cancel : PairingCommand
}

/**
 * Pairing for private screens. It belongs to the session that has started it: only this session sees and
 * confirms it, and it ends with the session.
 */
internal class PairingAccess(
    private val core: NodeCore,
    private val sessions: SessionManager,
    private val scope: CoroutineScope,
    createManager: () -> PairingManager,
) {
    private class Holder(val caller: Caller, val sessionId: String, val job: Job)

    private val manager by lazy(createManager)
    private var holder: Holder? = null

    /**
     * @return false when the session may not manage members (any more), its confirmation is too old to last for
     * the whole pairing, or the pairing is not its own.
     */
    suspend fun run(
        caller: Caller,
        sessionId: String,
        command: PairingCommand,
        onState: (PairingState) -> Unit,
    ): Boolean {
        // Saying no gives nothing away, so an old confirmation of the person is enough for it.
        val isNo = command == PairingCommand.Cancel || command == PairingCommand.Decline
        if (!isNo && !core.permits(caller, sessionId, Operation.MANAGE_MEMBERS)) return false
        synchronized(this) {
            // If it ends after this line, onEnded waits for the lock and cancels what is started here.
            val session = sessions.session(caller, sessionId) ?: return false
            // Refused before the start, the screen asks for the person again. Later the other device would lose its peer.
            if (!isNo && !sessions.isFresh(session, command.longestMs())) return false
            when (command) {
                PairingCommand.Confirm -> if (isOwn(sessionId)) manager.confirm() else return false
                PairingCommand.Decline -> if (isOwn(sessionId)) manager.decline() else return false
                PairingCommand.Cancel -> if (isOwn(sessionId)) manager.cancel() else return false
                is PairingCommand.Invite -> start(caller, sessionId, onState) { manager.invite(command.withCode) }
                is PairingCommand.JoinByCode ->
                    start(caller, sessionId, onState) { manager.join(command.code, command.role, command.rights) }
                is PairingCommand.JoinByAddress -> start(caller, sessionId, onState) {
                    manager.join(command.address, command.port, command.role, command.rights)
                }
            }
        }
        return true
    }

    /** How long the confirmation of the person is needed from now on. */
    private fun PairingCommand.longestMs(): Long = when (this) {
        is PairingCommand.Invite -> PairingInvitation.LIFETIME_MS * 2 + SETUP_MS
        is PairingCommand.JoinByCode, is PairingCommand.JoinByAddress -> PairingInvitation.LIFETIME_MS + SETUP_MS
        PairingCommand.Confirm, PairingCommand.Decline, PairingCommand.Cancel -> 0
    }

    private fun isOwn(sessionId: String) = holder?.sessionId == sessionId

    @Synchronized
    fun onEnded(caller: Caller) {
        if (holder?.caller != caller) return
        holder?.job?.cancel()
        holder = null
        manager.cancel()
    }

    private fun start(caller: Caller, sessionId: String, onState: (PairingState) -> Unit, begin: () -> Unit) {
        // The previous session must not see the new pairing.
        holder?.job?.cancel()
        begin()
        val job = scope.launch {
            launch { manager.state.collect { onState(it) } }
            manager.state.collectLatest { if (it.isRunning()) keepOpen(caller, sessionId) }
        }
        holder = Holder(caller, sessionId, job)
    }

    /**
     * The owner works on the other device in the meantime, so a running pairing counts as use of this one.
     * Only while the confirmation of the person is fresh, and a hidden or dark screen still ends the session.
     */
    private suspend fun keepOpen(caller: Caller, sessionId: String) {
        while (sessions.session(caller, sessionId)?.let { sessions.isFresh(it) } == true) {
            val _ = sessions.touch(caller, sessionId)
            delay(SessionManager.IDLE_TIMEOUT_MS / 3)
        }
    }

    private fun PairingState.isRunning(): Boolean = when (this) {
        PairingState.Preparing, is PairingState.Inviting, is PairingState.Comparing -> true
        PairingState.Idle, PairingState.Done, is PairingState.Failed -> false
    }
}
