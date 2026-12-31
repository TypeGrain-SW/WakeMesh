package dev.wakemesh.runtime.audio

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import dev.wakemesh.domain.engine.Limits
import dev.wakemesh.domain.model.Input
import dev.wakemesh.domain.model.ReconcileReason
import dev.wakemesh.runtime.receiver.WakeSource
import dev.wakemesh.runtime.receiver.runtimeHost
import kotlinx.coroutines.launch

/**
 * Foreground shell of [AlarmAudioController], separate from the communication service. It keeps
 * neither a plan nor a queue: when the system restarts it, the core restores the sound.
 */
class AlarmPlaybackService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val host = runtimeHost()
        if (host == null || !enterForeground()) {
            host?.audio?.onServiceLost()
            stopSelf()
            return START_NOT_STICKY
        }
        holdCpu()
        if (!host.audio.onServiceForeground()) {
            host.scope.launch {
                host.core.submit(Input.Reconcile(ReconcileReason.PROCESS_RESTART), WakeSource.PLAYBACK_SERVICE)
                host.audio.stopServiceIfIdle()
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        wakeLock?.takeIf { it.isHeld }?.release()
        wakeLock = null
        runtimeHost()?.audio?.onServiceDestroyed()
        super.onDestroy()
    }

    private fun enterForeground(): Boolean = try {
        val factory = checkNotNull(runtimeHost()).ringNotification
        startForeground(factory.notificationId, factory.create(this), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        true
    } catch (e: IllegalStateException) {
        // Includes ForegroundServiceStartNotAllowedException.
        Log.e(TAG, "The playback service may not start now", e)
        false
    } catch (e: SecurityException) {
        Log.e(TAG, "A foreground service permission is missing", e)
        false
    }

    private fun holdCpu() {
        if (wakeLock != null) return
        val manager = getSystemService(PowerManager::class.java) ?: return
        wakeLock = manager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "wakemesh:ring").apply {
            setReferenceCounted(false)
            // Released in onDestroy; the limit only covers a stuck service.
            acquire(Limits.WINDOW_MS)
        }
    }

    private companion object {
        const val TAG = "WakeMeshPlayback"
    }
}

/** [PlaybackService] through the system. */
class SystemPlaybackService(private val context: Context) : PlaybackService {
    private val intent get() = Intent(context, AlarmPlaybackService::class.java)

    override fun start(): Boolean = try {
        context.startForegroundService(intent) != null
    } catch (e: IllegalStateException) {
        Log.e("WakeMeshPlayback", "Background start refused", e)
        false
    } catch (e: SecurityException) {
        Log.e("WakeMeshPlayback", "Service start denied", e)
        false
    }

    override fun stop() {
        context.stopService(intent)
    }
}
