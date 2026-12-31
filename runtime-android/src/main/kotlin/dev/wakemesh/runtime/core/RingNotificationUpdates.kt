package dev.wakemesh.runtime.core

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged

/**
 * Shows the ring notification as long as something rings, even without a sound: when the service is
 * refused, its buttons and full-screen intent are the only way to notice the ring. [hide] is repeated
 * after the end of the sound, because the service keeps its notification while it lives.
 */
internal suspend fun followRing(token: Flow<String?>, hasSound: Flow<Boolean>, show: () -> Unit, hide: () -> Unit) =
    combine(token, hasSound, ::Pair).distinctUntilChanged().collect { (current, _) ->
        if (current == null) hide() else show()
    }
