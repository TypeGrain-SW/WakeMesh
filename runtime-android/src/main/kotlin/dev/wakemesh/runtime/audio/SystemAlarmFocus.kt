package dev.wakemesh.runtime.audio

import android.content.Context
import android.media.AudioFocusRequest
import android.media.AudioManager

/**
 * Focus on the alarm stream. A temporary loss, for example a call, lowers our own gain; a lost or
 * refused focus never stops the alarm.
 */
class SystemAlarmFocus(context: Context) : AlarmFocus {
    private val manager = checkNotNull(context.getSystemService(AudioManager::class.java))
    private var request: AudioFocusRequest? = null

    override fun request(onGain: (Float) -> Unit) {
        abandon()
        val next = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(ALARM_ATTRIBUTES)
            .setWillPauseWhenDucked(true)
            .setOnAudioFocusChangeListener { onGain(gainFor(it)) }
            .build()
        request = next
        manager.requestAudioFocus(next)
    }

    override fun abandon() {
        request?.let(manager::abandonAudioFocusRequest)
        request = null
    }

    companion object {
        const val DUCKED_GAIN = 0.25f

        internal fun gainFor(change: Int): Float = when (change) {
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> DUCKED_GAIN
            else -> 1f
        }
    }
}

/** For the silent test: other applications must not notice it. */
object NoFocus : AlarmFocus {
    override fun request(onGain: (Float) -> Unit) = Unit

    override fun abandon() = Unit
}
