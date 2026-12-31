package dev.wakemesh.app.client

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.RemoteException
import dev.wakemesh.runtime.core.CoreService
import dev.wakemesh.runtime.core.ipc.ICore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Where the Binder of Core comes from. Null means that Core is not connected. */
interface CoreSource {
    val core: StateFlow<ICore?>
}

/**
 * The only connection of the UI process to `:core`. It starts with the first screen and stays until
 * the process ends: a client that unbinds and binds again would show a lost Core on every return.
 */
class CoreConnection(private val context: Context) : CoreSource {
    override val core = MutableStateFlow<ICore?>(null)
    private var isBound = false

    /** Call it on the main thread whenever a screen starts. */
    fun connect() {
        if (isBound) return
        isBound = context.bindService(Intent(context, CoreService::class.java), connection, Context.BIND_AUTO_CREATE)
    }

    private fun disconnect() {
        core.value = null
        if (isBound) context.unbindService(connection)
        isBound = false
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            core.value = ICore.Stub.asInterface(service)
        }

        /** The core process died. The system starts it again and calls [onServiceConnected]. */
        override fun onServiceDisconnected(name: ComponentName) {
            core.value = null
        }

        /** For example after an update of the application. This binding will never work again. */
        override fun onBindingDied(name: ComponentName) {
            disconnect()
            connect()
        }

        override fun onNullBinding(name: ComponentName) = disconnect()
    }
}

/**
 * Blocking Binder calls outside the main thread. A caller that is cancelled or times out does not wait
 * for the call, which cannot be interrupted. A dead or refusing Core gives [failure].
 */
internal suspend fun <T> CoroutineScope.ipc(failure: T, call: () -> T): T = async(Dispatchers.IO) {
    try {
        call()
    } catch (_: RemoteException) {
        failure
    } catch (_: SecurityException) {
        failure
    } catch (_: IllegalStateException) {
        failure
    } catch (_: IllegalArgumentException) {
        // An answer of another version of Core.
        failure
    }
}.await()
