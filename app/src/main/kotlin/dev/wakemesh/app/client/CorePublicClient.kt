package dev.wakemesh.app.client

import dev.wakemesh.domain.publicapi.PublicAction
import dev.wakemesh.domain.publicapi.PublicActionResult
import dev.wakemesh.runtime.core.PublicSnapshot
import dev.wakemesh.runtime.core.ipc.ICore
import dev.wakemesh.runtime.core.ipc.IPublicCallback
import dev.wakemesh.runtime.core.ipc.IPublicChannel
import dev.wakemesh.runtime.core.ipc.PublicStateParcel
import dev.wakemesh.runtime.core.ipc.toSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** One for the UI process. It holds nothing private and works before the first unlock. */
class CorePublicClient(source: CoreSource, private val scope: CoroutineScope) : PublicStationClient {
    private val binder = MutableStateFlow<IPublicChannel?>(null)

    @OptIn(ExperimentalCoroutinesApi::class)
    override val state: StateFlow<PublicSnapshot?> = source.core
        .flatMapLatest { core -> if (core == null) flowOf(null) else snapshots(core) }
        .stateIn(scope, SharingStarted.Eagerly, null)

    override suspend fun stop(token: String) = act(token, PublicAction.STOP)

    override suspend fun snooze(token: String) = act(token, PublicAction.SNOOZE)

    /** Permissions may have changed while the screen was not visible. */
    fun recheck() {
        scope.launch { ipc(Unit) { binder.value?.recheck() ?: Unit } }
    }

    private suspend fun act(token: String, action: PublicAction): PublicActionResult = scope.ipc(PublicActionResult.FAILED) {
        binder.value?.act(token, action.name)?.let(PublicActionResult::valueOf) ?: PublicActionResult.FAILED
    }

    private fun snapshots(core: ICore): Flow<PublicSnapshot?> = callbackFlow {
        // The state of the previous Core is not a fact any more.
        send(null)
        val callback = object : IPublicCallback.Stub() {
            override fun onState(state: PublicStateParcel) {
                trySend(state.toSnapshot())
            }
        }
        binder.value = scope.ipc(null) { core.openPublic(callback) }
        awaitClose { binder.value = null }
    }.conflate()
}
