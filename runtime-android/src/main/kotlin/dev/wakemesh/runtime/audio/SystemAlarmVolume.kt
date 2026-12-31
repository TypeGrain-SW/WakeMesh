package dev.wakemesh.runtime.audio

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.util.AtomicFile
import java.io.File
import java.io.IOException

/** Volume of the alarm stream. It does not depend on the silent mode and the vibration mode. */
class SystemAlarmVolume(context: Context) : DeviceVolume {
    private val manager = checkNotNull(context.getSystemService(AudioManager::class.java))

    override val max: Int get() = manager.getStreamMaxVolume(AudioManager.STREAM_ALARM)

    override val mayRaise: Boolean
        // "Total silence" shows the level 0 and refuses changes.
        get() = !manager.isVolumeFixed && !manager.isStreamMute(AudioManager.STREAM_ALARM) &&
            manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).none { it.type in PERSONAL_OUTPUTS }

    override val isInCall: Boolean get() = manager.mode != AudioManager.MODE_NORMAL

    override var level: Int
        get() = manager.getStreamVolume(AudioManager.STREAM_ALARM)
        set(value) = manager.setStreamVolume(AudioManager.STREAM_ALARM, value, 0)

    /** [action] runs on the main thread after headphones or another output have been removed. */
    fun onOutputRemoved(action: () -> Unit) = manager.registerAudioDeviceCallback(
        object : AudioDeviceCallback() {
            override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) = action()
        },
        Handler(Looper.getMainLooper()),
    )

    private companion object {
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

    override fun load(): Int? = try {
        file.readFully().decodeToString().toIntOrNull()
    } catch (_: IOException) {
        null
    }

    override fun save(level: Int): Boolean {
        val stream = try {
            file.startWrite()
        } catch (_: IOException) {
            return false
        }
        return try {
            stream.write(level.toString().encodeToByteArray())
            file.finishWrite(stream)
            true
        } catch (_: IOException) {
            file.failWrite(stream)
            false
        }
    }

    override fun clear() = file.delete()
}
