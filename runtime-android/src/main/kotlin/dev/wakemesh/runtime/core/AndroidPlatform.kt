package dev.wakemesh.runtime.core

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.SystemClock
import android.os.UserManager
import android.provider.Settings
import dev.wakemesh.domain.model.Effect
import dev.wakemesh.domain.model.Notice
import dev.wakemesh.domain.model.TimeSample
import dev.wakemesh.runtime.R
import dev.wakemesh.runtime.scheduling.NoticeSink

/** Reads clocks, permissions and power. Nothing is cached except the boot number. */
internal class AndroidPlatform(private val context: Context) {
    private val alarms = checkNotNull(context.getSystemService(AlarmManager::class.java))
    private val notifications = checkNotNull(context.getSystemService(NotificationManager::class.java))
    private val users = checkNotNull(context.getSystemService(UserManager::class.java))
    private val bootId = "boot-${Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, 0)}"

    fun now() = TimeSample(System.currentTimeMillis(), SystemClock.elapsedRealtime(), bootId)

    fun isUnlocked(): Boolean = users.isUserUnlocked

    fun facts(): PlatformFacts {
        // A null receiver only reads the sticky broadcast.
        val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        return PlatformFacts(
            exactAlarms = alarms.canScheduleExactAlarms(),
            notifications = notifications.areNotificationsEnabled(),
            fullScreen = Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE || notifications.canUseFullScreenIntent(),
            batteryPercent = battery?.let(::percent),
            externalPower = battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1)?.takeIf { it >= 0 }?.let { it != 0 },
        )
    }

    private fun percent(battery: Intent): Int? {
        val level = battery.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = battery.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        return if (level < 0 || scale <= 0) null else level * 100 / scale
    }
}

/**
 * Problems of an alarm as notifications without names or times. One notification per kind: a repeated
 * effect replaces it silently.
 */
internal class NoticeNotifier(private val context: Context) : NoticeSink {
    override suspend fun post(notice: Effect.Notify) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val name = context.getString(R.string.runtime_notice_channel)
        manager.createNotificationChannel(NotificationChannel(CHANNEL_ID, name, NotificationManager.IMPORTANCE_HIGH))
        val text = context.getString(textOf(notice.notice))
        val open = context.packageManager.getLaunchIntentForPackage(context.packageName)?.let {
            PendingIntent.getActivity(context, 0, it, PendingIntent.FLAG_IMMUTABLE)
        }
        val notification = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.runtime_ic_alarm)
            .setContentTitle(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
            .setAutoCancel(true)
            .build()
        manager.notify(notice.notice.name, NOTIFICATION_ID, notification)
    }

    private fun textOf(notice: Notice): Int = when (notice) {
        Notice.MISSED -> R.string.runtime_notice_missed
        Notice.TIMED_OUT -> R.string.runtime_notice_timed_out
        Notice.ARM_FAILED -> R.string.runtime_notice_arm_failed
        Notice.AUDIO_FAILED -> R.string.runtime_notice_audio_failed
        Notice.TZDATA_MISMATCH -> R.string.runtime_notice_tzdata
    }

    private companion object {
        const val CHANNEL_ID = "notice"
        const val NOTIFICATION_ID = 1_002
    }
}
