package dev.wakemesh.runtime.cloud

import dev.wakemesh.domain.model.DeviceId
import dev.wakemesh.domain.model.TimeSample
import java.util.UUID
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/** [key] stays the same for every attempt, so the relay takes the frame once. */
internal class HeldFrame(val peer: DeviceId, val frame: ByteArray, val expiresUtcMs: Long) {
    val key: String = UUID.randomUUID().toString()
}

/** Frames that the relay does not have yet. Only in memory: a new process sends again what has no answer. */
internal class HeldFrames(private val now: () -> TimeSample) {
    private val frames = ArrayDeque<HeldFrame>()

    /** Monotonic time. */
    private val restUntil = HashMap<DeviceId, Long>()
    private val news = Channel<Unit>(Channel.CONFLATED)

    fun add(peer: DeviceId, frame: ByteArray, expiresUtcMs: Long) {
        synchronized(frames) {
            // The message itself still waits in the queue of the node, and its end leads to a comparison.
            if (frames.size >= MAX_FRAMES) frames.removeFirst()
            frames += HeldFrame(peer, frame, expiresUtcMs)
        }
        val _ = news.trySend(Unit)
    }

    fun remove(frame: HeldFrame): Unit = synchronized(frames) { frames -= frame }

    /** They were made for an earlier composition. */
    fun clear() = synchronized(frames) {
        frames.clear()
        restUntil.clear()
    }

    /** Nothing goes to [peer] for [ms]. */
    fun rest(peer: DeviceId, ms: Long): Unit = synchronized(frames) { restUntil[peer] = now().monotonicMs + ms }

    /** Waits for the oldest frame that may go now, and leaves it here. */
    suspend fun next(): HeldFrame {
        while (true) {
            // What was added until now is found below, so only a later frame is news.
            val _ = news.tryReceive()
            find()?.let { return it }
            withTimeoutOrNull(LOOK_MS) { news.receive() }
        }
    }

    /** A pause after a failure. A new frame may be a Stop, so it ends the pause, but not more than once in a second. */
    suspend fun awaitNews(longestMs: Long) {
        delay(minOf(SHORTEST_PAUSE_MS, longestMs))
        withTimeoutOrNull(longestMs - SHORTEST_PAUSE_MS) { news.receive() }
    }

    private fun find(): HeldFrame? = synchronized(frames) {
        val time = now()
        frames.removeAll { it.expiresUtcMs <= time.utcMs }
        restUntil.values.removeAll { it <= time.monotonicMs }
        frames.firstOrNull { it.peer !in restUntil }
    }

    private companion object {
        const val MAX_FRAMES = 1_000
        const val SHORTEST_PAUSE_MS = 1_000L

        /** For the recipients that rest. It does not wake the CPU. */
        const val LOOK_MS = 60_000L
    }
}
