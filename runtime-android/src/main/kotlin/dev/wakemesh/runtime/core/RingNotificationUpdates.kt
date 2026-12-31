package dev.wakemesh.runtime.core

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged

/** One UI takes the small ring notification off an unlocked screen after about 5 s, and Stop goes with it. */
internal const val SHOW_AGAIN_MS = 8_000L

/**
 * Shows the ring notification as long as something rings, even without a sound: when the service is
 * refused, its buttons and full-screen intent are the only way to notice the ring. [hide] is repeated
 * after the end of the sound, because the service keeps its notification while it lives.
 *
 * @param mayVanish true while the user sees neither the ring screen nor the lock screen: then it is shown again.
 */
internal suspend fun followRing(
    token: Flow<String?>,
    hasSound: Flow<Boolean>,
    mayVanish: () -> Boolean,
    show: () -> Unit,
    hide: () -> Unit,
) = combine(token, hasSound, ::Pair).distinctUntilChanged().collectLatest { (current, _) ->
    if (current == null) return@collectLatest hide()
    show()
    while (true) {
        delay(SHOW_AGAIN_MS)
        if (mayVanish()) show()
    }
}
