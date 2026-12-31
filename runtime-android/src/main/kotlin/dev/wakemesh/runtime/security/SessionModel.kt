package dev.wakemesh.runtime.security

/** Access level of a local client (RFC 13). The order of the constants is the order of privileges. */
enum class Role { PUBLIC, USER, ADMIN }

/**
 * One IPC connection. Core creates it in [SessionManager.connect] and keeps it next to the client's binder.
 * [uid] must come from `Binder.getCallingUid()` on every call, never from the client's message.
 */
data class Caller(val uid: Int, val clientId: String)

/** How the system confirmed the person. Only methods with [provesIdentity] open a session. */
enum class AuthMethod(val provesIdentity: Boolean) {
    DEVICE_CREDENTIAL(true),
    BIOMETRIC_STRONG(true),
    BIOMETRIC_WEAK(false),

    /** Succeeds without any check on a trusted or unprotected device. */
    KEYGUARD_DISMISSED(false),
}

/** [id] must accompany every private command, so a screen that kept an old one gains nothing after a new login. */
data class AccessSession(
    val id: String,
    val role: Role,
    val authenticatedMs: Long,
    val lastActivityMs: Long,
)

/** What a client currently has. AUTH_PENDING is a separate state with public access only. */
sealed interface AccessState {
    data object Public : AccessState

    data class AuthPending(val requestId: String, val role: Role, val deadlineMs: Long) : AccessState

    data class Active(val session: AccessSession) : AccessState
}

sealed interface AuthStart {
    data class Started(val requestId: String, val deadlineMs: Long) : AuthStart

    /** The caller is not connected or belongs to another UID. */
    data object UnknownClient : AuthStart
}

sealed interface AuthFinish {
    data class Granted(val session: AccessSession) : AuthFinish

    data class Refused(val reason: AuthRefusal) : AuthFinish
}

enum class AuthRefusal {
    UNKNOWN_CLIENT,

    /** The request was finished, cancelled, replaced or never existed. */
    STALE_REQUEST,
    EXPIRED,
    IDENTITY_NOT_PROVEN,
}

enum class EndReason { IDLE, SCREEN_OFF, UI_HIDDEN, LOCKED, CLIENT_GONE, REAUTHENTICATION }

/** Core must close the private subscriptions of [caller]. */
data class SessionEnded(val caller: Caller, val reason: EndReason)
