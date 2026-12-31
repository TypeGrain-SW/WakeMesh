package dev.wakemesh.runtime.audio

import android.content.Context
import android.os.SystemClock
import dev.wakemesh.domain.model.EffectResult
import dev.wakemesh.domain.model.Input
import dev.wakemesh.domain.model.OccurrenceId
import dev.wakemesh.runtime.receiver.CoreEntryPoint
import dev.wakemesh.runtime.receiver.WakeSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** Returns late results of the player to the core as ordinary inputs. */
class CoreAudioEvents(private val scope: CoroutineScope, private val core: () -> CoreEntryPoint) : AudioEvents {
    override fun onPlaying(request: SoundRequest) = complete(request, EffectResult.Done)

    override fun onFailed(request: SoundRequest) = complete(request, EffectResult.Failed)

    override fun onTimeout(occurrenceId: OccurrenceId) = submit(Input.RingTimeout(occurrenceId))

    private fun complete(request: SoundRequest, result: EffectResult) =
        submit(Input.EffectCompleted(request.effectId, request.version, result))

    private fun submit(input: Input) {
        scope.launch { core().submit(input, WakeSource.PLAYBACK_SERVICE) }
    }
}

object AlarmAudioFactory {
    /** One controller per core process. */
    fun create(
        context: Context,
        scope: CoroutineScope,
        output: PlaybackOutput = PlaybackOutput.AUDIBLE,
        core: () -> CoreEntryPoint,
    ): AlarmAudioController {
        val events = CoreAudioEvents(scope, core)
        val device = SystemAlarmVolume(context)
        val raised = RaisedVolume(device, VolumeFile(context))
        // Also in a silent build: the ring that has left the volume raised may have been an audible one.
        raised.recover()
        device.onOutputRemoved(raised::recover)
        return AlarmAudioController(
            queue = RingQueue(AndroidPlayerFactory(context), events, output, monotonicNow = SystemClock::elapsedRealtime),
            service = SystemPlaybackService(context),
            focus = if (output == PlaybackOutput.AUDIBLE) SystemAlarmFocus(context) else NoFocus,
            volume = if (output == PlaybackOutput.AUDIBLE) raised else UntouchedVolume,
            events = events,
            scope = scope,
            thread = Dispatchers.Main.immediate,
        )
    }
}
