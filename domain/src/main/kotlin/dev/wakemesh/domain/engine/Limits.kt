package dev.wakemesh.domain.engine

/** Initial project parameters of the RFC. They are to be measured, not proven values. */
object Limits {
    const val HORIZON_DAYS = 14

    /** The same limit as in WM/1. */
    const val MAX_STAMPS = 32
    const val MAX_FUTURE_SKIPS = 16
    const val MAX_SNOOZE_ROUND = 3
    const val MAX_SNOOZE_MS = 15 * 60_000L

    /** A trigger noticed later than this is MISSED. The limit itself still rings. */
    const val LATE_MS = 10 * 60_000L
    const val RING_MS = 10 * 60_000L

    /** Whole life of an occurrence from its base time, target offsets included. */
    const val WINDOW_MS = 2 * 60 * 60_000L

    /** Clock difference tolerated between nodes and between the timer and the clock. */
    const val SKEW_MS = 5_000L

    /** An action earlier than the start by more than this is refused for good. */
    const val EARLY_RETRY_MS = 10 * 60_000L
    const val AUTO_PRESENCE_MS = 12 * 60 * 60_000L
    const val RETENTION_MS = 30L * 24 * 60 * 60_000L

    /** A UTC label may differ from local tzdata by at most this. */
    const val MAX_STAMP_SHIFT_MS = 24 * 60 * 60_000L
}
