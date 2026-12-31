package dev.wakemesh.protocol

import dev.wakemesh.protocol.v1.Envelope

enum class Freshness {
    FRESH,

    /** `expires_utc_ms` has been reached. */
    EXPIRED,

    /** The sender clock is ahead of the receiver clock by more than the allowed difference. */
    CLOCK_SKEW,
}

/**
 * Checks a validated envelope against the time given by the caller. A sender clock that is behind
 * cannot be told from a slow delivery, so only a time in the future gives [Freshness.CLOCK_SKEW].
 */
fun checkFreshness(
    envelope: Envelope,
    nowUtcMs: Long,
    maxSkewMs: Long = Wm1.MAX_CLOCK_SKEW_MS,
): Freshness = when {
    nowUtcMs >= envelope.expiresUtcMs -> Freshness.EXPIRED
    envelope.sentUtcMs - nowUtcMs > maxSkewMs -> Freshness.CLOCK_SKEW
    else -> Freshness.FRESH
}
