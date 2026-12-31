package dev.wakemesh.runtime.audio

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.util.AtomicFile
import java.io.File
import java.io.IOException

/** Volume of the alarm stream. It does not depend on the silent mode and the vibration mode. */
class SystemAlarmVolume(private val context: Context) : DeviceVolume {
    private val manager = checkNotNull(context.getSystemService(AudioManager::class.java))
    private val notifications = checkNotNull(context.getSystemService(NotificationManager::class.java))

    override val max: Int get() = manager.getStreamMaxVolume(AudioManager.STREAM_ALARM)

    override val mayRaise: Boolean
        // In "Do not disturb" the level may read 0 and refuse changes. A 0 set by the user may be raised.
        get() = !manager.isVolumeFixed && !notifications.mutesAlarms() &&
            manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).none { it.type in PERSONAL_OUTPUTS }

    override val isInCall: Boolean get() = manager.mode != AudioManager.MODE_NORMAL

    override var level: Int
        get() = manager.getStreamVolume(AudioManager.STREAM_ALARM)
        set(value) = manager.setStreamVolume(AudioManager.STREAM_ALARM, value, 0)

    /**
     * [action] runs on the main thread when the level of the speaker may be visible again: after
     * headphones have been removed or "Do not disturb" has changed. Lives as long as the process.
     */
    fun onMaybeVisible(action: () -> Unit) {
        val main = Handler(Looper.getMainLooper())
        manager.registerAudioDeviceCallback(
            object : AudioDeviceCallback() {
                override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) {
                    // The level may belong to the headphones for a moment longer.
                    main.postDelayed(action, VISIBLE_DELAY_MS)
                }
            },
            main,
        )
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                // The stream may get its level back a little later than the mode changes.
                main.postDelayed(action, VISIBLE_DELAY_MS)
            }
        }
        val filter = IntentFilter(NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED)
        context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
    }

    private companion object {
        const val VISIBLE_DELAY_MS = 1_000L

        /** A sudden maximum in the ears is dangerous. A Bluetooth speaker cannot be told from headphones. */
        val PERSONAL_OUTPUTS = setOf(
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            // An adapter for headphones may call itself just a device.
            AudioDeviceInfo.TYPE_USB_DEVICE,
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_BLE_SPEAKER,
            AudioDeviceInfo.TYPE_BLE_BROADCAST,
            AudioDeviceInfo.TYPE_HEARING_AID,
        )
    }
}

/** A small file that is readable before the first unlock. */
class VolumeFile(file: File) : VolumeMemory {
    constructor(context: Context) : this(File(context.createDeviceProtectedStorageContext().filesDir, "ring-volume"))

    private val file = AtomicFile(file)

    override fun load(): SavedVolume? = try {
        val levels = file.readFully().decodeToString().split(' ').mapNotNull(String::toIntOrNull)
        if (levels.size == 3) SavedVolume(levels[0], levels[1], levels[2]) else null
    } catch (_: IOException) {
        null
    }

    override fun save(volume: SavedVolume): Boolean {
        val stream = try {
            file.startWrite()
        } catch (_: IOException) {
            return false
        }
        return try {
            stream.write("${volume.own} ${volume.from} ${volume.to}".encodeToByteArray())
            file.finishWrite(stream)
            true
        } catch (_: IOException) {
            file.failWrite(stream)
            false
        }
    }

    override fun clear() = file.delete()
}
