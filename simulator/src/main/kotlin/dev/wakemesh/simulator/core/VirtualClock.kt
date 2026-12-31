package dev.wakemesh.simulator.core

import dev.wakemesh.domain.model.TimeSample
import java.time.ZoneId

/** Clocks of one device: a wall clock with offset and drift, and a monotonic clock per boot. */
class VirtualClock(
    private val loop: EventLoop,
    private val device: String,
    private var offsetMs: Long = 0,
    private val driftPpm: Int = 0,
    var zone: ZoneId = ZoneId.of("Asia/Jerusalem"),
) {
    private var setAt = loop.now
    private var bootedAt = loop.now
    private var boot = 1

    var bootId = "$device-boot-1"
        private set

    val utcMs: Long get() = utcAt(loop.now)

    val monotonicMs: Long get() = monotonicAt(loop.now)

    /** Error of the wall clock against the true time. */
    val errorMs: Long get() = utcMs - loop.now

    fun sample() = TimeSample(utcMs, monotonicMs, bootId)

    fun setUtc(target: Long) {
        setAt = loop.now
        offsetMs = target - loop.now
    }

    fun reboot() {
        bootId = "$device-boot-${++boot}"
        bootedAt = loop.now
    }

    /** First true time, not before now, when the wall clock shows at least [utc]. */
    fun whenUtc(utc: Long): Long = firstTime(utc, ::utcAt)

    /** First true time when [durationMs] of monotonic time have passed since now. */
    fun whenElapsed(durationMs: Long): Long = firstTime(monotonicMs + durationMs, ::monotonicAt)

    private fun utcAt(time: Long) = time + offsetMs + drift(time - setAt)

    private fun monotonicAt(time: Long) = time - bootedAt + drift(time - bootedAt)

    private fun drift(duration: Long) = Math.floorDiv(duration * driftPpm, 1_000_000L)

    private inline fun firstTime(target: Long, reading: (Long) -> Long): Long {
        var time = loop.now
        if (reading(time) >= target) return time
        // The drift is tiny, so the estimate converges at once and only rounding is left.
        repeat(3) { time += target - reading(time) }
        while (reading(time) < target) time++
        while (time > loop.now && reading(time - 1) >= target) time--
        return time
    }
}
