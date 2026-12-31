package dev.wakemesh.runtime.receiver

import android.content.Context
import android.util.Log
import dev.wakemesh.domain.model.Input
import dev.wakemesh.runtime.audio.AlarmAudioController
import dev.wakemesh.runtime.audio.RingNotificationFactory
import kotlinx.coroutines.CoroutineScope

/**
 * Why the process is running. The system lets an exact alarm start the playback service from the
 * background; a boot broadcast must not do it (Android 15+).
 */
enum class WakeSource(val mayStartService: Boolean) {
    EXACT_ALARM(true),
    PLAYBACK_SERVICE(true),
    BOOT(false),
    SYSTEM(false),
}

/** The single serialized handler of the node. Implementations must not need a running UI. */
interface CoreEntryPoint {
    suspend fun submit(input: Input, source: WakeSource)

    /** Credential-protected storage has become available: merge the locked period, then reconcile. */
    suspend fun onUserUnlocked()
}

/** Implemented by the Application of the core process, so that system components can find the core. */
interface RuntimeHost {
    val core: CoreEntryPoint
    val audio: AlarmAudioController
    val ringNotification: RingNotificationFactory

    /** Lives as long as the process. */
    val scope: CoroutineScope
}

internal fun Context.runtimeHost(): RuntimeHost? {
    val host = applicationContext as? RuntimeHost
    if (host == null) Log.e("WakeMesh", "The application does not provide RuntimeHost")
    return host
}
