package dev.wakemesh.runtime.audio

import dev.wakemesh.domain.model.OccurrenceId
import dev.wakemesh.runtime.receiver.WakeSource
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Control of the foreground service that allows the sound. */
interface PlaybackService {
    /** False when the system refuses the start. */
    fun start(): Boolean

    fun stop()
}

/** Focus is a courtesy to other applications; an alarm sounds without it too. */
interface AlarmFocus {
    /** [onGain] gets 1 or a lower gain while another application, for example a call, is active. */
    fun request(onGain: (Float) -> Unit)

    fun abandon()
}

/**
 * Connects the queue with the foreground service. The service holds no state: after its restart
 * the core reconciles and asks for the same sounds again.
 *
 * @param thread single thread of all players, normally the main one.
 */
class AlarmAudioController(
    private val queue: RingQueue,
    private val service: PlaybackService,
    private val focus: AlarmFocus,
    private val volume: RingVolume,
    private val events: AudioEvents,
    private val scope: CoroutineScope,
    private val thread: CoroutineDispatcher,
) : AlarmAudio {
    private val mutableState = MutableStateFlow(PlaybackState())
    private var isForeground = false
    private var ticker: Job? = null

    val state: StateFlow<PlaybackState> = mutableState.asStateFlow()

    override suspend fun start(request: SoundRequest, source: WakeSource): AudioStart = withContext(thread) {
        when {
            isForeground -> accept(request)
            // A repeated start is harmless and recovers a service that never came up.
            source.mayStartService -> if (service.start()) accept(request) else AudioStart.FAILED
            !queue.isEmpty -> accept(request)
            else -> AudioStart.NEEDS_EXACT_ALARM
        }
    }

    override suspend fun stop(occurrenceId: OccurrenceId) = withContext(thread) {
        queue.remove(occurrenceId)
        releaseWhenIdle()
        publish()
    }

    override suspend fun holds(occurrenceId: OccurrenceId): Boolean = withContext(thread) {
        isForeground && queue.phaseOf(occurrenceId) != null
    }

    /** The service is in the foreground. Returns false when there is nothing to play. */
    fun onServiceForeground(): Boolean {
        isForeground = true
        if (queue.isEmpty) return false
        play()
        return true
    }

    /** Our own stop also ends here, possibly after the next sound was requested; that one must stay. */
    fun onServiceDestroyed() {
        if (isForeground) onServiceLost()
    }

    /** The service was refused or killed: no sound is possible any more. */
    fun onServiceLost() {
        val lost = queue.state.phases.keys.mapNotNull(queue::requestOf)
        isForeground = false
        silence()
        queue.clear()
        publish()
        lost.forEach(events::onFailed)
    }

    /** Ends a service that was restarted without any work. */
    suspend fun stopServiceIfIdle() = withContext(thread) { releaseWhenIdle() }

    private fun accept(request: SoundRequest): AudioStart {
        val isPlaying = queue.phaseOf(request.occurrenceId).let {
            it == PlaybackPhase.PLAYING || it == PlaybackPhase.QUEUED
        }
        queue.add(request, alreadyReported = isPlaying)
        if (isForeground) play()
        publish()
        return if (isPlaying) AudioStart.PLAYING else AudioStart.ACCEPTED
    }

    private fun play() {
        if (ticker?.isActive == true) return
        focus.request { queue.focusGain = it }
        ticker = scope.launch(thread) {
            while (!queue.isEmpty) {
                queue.tick()
                // During a call the ring stays quiet.
                if (!queue.isEmpty && queue.focusGain == 1f) volume.onRinging(queue.ringingForMs)
                publish()
                delay(TICK_MS)
            }
            releaseWhenIdle()
        }
    }

    /** A service that has not reached the foreground yet must not be stopped: the system would kill the app. */
    private fun releaseWhenIdle() {
        if (!queue.isEmpty || !isForeground) return
        isForeground = false
        silence()
        service.stop()
    }

    private fun silence() {
        ticker?.cancel()
        ticker = null
        focus.abandon()
        volume.onSilence()
        queue.focusGain = 1f
    }

    private fun publish() {
        mutableState.value = queue.state
    }

    private companion object {
        const val TICK_MS = 200L
    }
}
