package dev.wakemesh.domain.model

import java.time.LocalDate
import java.time.format.DateTimeParseException

/** Stable device identity. It does not change when a room is renamed. */
@JvmInline
value class DeviceId(val value: String) {
    init {
        requireId(value)
    }

    override fun toString(): String = value
}

/** Schedule identity. The ID of a deleted alarm is never reused. */
@JvmInline
value class AlarmId(val value: String) {
    init {
        requireId(value)
    }

    override fun toString(): String = value
}

/** Random message identity supplied by the caller. The engine never generates random IDs. */
@JvmInline
value class MessageId(val value: String) {
    init {
        requireId(value)
    }

    override fun toString(): String = value
}

/** Deterministic effect identity: replaying the same effect keeps the same ID. */
@JvmInline
value class EffectId(val value: String) {
    override fun toString(): String = value
}

/**
 * One alarm on one source date in the alarm zone. Snoozing past midnight does not change it.
 * The wire form is `alarmId/YYYY-MM-DD`.
 */
data class OccurrenceId(val alarmId: AlarmId, val date: LocalDate) {
    override fun toString(): String = "$alarmId/$date"

    companion object {
        /** Returns null when [text] is not a valid wire form. */
        fun parse(text: String): OccurrenceId? {
            val slash = text.lastIndexOf('/')
            if (slash <= 0 || text.indexOf('/') != slash) return null
            val date = try {
                LocalDate.parse(text.substring(slash + 1))
            } catch (_: DateTimeParseException) {
                return null
            }
            val alarm = text.substring(0, slash)
            return if (alarm.isBlank()) null else OccurrenceId(AlarmId(alarm), date)
        }
    }
}

/**
 * One reading of the clocks. [utcMs] is for exchange and deadlines, [monotonicMs] is for local
 * intervals and is comparable only within the same [bootId].
 */
data class TimeSample(val utcMs: Long, val monotonicMs: Long, val bootId: String)

private fun requireId(value: String) {
    require(value.isNotBlank() && '/' !in value) { "ID must be non-blank and must not contain '/'" }
}
