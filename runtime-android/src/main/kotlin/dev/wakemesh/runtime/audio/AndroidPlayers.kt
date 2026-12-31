package dev.wakemesh.runtime.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaPlayer
import dev.wakemesh.runtime.R
import java.io.IOException

internal val ALARM_ATTRIBUTES: AudioAttributes = AudioAttributes.Builder()
    .setUsage(AudioAttributes.USAGE_ALARM)
    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
    .build()

/** Players on the alarm stream. Resources of the package are readable before the first unlock. */
class AndroidPlayerFactory(private val context: Context) : PlayerFactory {
    /** Only the default profile has a sound of its own so far. */
    override fun local(soundProfile: String): AlarmPlayer = ResourcePlayer(context, R.raw.wakemesh_alarm_default)

    override fun fallbackTone(): AlarmPlayer = TonePlayer(ToneSynth.samples(ToneSynth.FALLBACK_BEEP))
}

private class ResourcePlayer(context: Context, resource: Int) : AlarmPlayer {
    private var hasError = false
    private val player = MediaPlayer()

    init {
        try {
            player.setAudioAttributes(ALARM_ATTRIBUTES)
            player.setOnErrorListener { _, _, _ ->
                hasError = true
                true
            }
            context.resources.openRawResourceFd(resource).use(player::setDataSource)
            player.isLooping = true
            player.prepare()
        } catch (e: IOException) {
            player.release()
            throw e
        } catch (e: RuntimeException) {
            player.release()
            throw e
        }
    }

    override fun start(gain: Float) {
        setGain(gain)
        player.start()
    }

    override fun setGain(gain: Float) = player.setVolume(gain, gain)

    override fun progress(): Long {
        check(!hasError) { "MediaPlayer reported an error" }
        return player.currentPosition.toLong()
    }

    override fun release() = player.release()
}

private class TonePlayer(samples: ShortArray) : AlarmPlayer {
    private val track = AudioTrack.Builder()
        .setAudioAttributes(ALARM_ATTRIBUTES)
        .setAudioFormat(
            AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(ToneSynth.SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build(),
        )
        .setTransferMode(AudioTrack.MODE_STATIC)
        .setBufferSizeInBytes(samples.size * Short.SIZE_BYTES)
        .build()

    init {
        val written = track.write(samples, 0, samples.size)
        val looped = track.setLoopPoints(0, samples.size, LOOP_FOREVER)
        if (written != samples.size || looped != AudioTrack.SUCCESS) {
            track.release()
            error("AudioTrack refused the tone")
        }
    }

    override fun start(gain: Float) {
        setGain(gain)
        track.play()
    }

    override fun setGain(gain: Float) {
        track.setVolume(gain)
    }

    override fun progress(): Long = track.playbackHeadPosition.toLong()

    override fun release() = track.release()

    private companion object {
        const val LOOP_FOREVER = -1
    }
}
