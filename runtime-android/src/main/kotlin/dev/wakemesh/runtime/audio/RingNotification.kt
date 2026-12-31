package dev.wakemesh.runtime.audio

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import dev.wakemesh.runtime.R

/** Notification of the playback service. It is visible on the lock screen, so it holds no private data. */
interface RingNotificationFactory {
    val notificationId: Int

    fun create(context: Context): Notification
}

/**
 * Plain CATEGORY_ALARM notification. The player makes the sound, so the channel is silent.
 *
 * @param fullScreen opens the public ring screen; used by the system only when it is allowed.
 * @param actions Stop and Snooze of the current occurrence.
 */
class DefaultRingNotification(
    private val fullScreen: () -> PendingIntent? = { null },
    private val actions: () -> List<Notification.Action> = { emptyList() },
) : RingNotificationFactory {
    override val notificationId = 1_001

    // The application manifest declares USE_FULL_SCREEN_INTENT; without it the system shows a plain notification.
    @SuppressLint("MissingPermission")
    override fun create(context: Context): Notification {
        val channel = NotificationChannel(
            CHANNEL_ID, context.getString(R.string.runtime_ring_channel), NotificationManager.IMPORTANCE_HIGH,
        )
        channel.setSound(null, null)
        channel.lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        context.getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)

        val screen = fullScreen()
        return Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.runtime_ic_alarm)
            .setContentTitle(context.getString(R.string.runtime_ring_title))
            .setCategory(Notification.CATEGORY_ALARM)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(screen)
            .setFullScreenIntent(screen, true)
            // Android 16 at once groups notifications without a group of their own and makes them silent,
            // and the system does not open the full-screen intent of a silent notification.
            .setGroup(GROUP)
            .setActions(*actions().toTypedArray())
            .build()
    }

    private companion object {
        const val CHANNEL_ID = "ring"
        const val GROUP = "ring"
    }
}
