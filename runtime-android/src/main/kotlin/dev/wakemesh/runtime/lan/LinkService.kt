package dev.wakemesh.runtime.lan

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log
import dev.wakemesh.runtime.R
import dev.wakemesh.runtime.core.LinkKeeper
import dev.wakemesh.runtime.core.coreProcess
import dev.wakemesh.runtime.pairing.mayUseLocalNetwork

private const val TAG = "WakeMeshLink"

/**
 * Keeps the core process running while this node has peers, so that a Stop reaches it at once (RFC section 12).
 * It owns nothing: the connections live in the process, and the alarms do not need this service.
 */
class LinkService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    /** At once: a stop before it would end the whole process, and with it a ring. The keeper stops only a running one. */
    override fun onCreate() {
        super.onCreate()
        isRunning = enterForeground()
    }

    /** Also with a null intent, when the system starts it again. The core stops it when there are no peers any more. */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Every start asks for it again.
        isRunning = enterForeground()
        if (isRunning) return START_STICKY
        // After a sticky restart this is all. After a start by the keeper the system ends the process all the same.
        // The type needs only permissions of the manifest that are granted at the installation, so this is not expected.
        stopSelf()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        isRunning = false
        super.onDestroy()
    }

    private fun enterForeground(): Boolean = try {
        startForeground(NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        true
    } catch (e: IllegalStateException) {
        // Includes ForegroundServiceStartNotAllowedException.
        Log.w(TAG, "The connection service may not run now: ${e.javaClass.simpleName}")
        false
    } catch (e: SecurityException) {
        Log.e(TAG, "A foreground service permission is missing", e)
        false
    }

    /** Without the names and the number of the devices: it is visible on the lock screen. */
    private fun notification(): Notification {
        val channel = NotificationChannel(CHANNEL_ID, getString(R.string.runtime_link_channel), NotificationManager.IMPORTANCE_LOW)
        channel.setShowBadge(false)
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.runtime_ic_alarm)
            .setContentTitle(getString(R.string.runtime_link_title))
            .setContentText(getString(R.string.runtime_link_text))
            .setStyle(Notification.BigTextStyle().bigText(getString(R.string.runtime_link_text)))
            .setCategory(Notification.CATEGORY_SERVICE)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setShowWhen(false)
            // Never in one group with a ring, see DefaultRingNotification.
            .setGroup(CHANNEL_ID)
            .setContentIntent(coreProcess()?.homeScreen())
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "link"
        const val NOTIFICATION_ID = 1_003

        /** In this process. The system may stop the service at any time. */
        @Volatile
        var isRunning = false
            private set
    }
}

internal enum class LinkStep { START, STOP, NOTHING }

/** Without the permission and the cloud there is no connection to keep. */
internal fun linkStep(hasPeers: Boolean, mayUseNetwork: Boolean, hasCloud: Boolean, isRunning: Boolean): LinkStep {
    val isNeeded = hasPeers && (mayUseNetwork || hasCloud)
    return when {
        isNeeded == isRunning -> LinkStep.NOTHING
        isNeeded -> LinkStep.START
        else -> LinkStep.STOP
    }
}

/** Starts [LinkService] when the system allows it: from a screen, after a boot or an update, at an exact alarm. */
internal class SystemLinkKeeper(private val context: Context) : LinkKeeper {
    private val intent get() = Intent(context, LinkService::class.java)
    private var wasRefused = false

    override fun keep(hasPeers: Boolean, hasCloud: Boolean) {
        when (linkStep(hasPeers, context.mayUseLocalNetwork, hasCloud, LinkService.isRunning)) {
            LinkStep.START -> start()
            LinkStep.STOP -> context.stopService(intent)
            LinkStep.NOTHING -> Unit
        }
    }

    private fun start() {
        wasRefused = try {
            context.startForegroundService(intent)
            false
        } catch (e: IllegalStateException) {
            // Usual in the background. The next screen or alarm tries again.
            if (!wasRefused) Log.i(TAG, "No connection service yet: ${e.javaClass.simpleName}")
            true
        } catch (e: SecurityException) {
            Log.e(TAG, "Service start denied", e)
            true
        }
    }
}
