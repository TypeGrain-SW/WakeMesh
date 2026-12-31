package dev.wakemesh.runtime.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.util.Log
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

private const val TAG = "WakeMeshReceiver"

/** Below the 10 s limit of a foreground broadcast. The work itself goes on in the process scope. */
private const val BROADCAST_LIMIT_MS = 8_000L

/** Target of every system timer. Not exported; the data URI holds the timer key. */
class AlarmTriggerReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != SystemEvents.ACTION_TRIGGER) return
        val event = SystemEvents.ofTrigger(intent.dataString)
        if (event == null) Log.w(TAG, "Trigger without a valid key") else handle(context) { it.submit(event.input, event.source) }
    }
}

/** Boot, clock, time zone, update and exact alarm permission. */
class SystemEventReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val event = SystemEvents.ofBroadcast(intent.action) ?: return
        handle(context) { it.submit(event.input, event.source) }
    }
}

/**
 * ACTION_USER_UNLOCKED is never sent to manifest receivers, so the core process registers this one
 * while the storage is locked. BOOT_COMPLETED covers a process that was not running at the unlock.
 */
class UserUnlockedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_USER_UNLOCKED) return
        handle(context) { it.onUserUnlocked() }
    }

    companion object {
        fun register(context: Context): UserUnlockedReceiver = UserUnlockedReceiver().also {
            val filter = IntentFilter(Intent.ACTION_USER_UNLOCKED)
            context.registerReceiver(it, filter, Context.RECEIVER_NOT_EXPORTED)
        }
    }
}

/** Keeps the broadcast, and with it the wake lock, until the core has finished or the limit is reached. */
private fun BroadcastReceiver.handle(context: Context, block: suspend (CoreEntryPoint) -> Unit) {
    val host = context.runtimeHost() ?: return
    val pending = goAsync()
    val work = host.scope.launch { block(host.core) }
    host.scope.launch {
        try {
            withTimeoutOrNull(BROADCAST_LIMIT_MS) { work.join() } ?: Log.w(TAG, "The core is slow; the broadcast is released")
        } finally {
            pending.finish()
        }
    }
}
