package dev.wakemesh.runtime.scheduling

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import dev.wakemesh.runtime.receiver.AlarmTriggerReceiver
import dev.wakemesh.runtime.receiver.SystemEvents

/**
 * [AlarmClockPort] on AlarmManager.
 *
 * @param showIntent opens the application from the system "next alarm" view; it must carry no private data.
 */
class SystemAlarmClock(
    private val context: Context,
    private val showIntent: () -> PendingIntent?,
) : AlarmClockPort {
    private val manager = checkNotNull(context.getSystemService(AlarmManager::class.java))

    override fun canScheduleExactAlarms(): Boolean = manager.canScheduleExactAlarms()

    // AlarmClockScheduler checks the permission first and handles its loss.
    @SuppressLint("MissingPermission")
    override fun set(uri: String, triggerUtcMs: Long) {
        val operation = checkNotNull(operation(uri, PendingIntent.FLAG_UPDATE_CURRENT))
        manager.setAlarmClock(AlarmManager.AlarmClockInfo(triggerUtcMs, showIntent()), operation)
    }

    override fun cancel(uri: String) {
        val operation = operation(uri, PendingIntent.FLAG_NO_CREATE) ?: return
        manager.cancel(operation)
        operation.cancel()
    }

    internal fun operation(uri: String, flag: Int): PendingIntent? {
        val intent = Intent(context, AlarmTriggerReceiver::class.java)
            .setAction(SystemEvents.ACTION_TRIGGER)
            .setData(Uri.parse(uri))
            .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
        return PendingIntent.getBroadcast(context, REQUEST_CODE, intent, flag or PendingIntent.FLAG_IMMUTABLE)
    }

    private companion object {
        /** The same for all timers: the data URI alone is the identity. */
        const val REQUEST_CODE = 0
    }
}
