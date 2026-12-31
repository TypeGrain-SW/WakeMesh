package dev.wakemesh.runtime.core

import android.app.Notification
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import dev.wakemesh.domain.publicapi.PublicAction
import dev.wakemesh.domain.publicapi.PublicRinging
import dev.wakemesh.runtime.R
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Address of a notification button: an opaque ring token and an action, nothing else. */
internal object RingActionUri {
    private const val PREFIX = "wakemesh://ring/"
    private val TOKEN = Regex("[A-Za-z0-9_-]{1,64}")

    fun of(token: String, action: PublicAction) = "$PREFIX$token/${action.name}"

    fun parse(uri: String?): Pair<String, PublicAction>? {
        val parts = uri?.takeIf { it.startsWith(PREFIX) }?.removePrefix(PREFIX)?.split('/') ?: return null
        val action = PublicAction.entries.find { it.name == parts.getOrNull(1) }
        return if (parts.size == 2 && TOKEN.matches(parts[0]) && action != null) parts[0] to action else null
    }
}

/** Buttons Snooze and Stop. A button of an older ring carries an older token and does nothing. */
internal class RingActions(private val context: Context) {
    fun of(ringing: PublicRinging): List<Notification.Action> =
        listOf(PublicAction.SNOOZE, PublicAction.STOP).filter { it in ringing.allowedActions }.map { action ->
            Notification.Action.Builder(null, title(action, ringing.snoozeSec), operation(ringing.token, action)).build()
        }

    private fun title(action: PublicAction, snoozeSec: Int): String = when (action) {
        PublicAction.STOP -> context.getString(R.string.runtime_ring_stop)
        PublicAction.SNOOZE -> {
            // Rounded up only here, where there is no room for seconds; the ring screen shows them.
            val minutes = (snoozeSec + SECONDS_PER_MINUTE - 1) / SECONDS_PER_MINUTE
            context.resources.getQuantityString(R.plurals.runtime_ring_snooze, minutes, minutes)
        }
    }

    internal fun operation(token: String, action: PublicAction): PendingIntent {
        val intent = Intent(context, RingActionReceiver::class.java)
            .setAction(ACTION)
            .setData(Uri.parse(RingActionUri.of(token, action)))
            .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
        return PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_IMMUTABLE)
    }

    companion object {
        const val ACTION = "dev.wakemesh.runtime.action.RING_ACTION"
        private const val SECONDS_PER_MINUTE = 60
    }
}

/** Not exported. The token is checked by the core in the same step as the action. */
class RingActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != RingActions.ACTION) return
        val (token, action) = RingActionUri.parse(intent.dataString) ?: return
        val process = context.coreProcess() ?: return
        val pending = goAsync()
        val work = process.scope.launch { process.onNotificationAction(token, action) }
        process.scope.launch {
            try {
                withTimeoutOrNull(BROADCAST_LIMIT_MS) { work.join() }
            } finally {
                pending.finish()
            }
        }
    }

    private companion object {
        const val BROADCAST_LIMIT_MS = 8_000L
    }
}
