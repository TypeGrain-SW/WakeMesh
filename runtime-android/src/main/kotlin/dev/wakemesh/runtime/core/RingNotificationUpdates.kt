package dev.wakemesh.runtime.core

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged

/** One UI takes the small ring notification off an unlocked screen after about 5 s, and Stop goes with it. */
internal const val SHOW_AGAIN_MS = 8_000L

/** Where the user can find Stop while something rings. */
internal enum class RingReach {
    /** A screen of this application is in front, the display is off, or the user is on a call: leave it. */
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
 * @param reach is asked every [SHOW_AGAIN_MS]: the notification is shown again, or [reopen] opens the ring screen.
 */
internal suspend fun followRing(
    token: Flow<String?>,
    hasSound: Flow<Boolean>,
    reach: () -> RingReach,
    show: () -> Unit,
    reopen: () -> Unit,
    hide: () -> Unit,
) = combine(token, hasSound, ::Pair).distinctUntilChanged().collectLatest { (current, _) ->
    if (current == null) return@collectLatest hide()
    show()
    while (true) {
        delay(SHOW_AGAIN_MS)
        when (reach()) {
            RingReach.LEAVE -> Unit
            RingReach.OTHER_APP -> show()
            RingReach.LOCK_SCREEN -> reopen()
        }
    }
}
