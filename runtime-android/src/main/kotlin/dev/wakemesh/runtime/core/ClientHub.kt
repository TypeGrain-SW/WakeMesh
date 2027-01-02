package dev.wakemesh.runtime.core

import dev.wakemesh.domain.model.DeviceId
import dev.wakemesh.domain.publicapi.PublicAction
import dev.wakemesh.domain.publicapi.PublicActionResult
import dev.wakemesh.runtime.pairing.PairingManager
import dev.wakemesh.runtime.pairing.PairingState
import dev.wakemesh.runtime.security.AuthFinish
import dev.wakemesh.runtime.security.AuthMethod
import dev.wakemesh.runtime.security.AuthStart
import dev.wakemesh.runtime.security.Caller
import dev.wakemesh.runtime.security.EndReason
import dev.wakemesh.runtime.security.MonotonicClock
import dev.wakemesh.runtime.security.Operation
import dev.wakemesh.runtime.security.Role
import dev.wakemesh.runtime.security.SessionEnded
import dev.wakemesh.runtime.security.SessionManager
import dev.wakemesh.runtime.security.TokenSource
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Receives private data. The calls must not block. */
interface PrivateEvents {
    fun onSchedule(sessionId: String, view: PrivateView)

    /** Only for the session that has started the pairing. */
    fun onPairing(sessionId: String, state: PairingState)

    fun onSessionEnded(reason: EndReason)
}

/** How late a view may learn that only the time has changed it. */
private const val VIEW_TICK_MS = 5_000L

/** A foreign UID, or a UID that differs from the one that opened the channel. */
class ForeignCallerException : SecurityException("The caller does not belong to this application")

/**
 * Local clients of the core without Binder types. [uid] arguments must come from
 * `Binder.getCallingUid()` of the same call.
 */
class ClientHub(
    ownUid: Int,
    private val clock: MonotonicClock,
    tokens: TokenSource,
    private val scope: CoroutineScope,
    private val parts: CoreParts,
    createPairing: (NodeCore) -> PairingManager,
) {
    private val privateClients = ConcurrentHashMap<Caller, PrivateClient>()
    private val sessions = SessionManager(ownUid, clock, tokens, ::onEnded)
    private val idleTimer = AtomicReference<Job?>(null)

    /** Every way into the engine for local commands starts from a client of this hub. */
    val core = NodeCore(parts, scope, sessions, tokens)
    private val pairing = PairingAccess(core, sessions, scope) { createPairing(core) }

    /** It only listens: [PublicClient.recheck] is what opens the node for a screen. */
    fun openPublic(uid: Int, onState: (PublicSnapshot) -> Unit): PublicClient {
        val caller = sessions.connect(uid) ?: throw ForeignCallerException()
        return PublicClient(caller, scope.launch { core.publicState.filterNotNull().collect { onState(it) } })
    }

    fun openPrivate(uid: Int, events: PrivateEvents): PrivateClient {
        val caller = sessions.connect(uid) ?: throw ForeignCallerException()
        return PrivateClient(caller, events).also { privateClients[caller] = it }
    }

    fun onScreenOff() = sessions.onScreenOff()

    private fun onEnded(ended: SessionEnded) {
        pairing.onEnded(ended.caller)
        privateClients[ended.caller]?.onEnded(ended.reason)
    }

    /** One timer for all clients: it ends idle sessions even when nobody calls the core. */
    private fun restartIdleTimer() {
        val next = scope.launch {
            while (true) {
                val deadline = sessions.expireIdle() ?: break
                delay((deadline - clock.nowMs()).coerceAtLeast(1))
            }
        }
        idleTimer.getAndSet(next)?.cancel()
    }

    inner class PublicClient internal constructor(private val caller: Caller, private val updates: Job) {
        suspend fun act(uid: Int, token: String, action: PublicAction): PublicActionResult {
            verify(caller, uid)
            return core.act(caller, token, action)
        }

        fun recheck(uid: Int) {
            verify(caller, uid)
            scope.launch { core.refresh() }
        }

        fun close() {
            updates.cancel()
            sessions.disconnect(caller)
        }
    }

    inner class PrivateClient internal constructor(private val caller: Caller, private val events: PrivateEvents) {
        private val subscription = AtomicReference<Job?>(null)

        /** @param manages for a session that may change the group */
        fun beginAuth(uid: Int, manages: Boolean = false): String? {
            verify(caller, uid)
            val started = sessions.beginAuth(caller, if (manages) Role.ADMIN else Role.USER) as? AuthStart.Started
            restartIdleTimer()
            return started?.requestId
        }

        /** Returns the ID of the new session. */
        fun finishAuth(uid: Int, requestId: String, method: AuthMethod): String? {
            verify(caller, uid)
            val granted = sessions.finishAuth(caller, requestId, method) as? AuthFinish.Granted ?: return null
            restartIdleTimer()
            subscribe(granted.session.id)
            return granted.session.id
        }

        fun cancelAuth(uid: Int, requestId: String) {
            verify(caller, uid)
            sessions.cancelAuth(caller, requestId)
        }

        fun touch(uid: Int, sessionId: String) {
            verify(caller, uid)
            if (sessions.touch(caller, sessionId)) restartIdleTimer()
        }

        fun lock(uid: Int) {
            verify(caller, uid)
            sessions.lock(caller)
        }

        fun hidden(uid: Int) {
            verify(caller, uid)
            sessions.onPrivateUiHidden(caller)
        }

        suspend fun edit(uid: Int, sessionId: String, edit: AlarmEdit): EditResult {
            verify(caller, uid)
            return core.edit(caller, sessionId, edit)
        }

        suspend fun dismissRemoval(uid: Int, sessionId: String): EditResult {
            verify(caller, uid)
            return core.dismissRemoval(caller, sessionId)
        }

        /** See [PairingAccess.run]. */
        suspend fun pair(uid: Int, sessionId: String, command: PairingCommand): Boolean {
            verify(caller, uid)
            return pairing.run(caller, sessionId, command) { events.onPairing(sessionId, it) }
        }

        /** Takes a station out of the group. Needs the same fresh confirmation as a pairing. */
        suspend fun removeDevice(uid: Int, sessionId: String, deviceId: String): GroupResult {
            verify(caller, uid)
            return core.removeMember(caller, sessionId, deviceId)
        }

        /** No longer waits for a removed station. The same confirmation. */
        suspend fun forgetDevice(uid: Int, sessionId: String, deviceId: String): GroupResult {
            verify(caller, uid)
            return core.forgetRemoved(caller, sessionId, deviceId)
        }

        /** Replaces the signing key of this phone. The same confirmation. */
        suspend fun replaceKey(uid: Int, sessionId: String): GroupResult {
            verify(caller, uid)
            return core.replaceSignKey(caller, sessionId)
        }

        /** Lets the devices of this phone meet at the relay, or ends that. The same confirmation. */
        suspend fun useCloud(uid: Int, sessionId: String, isOn: Boolean): GroupResult {
            verify(caller, uid)
            return core.useCloud(caller, sessionId, isOn)
        }

        /** The person has read the address of a device on its screen. Needs the same confirmation as a pairing. */
        suspend fun connectDevice(uid: Int, sessionId: String, deviceId: String, address: String): ConnectResult {
            verify(caller, uid)
            if (!core.permits(caller, sessionId, Operation.MANAGE_MEMBERS)) return ConnectResult.REFUSED
            return parts.transport.connectTo(DeviceId(deviceId), address)
        }

        /** The diary of this device (RFC 19), only for a session that manages. Null when it is refused or unreadable. */
        suspend fun readDiary(uid: Int, sessionId: String): ByteArray? {
            verify(caller, uid)
            if (!core.permits(caller, sessionId, Operation.VIEW_DIAGNOSTICS)) return null
            return try {
                withContext(Dispatchers.IO) { parts.diary.read() }
            } catch (e: IOException) {
                parts.log("The diary cannot be read: ${e.javaClass.simpleName}")
                null
            }
        }

        fun close() {
            sessions.disconnect(caller)
            subscription.getAndSet(null)?.cancel()
            privateClients.remove(caller)
        }

        internal fun onEnded(reason: EndReason) {
            subscription.getAndSet(null)?.cancel()
            events.onSessionEnded(reason)
        }

        private fun subscribe(sessionId: String) {
            val updates = scope.launch {
                var shown: PrivateView? = null
                core.view.filterNotNull().collectLatest {
                    while (true) {
                        // The session may have ended while this job was waiting for a thread.
                        val session = sessions.session(caller, sessionId) ?: return@collectLatest
                        val view = PrivateViewBuilder.build(it, parts.zone(), parts.now().utcMs, session.role, parts.transport::addressOf)
                        if (view != shown) events.onSchedule(sessionId, view)
                        shown = view
                        // The time alone ends a ring of another device: nothing changes in the core then.
                        delay(VIEW_TICK_MS)
                    }
                }
            }
            subscription.getAndSet(updates)?.cancel()
            // The end may have come between the grant and this subscription.
            if (sessions.session(caller, sessionId) == null) updates.cancel()
        }
    }

    private fun verify(caller: Caller, uid: Int) {
        if (caller.uid != uid) throw ForeignCallerException()
    }
}
