package dev.wakemesh.protocol

/** Limits and version of WM/1. */
object Wm1 {
    const val MAJOR = 1
    const val MINOR = 0

    /** RFC section 9: 64 KiB of the protected frame, of which ADR-004 keeps 2 KiB for its header, signature and HPKE. */
    const val MAX_ENVELOPE_BYTES = 62 * 1024

    const val MAX_SNOOZE_ROUND = 3
    const val MAX_SNOOZE_SEC = 15 * 60

    /** The occurrence window is two hours from T, including target offsets. */
    const val MAX_OFFSET_SEC = 2 * 60 * 60

    /** RFC section 6: a larger clock difference is reported. */
    const val MAX_CLOCK_SKEW_MS = 5_000L

    /**
     * Longest time from `sent_utc_ms` to `expires_utc_ms`. Must stay below the retention of the Inbox:
     * a message that outlives its Inbox record could be replayed.
     */
    const val MAX_LIFETIME_MS = 24 * 60 * 60_000L

    // Sanity limits, far above the needs of RFC section 6 (14 days, one alarm per date).
    const val MAX_OCCURRENCES = 32
    const val MAX_TARGETS = 16
    const val MAX_SNAPSHOT_PAGES = 1024
    const val MAX_CURSOR_CHARS = 256
    const val MAX_MEMBERS = 16
    const val MAX_RIGHTS = 16
    const val MAX_CAPABILITIES = 32

    // Room for post-quantum keys and signatures. A largest MEMBERSHIP still leaves the 2 KiB of ADR-004.
    const val MAX_PUBLIC_KEY_BYTES = 2048
    const val MAX_SIGNATURE_BYTES = 4096
    const val MAX_MEMBERSHIP_BYTES = 48 * 1024
}
