package dev.wakemesh.runtime.audio

import dev.wakemesh.domain.model.Effect
import dev.wakemesh.domain.model.EffectId
import dev.wakemesh.domain.model.EffectVersion
import dev.wakemesh.domain.model.OccurrenceId
import dev.wakemesh.runtime.receiver.WakeSource

data class SoundRequest(
    val occurrenceId: OccurrenceId,
    val effectId: EffectId,
    val version: EffectVersion,
    val soundProfile: String,
    val maxDurationMs: Long,
) {
    companion object {
        fun of(effect: Effect.StartAudio) =
            SoundRequest(effect.occurrenceId, effect.id, effect.version, effect.soundProfile, effect.maxDurationMs)
    }
}

enum class AudioStart {
    /** The player already plays for this occurrence. */
    PLAYING,

    /** Requested only. The result comes through [AudioEvents]. */
    ACCEPTED,

    /** The service may not start from here; try again from an exact alarm. */
    NEEDS_EXACT_ALARM,
    FAILED,
}

/** Sound of all ringing occurrences. Every call is idempotent and concerns one occurrence. */
interface AlarmAudio {
    suspend fun start(request: SoundRequest, source: WakeSource): AudioStart

    suspend fun stop(occurrenceId: OccurrenceId)

    /** True while the player works on this sound, broken attempts included: it then repeats them itself. */
    suspend fun holds(occurrenceId: OccurrenceId): Boolean
}

/** Late results. Called on the audio thread and must not block. */
interface AudioEvents {
    /** The position of the player has moved. This does not prove that anybody can hear it (R5). */
    fun onPlaying(request: SoundRequest)

    fun onFailed(request: SoundRequest)

    /** The ring limit of the occurrence is over and its sound has been stopped. */
    fun onTimeout(occurrenceId: OccurrenceId)
}

enum class PlaybackPhase {
    /** Requested; nothing is known about the player yet. */
    REQUESTED,

    /** The player of this occurrence makes progress. */
    PLAYING,

    /** Waits behind the current occurrence, whose sound is on. */
    QUEUED,

    /** Neither the local file nor the built-in tone plays. Attempts go on until the ring limit. */
    FAILED,
}

/** Facts about the player for the UI and diagnostics. [current] is the occurrence that owns the player. */
data class PlaybackState(
    val current: OccurrenceId? = null,
    val phases: Map<OccurrenceId, PlaybackPhase> = emptyMap(),
    val usesFallbackTone: Boolean = false,
)

/**
 * SILENT_TEST and SILENT_RAMP set the gain of our own player to zero. The first also leaves the volume of the device
 * and the audio focus alone, the second uses both like a real ring: the system may refuse them in the background.
 */
enum class PlaybackOutput(val gain: Float, val controlsDevice: Boolean) {
    AUDIBLE(1f, true),
    SILENT_TEST(0f, false),
    SILENT_RAMP(0f, true),
}
