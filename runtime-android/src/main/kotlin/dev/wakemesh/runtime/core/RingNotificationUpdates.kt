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

    /** Another application is in front on an unlocked device, and the ring screen may not open over it. */
    OTHER_APP,

    /** The same, but the owner lets the ring screen open over other applications. */
    OVER_APP,

    /** The lock screen without the ring screen above it: One UI shows only a small icon there. */
    LOCK_SCREEN,
}

/**
 * Shows the ring notification as long as something rings, even without a sound: when the service is
 * refused, its buttons and full-screen intent are the only way to notice the ring. [hide] is repeated
 * after the end of the sound, because the service keeps its notification while it lives.
 *
 * @param again gets the answer of [reach] every [SHOW_AGAIN_MS], but a screen opens only once in [REOPEN_PAUSE_MS].
 * Until then an application in front gets the notification. Over an application the first screen opens at once,
 * over the lock screen the notification itself does it.
 */
internal suspend fun followRing(
    token: Flow<String?>,
    hasSound: Flow<Boolean>,
    reach: () -> RingReach,
    show: () -> Unit,
    again: (RingReach) -> Unit,
    hide: () -> Unit,
) {
    var ring: String? = null
    // Left until the ring screen may open again. The sound may come and go within one ring.
    var pauseMs = 0L
    combine(token, hasSound, ::Pair).distinctUntilChanged().collectLatest { (current, _) ->
        val isNew = current != ring
        ring = current
        if (current == null) return@collectLatest hide()
        show()
        if (isNew) {
            val isOverApp = reach() == RingReach.OVER_APP
            if (isOverApp) again(RingReach.OVER_APP)
            pauseMs = if (isOverApp) REOPEN_PAUSE_MS else 0
        }
        while (true) {
            delay(SHOW_AGAIN_MS)
            pauseMs -= SHOW_AGAIN_MS
            when (val now = reach()) {
                RingReach.LOCK_SCREEN, RingReach.OVER_APP -> if (pauseMs <= 0) {
                    pauseMs = REOPEN_PAUSE_MS
                    again(now)
                } else if (now == RingReach.OVER_APP) {
                    again(RingReach.OTHER_APP)
                }
                RingReach.OWN_SCREEN, RingReach.LEAVE, RingReach.OTHER_APP -> again(now)
            }
        }
    }
}
