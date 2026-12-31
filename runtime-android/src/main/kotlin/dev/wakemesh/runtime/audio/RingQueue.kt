package dev.wakemesh.runtime.audio

import dev.wakemesh.domain.model.OccurrenceId

/** One sound source. [start] and [progress] may throw when the source is broken. */
interface AlarmPlayer {
    /** Starts endless playback with [gain]. */
    fun start(gain: Float)

    fun setGain(gain: Float)

    /** Any value that changes while the sound really moves on. */
    fun progress(): Long

    fun release()
}

interface PlayerFactory {
    /** Local file of the profile; an unknown profile gets the default one. */
    fun local(soundProfile: String): AlarmPlayer

    /** Generated tone that needs no file. */
    fun fallbackTone(): AlarmPlayer
}

/**
 * Serves all ringing occurrences with one player: the oldest one owns it, the others wait. Removing
 * one never silences the rest (T18). Not thread-safe; [tick] must be called regularly while the
 * queue is not empty.
 */
class RingQueue(
    private val players: PlayerFactory,
    private val events: AudioEvents,
    private val output: PlaybackOutput = PlaybackOutput.AUDIBLE,
    private val ramp: VolumeRamp = VolumeRamp(),
    private val monotonicNow: () -> Long,
) {
    private class Entry(var request: SoundRequest, val deadlineMs: Long) {
        /** Each effect gets one result. */
        var reported: PlaybackPhase? = null
    }

    private class Session(val owner: OccurrenceId, val player: AlarmPlayer, val isTone: Boolean, now: Long) {
        var progress: Long? = null
        var movedAtMs = now
        var isMoving = false
    }

    private val entries = LinkedHashMap<OccurrenceId, Entry>()
    private var session: Session? = null
    private var ringingSinceMs = 0L
    private var retryAtMs: Long? = null

    /** Lowered while another application holds the audio focus. */
    var focusGain = 1f

    val isEmpty: Boolean get() = entries.isEmpty()

    /** Time since the queue got its first occurrence. */
    val ringingForMs: Long get() = monotonicNow() - ringingSinceMs

    val state: PlaybackState
        get() = PlaybackState(
            current = entries.keys.firstOrNull(),
            phases = entries.keys.associateWith(::phaseOfEntry),
            usesFallbackTone = session?.isTone == true,
        )

    fun phaseOf(id: OccurrenceId): PlaybackPhase? = if (id in entries) phaseOfEntry(id) else null

    private fun phaseOfEntry(id: OccurrenceId): PlaybackPhase = when {
        retryAtMs != null -> PlaybackPhase.FAILED
        session?.isMoving != true -> PlaybackPhase.REQUESTED
        session?.owner == id -> PlaybackPhase.PLAYING
        else -> PlaybackPhase.QUEUED
    }

    fun requestOf(id: OccurrenceId): SoundRequest? = entries[id]?.request

    /**
     * A known occurrence keeps its sound and limit; only the effect that waits for a result changes.
     *
     * @param alreadyReported the caller has answered this effect itself.
     */
    fun add(request: SoundRequest, alreadyReported: Boolean = false) {
        val known = entries[request.occurrenceId]
        if (known != null) {
            known.reported = if (alreadyReported) PlaybackPhase.PLAYING else null
            known.request = request
            return
        }
        if (entries.isEmpty()) ringingSinceMs = monotonicNow()
        entries[request.occurrenceId] = Entry(request, monotonicNow() + request.maxDurationMs)
    }

    fun remove(id: OccurrenceId) {
        entries.remove(id)
        if (session?.owner == id) endSession()
        if (entries.isEmpty()) retryAtMs = null
    }

    fun clear() {
        entries.clear()
        endSession()
        retryAtMs = null
    }

    fun tick() {
        expire()
        val owner = entries.values.firstOrNull() ?: return
        if (session == null && monotonicNow() >= (retryAtMs ?: 0L)) open(owner.request, tone = false)
        watch(owner.request)
        report()
    }

    private fun expire() {
        val expired = entries.filterValues { monotonicNow() >= it.deadlineMs }.keys.toList()
        expired.forEach {
            remove(it)
            events.onTimeout(it)
        }
    }

    private fun open(request: SoundRequest, tone: Boolean) {
        val player = guarded { if (tone) players.fallbackTone() else players.local(request.soundProfile) }
        val started = player != null && guarded { player.start(gain()) } != null
        when {
            started -> session = Session(request.occurrenceId, player, tone, monotonicNow())
            else -> {
                player?.let(::close)
                if (tone) giveUp() else open(request, tone = true)
            }
        }
    }

    /** A player that does not move for [STALL_MS] is treated as broken, whatever its API reports. */
    private fun watch(request: SoundRequest) {
        val active = session ?: return
        val progress = guarded {
            active.player.setGain(gain())
            active.player.progress()
        }
        val now = monotonicNow()
        if (progress != null && progress != active.progress) {
            active.isMoving = active.progress != null
            active.progress = progress
            active.movedAtMs = now
            if (active.isMoving) retryAtMs = null
        }
        if (progress == null || now - active.movedAtMs >= STALL_MS) {
            endSession()
            if (active.isTone) giveUp() else open(request, tone = true)
        }
    }

    private fun giveUp() {
        retryAtMs = monotonicNow() + RETRY_MS
    }

    private fun report() {
        for (entry in entries.values.toList()) {
            val result = when (phaseOf(entry.request.occurrenceId)) {
                PlaybackPhase.PLAYING, PlaybackPhase.QUEUED -> PlaybackPhase.PLAYING
                PlaybackPhase.FAILED -> PlaybackPhase.FAILED
                else -> null
            }
            // A success may follow a failure, but not the other way round.
            if (result == null || entry.reported == result || entry.reported == PlaybackPhase.PLAYING) continue
            entry.reported = result
            if (result == PlaybackPhase.PLAYING) events.onPlaying(entry.request) else events.onFailed(entry.request)
        }
    }

    private fun gain(): Float = ramp.gainAt(ringingForMs) * focusGain * output.gain

    private fun endSession() {
        session?.player?.let(::close)
        session = null
    }

    private fun close(player: AlarmPlayer) {
        guarded { player.release() }
    }

    /** Media classes report broken files and services with different exceptions; all mean "no sound". */
    private fun <T : Any> guarded(action: () -> T): T? = try {
        action()
    } catch (_: java.io.IOException) {
        null
    } catch (_: RuntimeException) {
        null
    }

    companion object {
        const val STALL_MS = 3_000L
        const val RETRY_MS = 10_000L
    }
}
