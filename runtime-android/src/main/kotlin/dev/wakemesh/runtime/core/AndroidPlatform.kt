package dev.wakemesh.runtime.core

import android.app.ActivityManager
import android.app.AlarmManager
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.os.UserManager
import android.provider.Settings
import dev.wakemesh.domain.model.Effect
import dev.wakemesh.domain.model.Notice
import dev.wakemesh.domain.model.TimeSample
import dev.wakemesh.runtime.R
import dev.wakemesh.runtime.audio.mutesAlarms
import dev.wakemesh.runtime.scheduling.NoticeSink
import java.io.File
import java.io.IOException

/** Reads clocks, permissions and power. Nothing is cached except the boot number. */
internal class AndroidPlatform(private val context: Context) {
    private val alarms = checkNotNull(context.getSystemService(AlarmManager::class.java))
    private val notifications = checkNotNull(context.getSystemService(NotificationManager::class.java))
    private val users = checkNotNull(context.getSystemService(UserManager::class.java))
    private val power = checkNotNull(context.getSystemService(PowerManager::class.java))
    private val keyguard = checkNotNull(context.getSystemService(KeyguardManager::class.java))
    private val activities = checkNotNull(context.getSystemService(ActivityManager::class.java))
    private val sound = checkNotNull(context.getSystemService(AudioManager::class.java))
    val bootId = "boot-${Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, 0)}"

    fun now() = TimeSample(System.currentTimeMillis(), SystemClock.elapsedRealtime(), bootId)

    fun isUnlocked(): Boolean = users.isUserUnlocked

    fun ringReach(): RingReach {
        // The ring screen stays above the lock screen when the user only turns the display off.
        if (!power.isInteractive) return RingReach.LEAVE
        if (isOwnScreenInFront()) return RingReach.OWN_SCREEN
        // Never over a call, which has a screen of its own.
        val isInCall = sound.mode != AudioManager.MODE_NORMAL
        return when {
            keyguard.isKeyguardLocked -> if (!isInCall && canOpenFullScreen()) RingReach.LOCK_SCREEN else RingReach.LEAVE
            !isInCall && Settings.canDrawOverlays(context) -> RingReach.OVER_APP
            else -> RingReach.OTHER_APP
        }
    }

    private fun canOpenFullScreen(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE || notifications.canUseFullScreenIntent()

    private fun isOwnScreenInFront(): Boolean {
        // The system lists only the processes of this application here.
        val screens = activities.runningAppProcesses.orEmpty().filter { it.processName == context.packageName }
        return screens.any { it.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND }
    }

    fun facts(): PlatformFacts {
        // A null receiver only reads the sticky broadcast.
        val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        return PlatformFacts(
            exactAlarms = alarms.canScheduleExactAlarms(),
            notifications = notifications.areNotificationsEnabled(),
            fullScreen = canOpenFullScreen(),
            overApps = Settings.canDrawOverlays(context),
            audible = !notifications.mutesAlarms(),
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
internal class NoticeNotifier(private val context: Context, private val bootId: String) : NoticeSink, StorageNotice {
    private val shownDamage = File(context.createDeviceProtectedStorageContext().filesDir, "storage-notice")
    private val audioFailure =
        ShownNotice(File(context.createDeviceProtectedStorageContext().filesDir, "audio-notice"), bootId)

    override suspend fun post(notice: Effect.Notify) {
        val show = { show(notice.notice.name, textOf(notice.notice)) }
        if (notice.notice == Notice.AUDIO_FAILED) {
            audioFailure.once(ringOf(notice), show)
        } else {
            val _ = show()
        }
    }

    /** Once per boot: a process that starts again with the same damage must not return a dismissed notice. */
    override fun onStorage(isDamaged: Boolean) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        try {
            if (!isDamaged) {
                manager.cancel(STORAGE_TAG, NOTIFICATION_ID)
                shownDamage.delete()
            } else if (manager.areNotificationsEnabled() && !(shownDamage.exists() && shownDamage.readText() == bootId)) {
                show(STORAGE_TAG, R.string.runtime_notice_storage)
                shownDamage.writeText(bootId)
            }
        } catch (_: IOException) {
            // The disk may be the problem itself. Then the notice may come once more, which is harmless.
        }
    }

    /** Returns false when the user has switched off the notifications or this channel. */
    private fun show(tag: String, textId: Int): Boolean {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        val name = context.getString(R.string.runtime_notice_channel)
        manager.createNotificationChannel(NotificationChannel(CHANNEL_ID, name, NotificationManager.IMPORTANCE_HIGH))
        val text = context.getString(textId)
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
        manager.notify(tag, NOTIFICATION_ID, notification)
        val channel = manager.getNotificationChannel(CHANNEL_ID)
        return manager.areNotificationsEnabled() && channel?.importance != NotificationManager.IMPORTANCE_NONE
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
        const val STORAGE_TAG = "STORAGE_DAMAGED"
    }
}
