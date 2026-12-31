package dev.wakemesh.protocol

import dev.wakemesh.protocol.fixtures.Scenario
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class FreshnessTest {
    private val envelope = Scenario.rawEnvelope(Samples.header, Payload.AlarmDismiss(Scenario.action(0))).build()

    @Test
    fun `expires at the deadline`() {
        assertEquals(Freshness.FRESH, checkFreshness(envelope, envelope.expiresUtcMs - 1))
        assertEquals(Freshness.EXPIRED, checkFreshness(envelope, envelope.expiresUtcMs))
    }

    @Test
    fun `sender clock may be ahead by five seconds`() {
        assertEquals(Freshness.FRESH, checkFreshness(envelope, envelope.sentUtcMs - 5_000))
        assertEquals(Freshness.CLOCK_SKEW, checkFreshness(envelope, envelope.sentUtcMs - 5_001))
    }

    @Test
    fun `late delivery is fresh until the deadline`() {
        assertEquals(Freshness.FRESH, checkFreshness(envelope, envelope.sentUtcMs + 3_600_000))
    }

    @Test
    fun `the longest lifetime is accepted`() {
        val sent = Samples.header.sentUtcMs
        val header = Samples.header.copy(expiresUtcMs = sent + Wm1.MAX_LIFETIME_MS)
        val codec = WireCodec()
        for (payload in Samples.payloads) assertEquals(payload, codec.accepted(codec.encoded(payload, header)).payload)
    }
}
