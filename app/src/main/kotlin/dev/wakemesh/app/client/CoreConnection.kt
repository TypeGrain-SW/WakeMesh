package dev.wakemesh.app.client

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.RemoteException
import android.system.ErrnoException
import android.os.SystemClock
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
 *
 * After the death of Core it binds again by itself. The system would do it too, but it multiplies the
 * pause by four each time, up to hours, and a ring screen without Core cannot stop the alarm.
 */
class CoreConnection(private val context: Context) : CoreSource {
    override val core = MutableStateFlow<ICore?>(null)
    private val main = Handler(Looper.getMainLooper())
    private val pauses = RebindPauses(SystemClock::elapsedRealtime)
    private var isBound = false

    /** Call it on the main thread whenever a screen starts. It does not wait for a planned attempt. */
    fun connect() {
        if (isBound) return
        main.removeCallbacksAndMessages(null)
        isBound = context.bindService(Intent(context, CoreService::class.java), connection, Context.BIND_AUTO_CREATE)
    }

    private fun disconnect() {
        core.value = null
        if (isBound) context.unbindService(connection)
        isBound = false
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            pauses.onConnected()
            core.value = ICore.Stub.asInterface(service)
        }

        /** The core process died. A new binding does not inherit the restart pause of the old one. */
        override fun onServiceDisconnected(name: ComponentName) {
            disconnect()
            main.postDelayed(::connect, pauses.next())
        }

        /** For example after an update of the application. This binding will never work again. */
        override fun onBindingDied(name: ComponentName) {
            disconnect()
            connect()
        }

        override fun onNullBinding(name: ComponentName) = disconnect()
    }
}

/** Pauses before a new binding: they grow while Core dies soon after each start. */
internal class RebindPauses(private val monotonicMs: () -> Long) {
    private var failures = 0
    private var connectedMs: Long? = null

    fun onConnected() {
        connectedMs = monotonicMs()
    }

    fun next(): Long {
        val lived = connectedMs?.let { monotonicMs() - it } ?: 0
        connectedMs = null
        failures = if (lived >= STABLE_MS) 0 else failures + 1
        return (FIRST_MS shl (failures - 1).coerceIn(0, MAX_SHIFT)).coerceAtMost(LONGEST_MS)
    }

    companion object {
        const val FIRST_MS = 500L
        const val LONGEST_MS = 10_000L
        const val STABLE_MS = 60_000L
        private const val MAX_SHIFT = 5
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
    } catch (_: ErrnoException) {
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
