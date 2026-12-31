package dev.wakemesh.app.client

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class RebindPausesTest {
    private var now = 0L
    private val pauses = RebindPauses { now }

    private fun die(afterMs: Long): Long {
        pauses.onConnected()
        now += afterMs
        return pauses.next()
    }

    @Test
    fun `repeated deaths of Core never make the pause longer than ten seconds`() {
        assertEquals(listOf(500L, 1_000L, 2_000L, 4_000L, 8_000L, 10_000L), List(6) { die(afterMs = 100) })
        repeat(100) { assertEquals(RebindPauses.LONGEST_MS, die(afterMs = 100)) }
    }

    @Test
    fun `a Core that worked for a minute is connected quickly again`() {
        repeat(10) { die(afterMs = 100) }
        assertEquals(RebindPauses.FIRST_MS, die(afterMs = RebindPauses.STABLE_MS))
    }
}
