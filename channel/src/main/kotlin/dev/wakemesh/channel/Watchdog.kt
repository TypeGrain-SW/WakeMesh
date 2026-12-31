package dev.wakemesh.channel

import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A limit for a whole blocking operation. The timeout of a socket starts again with every byte, so a peer
 * that sends slowly could hold a thread for hours.
 */
internal object Watchdog {
    private val timer = ScheduledThreadPoolExecutor(1) { task ->
        Thread(task, "wakemesh-watchdog").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }

    /** Runs [abort] when [block] takes longer. [abort] must not block. [onLate] makes the exception for that case. */
    fun <T> limit(timeoutMs: Long, abort: () -> Unit, onLate: (Exception) -> Exception, block: () -> T): T {
        val isLate = AtomicBoolean()
        val alarm = timer.schedule({ isLate.set(true); abort() }, timeoutMs, TimeUnit.MILLISECONDS)
        try {
            return block()
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            throw if (isLate.get()) onLate(e) else e
        } finally {
            val _ = alarm.cancel(false)
        }
    }
}
