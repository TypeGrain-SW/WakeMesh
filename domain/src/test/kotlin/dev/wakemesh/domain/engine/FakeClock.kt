package dev.wakemesh.domain.engine

import dev.wakemesh.domain.model.TimeSample
import java.time.LocalDateTime
import java.time.ZoneId

/** Virtual clock. Setting the wall time does not move the monotonic time. */
class FakeClock(var utcMs: Long) {
    private var monotonicMs = 1_000L
    private var boot = 1

    fun now() = TimeSample(utcMs, monotonicMs, "boot-$boot")

    fun advanceTo(target: Long) {
        require(target >= utcMs) { "time goes forward" }
        monotonicMs += target - utcMs
        utcMs = target
    }

    fun setWallTime(target: Long) {
        utcMs = target
    }

    fun reboot() {
        boot++
        monotonicMs = 0
    }
}

val JERUSALEM: ZoneId = ZoneId.of("Asia/Jerusalem")

/** Local Jerusalem time as UTC milliseconds. */
fun at(local: String): Long = LocalDateTime.parse(local).atZone(JERUSALEM).toInstant().toEpochMilli()
