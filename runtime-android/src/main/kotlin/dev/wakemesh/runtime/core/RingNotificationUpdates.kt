package dev.wakemesh.runtime.core

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged

/** One UI takes the small ring notification off an unlocked screen after about 5 s, and Stop goes with it. */
internal const val SHOW_AGAIN_MS = 8_000L

/** Least time between two reopenings of the ring screen, so that a PIN or an emergency number can be entered. */
internal const val REOPEN_PAUSE_MS = 4 * SHOW_AGAIN_MS

/** Where the user can find Stop while something rings. */
internal enum class RingReach {
    /** A screen of this application is in front. */
    OWN_SCREEN,

    /** The display is off, the user is on a call, or the system does not let the ring screen open. */
    LEAVE,

    /** Another application is in front on an unlocked device. */
    OTHER_APP,

    /** The lock screen without the ring screen above it: One UI shows only a small icon there. */
    LOCK_SCREEN,
}

/**
 * Shows the ring notification as long as something rings, even without a sound: when the service is
 * refused, its buttons and full-screen intent are the only way to notice the ring. [hide] is repeated
 * after the end of the sound, because the service keeps its notification while it lives.
 *
 * @param again gets the answer of [reach] every [SHOW_AGAIN_MS], but the lock screen only once in [REOPEN_PAUSE_MS].
 */
internal suspend fun followRing(
    token: Flow<String?>,
    hasSound: Flow<Boolean>,
    reach: () -> RingReach,
    show: () -> Unit,
    again: (RingReach) -> Unit,
    hide: () -> Unit,
) = combine(token, hasSound, ::Pair).distinctUntilChanged().collectLatest { (current, _) ->
    if (current == null) return@collectLatest hide()
    show()
    var pauseMs = 0L
    while (true) {
        delay(SHOW_AGAIN_MS)
        pauseMs -= SHOW_AGAIN_MS
        val now = reach()
        if (now == RingReach.LOCK_SCREEN) {
            if (pauseMs > 0) continue
            pauseMs = REOPEN_PAUSE_MS
        }
        again(now)
    }
}
