package dev.wakemesh.delivery

import dev.wakemesh.domain.calendar.AlarmCalendar
import dev.wakemesh.domain.model.OccurrenceId
import dev.wakemesh.domain.model.Outbound
import dev.wakemesh.domain.model.State
import dev.wakemesh.protocol.Kind

/** Retry intervals and deadlines of RFC section 9. */
object DeliveryPolicy {
    private const val MINUTE_MS = 60_000L
    const val STATUS_TTL_MS = 5 * MINUTE_MS
    const val SCHEDULE_TTL_MS = 24 * 60 * MINUTE_MS

    /**
     * For what describes the present state: an older one never replaces a newer one. The recipient of a mailbox may
     * sleep for hours, and every message that ends there costs a comparison of everything.
     */
    const val MAILBOX_TTL_MS = SCHEDULE_TTL_MS

    /** The mailbox repeats nothing. Only after an answer that asks for it the message goes there again. */
    const val MAILBOX_RETRY_MS = MINUTE_MS

    /** Between two comparisons because of a loss: an answer that does not fit into the mailbox is lost again. */
    const val MAILBOX_LOSS_PAUSE_MS = 10 * MINUTE_MS
    private const val ACTION_WINDOW_MS = 2 * 60 * MINUTE_MS

    /** Without an answer for this long the user sees a partial delivery. */
    const val PARTIAL_AFTER_MS = 3_000L

    private const val FIRST_RETRY_MS = 500L
    private const val MAX_RETRY_MS = MINUTE_MS
    private const val JITTER_PERCENT = 20

    fun expiresUtcMs(message: Outbound, state: State, nowUtcMs: Long): Long = when (message) {
        is Outbound.Upsert, is Outbound.Delete -> nowUtcMs + SCHEDULE_TTL_MS
        // A Skip has no effect once its date has started.
        is Outbound.Skip -> {
            val start = startUtcMs(state, message.occurrenceId) ?: nowUtcMs
            minOf(nowUtcMs + SCHEDULE_TTL_MS, maxOf(start, nowUtcMs + STATUS_TTL_MS))
        }
        is Outbound.Stop -> actionDeadline(message.occurrenceId, state, nowUtcMs)
        is Outbound.Snooze -> actionDeadline(message.occurrenceId, state, nowUtcMs)
        is Outbound.Armed, is Outbound.Triggered, is Outbound.Presence -> nowUtcMs + STATUS_TTL_MS
    }

    /** The date may be beyond the horizon, or left out of the last plan. */
    fun startUtcMs(state: State, id: OccurrenceId): Long? = state.occurrences[id]?.baseUtcMs
        ?: state.alarms[id.alarmId]?.spec?.let { AlarmCalendar.baseUtcMs(it, id.date) }

    /** T+2 h. A late ring at the end of the window still gets a short time for its Stop. */
    private fun actionDeadline(id: OccurrenceId, state: State, nowUtcMs: Long): Long {
        val base = state.occurrences[id]?.baseUtcMs ?: nowUtcMs
        // WM/1 allows no longer lifetime. The start may look far ahead after the clock was moved back.
        return minOf(nowUtcMs + SCHEDULE_TTL_MS, maxOf(base + ACTION_WINDOW_MS, nowUtcMs + STATUS_TTL_MS))
    }

    /**
     * 0.5, 1, 2, 4, 8 s and so on up to 60 s, with jitter.
     *
     * @param random gives a number from the first argument up to the second, which is excluded
     */
    fun retryDelayMs(attempt: Int, random: (from: Long, until: Long) -> Long): Long {
        val delay = minOf(FIRST_RETRY_MS shl minOf(attempt, 10), MAX_RETRY_MS)
        val jitter = delay * JITTER_PERCENT / 100
        return delay + random(-jitter, jitter + 1)
    }

    fun isAction(kind: Kind) = kind == Kind.ALARM_DISMISS || kind == Kind.ALARM_SNOOZE

    fun isSchedule(kind: Kind) = kind == Kind.ALARM_UPSERT || kind == Kind.ALARM_DELETE || kind == Kind.ALARM_SKIP

    fun needsAck(kind: Kind) = kind != Kind.ACK && kind != Kind.ERROR && kind != Kind.HEARTBEAT
}
