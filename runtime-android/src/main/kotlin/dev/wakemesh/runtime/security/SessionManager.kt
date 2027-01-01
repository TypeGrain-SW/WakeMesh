package dev.wakemesh.runtime.security

/**
 * Access sessions of local clients (RFC 13). Everything is kept in memory, so a restart of Core locks every client.
 *
 * Alarm state is deliberately not an input here: ringing can never raise a role.
 * Methods are thread-safe. [onEnded] is called outside the lock on the calling thread.
 */
class SessionManager(
    private val ownUid: Int,
    private val clock: MonotonicClock,
    private val tokens: TokenSource,
    private val onEnded: (SessionEnded) -> Unit = {},
) {
    private val lock = Any()
    private var clients: Map<Caller, AccessState> = emptyMap()

    /** Registers a new IPC client with public access. Returns null for a foreign UID. */
    fun connect(uid: Int): Caller? {
        if (uid != ownUid) return null
        val caller = Caller(uid, tokens.next())
        synchronized(lock) { clients = clients + (caller to AccessState.Public) }
        return caller
    }

    /** Binder death or unbind. */
    fun disconnect(caller: Caller) {
        val ended = synchronized(lock) {
            close(caller, EndReason.CLIENT_GONE).also { clients = clients - caller }
        }
        notify(listOfNotNull(ended))
    }

    /**
     * Starts a system confirmation. An existing session of the client ends first: the private UI is covered by
     * the system dialog, and a cancelled confirmation must leave no access behind.
     */
    fun beginAuth(caller: Caller, role: Role): AuthStart {
        require(role != Role.PUBLIC) { "public access needs no authentication" }
        var ended: SessionEnded? = null
        val start = synchronized(lock) {
            if (caller !in clients) return@synchronized AuthStart.UnknownClient
            ended = close(caller, EndReason.REAUTHENTICATION)
            val pending = AccessState.AuthPending(tokens.next(), role, clock.nowMs() + AUTH_TIMEOUT_MS)
            clients = clients + (caller to pending)
            AuthStart.Started(pending.requestId, pending.deadlineMs)
        }
        notify(listOfNotNull(ended))
        return start
    }

    /** Applies a positive system callback. A request works once, whatever the result is. */
    fun finishAuth(caller: Caller, requestId: String, method: AuthMethod): AuthFinish = synchronized(lock) {
        val state = clients[caller] ?: return AuthFinish.Refused(AuthRefusal.UNKNOWN_CLIENT)
        if (state !is AccessState.AuthPending || state.requestId != requestId) {
            return AuthFinish.Refused(AuthRefusal.STALE_REQUEST)
        }
        clients = clients + (caller to AccessState.Public)
        val now = clock.nowMs()
        when {
            now >= state.deadlineMs -> AuthFinish.Refused(AuthRefusal.EXPIRED)
            !method.provesIdentity -> AuthFinish.Refused(AuthRefusal.IDENTITY_NOT_PROVEN)
            else -> {
                val session = AccessSession(tokens.next(), state.role, authenticatedMs = now, lastActivityMs = now)
                clients = clients + (caller to AccessState.Active(session))
                AuthFinish.Granted(session)
            }
        }
    }

    /** Cancel or error of the system dialog. A late cancel of an old request changes nothing. */
    fun cancelAuth(caller: Caller, requestId: String) = synchronized(lock) {
        val state = clients[caller]
        if (state is AccessState.AuthPending && state.requestId == requestId) {
            clients = clients + (caller to AccessState.Public)
        }
    }

    /** The live session, or null when the ID is wrong, belongs to another client or has expired. */
    fun session(caller: Caller, sessionId: String?): AccessSession? {
        expireIdle()
        val state = synchronized(lock) { clients[caller] }
        return (state as? AccessState.Active)?.session?.takeIf { it.id == sessionId }
    }

    fun state(caller: Caller): AccessState {
        expireIdle()
        return synchronized(lock) { clients[caller] } ?: AccessState.Public
    }

    /** Real user input on a private screen. Background reads must not call it. */
    fun touch(caller: Caller, sessionId: String): Boolean {
        expireIdle()
        return synchronized(lock) {
            val session = (clients[caller] as? AccessState.Active)?.session?.takeIf { it.id == sessionId }
                ?: return@synchronized false
            clients = clients + (caller to AccessState.Active(session.copy(lastActivityMs = clock.nowMs())))
            true
        }
    }

    /**
     * True while the confirmation is recent enough for membership, protection and service actions,
     * and stays so for [forMs] more.
     */
    fun isFresh(session: AccessSession, forMs: Long = 0): Boolean =
        clock.nowMs() - session.authenticatedMs in 0 until FRESH_AUTH_MS - forMs

    /** Ends overdue sessions and requests. Returns the next deadline for a Core timer, or null. */
    fun expireIdle(): Long? {
        val ended = mutableListOf<SessionEnded>()
        val next = synchronized(lock) {
            val now = clock.nowMs()
            clients.forEach { (caller, state) ->
                if (state.deadlineMs()?.let { now >= it } == true) {
                    close(caller, EndReason.IDLE)?.let(ended::add)
                }
            }
            clients.values.mapNotNull { it.deadlineMs() }.minOrNull()
        }
        notify(ended)
        return next
    }

    fun onScreenOff() = closeAll(EndReason.SCREEN_OFF)

    fun lockAll() = closeAll(EndReason.LOCKED)

    /** Explicit Lock. It also drops a pending confirmation. */
    fun lock(caller: Caller) = notify(listOfNotNull(synchronized(lock) { close(caller, EndReason.LOCKED) }))

    /** The private screen left the foreground. A pending system dialog covers it legitimately and stays valid. */
    fun onPrivateUiHidden(caller: Caller) {
        val ended = synchronized(lock) {
            if (clients[caller] is AccessState.Active) close(caller, EndReason.UI_HIDDEN) else null
        }
        notify(listOfNotNull(ended))
    }

    private fun closeAll(reason: EndReason) =
        notify(synchronized(lock) { clients.keys.mapNotNull { close(it, reason) } })

    /** Must be called under the lock. Reports only the end of a real session. */
    private fun close(caller: Caller, reason: EndReason): SessionEnded? {
        val state = clients[caller] ?: return null
        clients = clients + (caller to AccessState.Public)
        return if (state is AccessState.Active) SessionEnded(caller, reason) else null
    }

    private fun notify(ended: List<SessionEnded>) = ended.forEach(onEnded)

    private fun AccessState.deadlineMs(): Long? = when (this) {
        AccessState.Public -> null
        is AccessState.AuthPending -> deadlineMs
        is AccessState.Active -> session.lastActivityMs + IDLE_TIMEOUT_MS
    }

    companion object {
        const val IDLE_TIMEOUT_MS = 30_000L

        /** Enough to type a long password, short enough to make a forgotten dialog useless. */
        const val AUTH_TIMEOUT_MS = 120_000L

        /** Covers one pairing that starts soon: 120 s for the invitation and 120 s for the comparison on both screens. */
        const val FRESH_AUTH_MS = 300_000L
    }
}
