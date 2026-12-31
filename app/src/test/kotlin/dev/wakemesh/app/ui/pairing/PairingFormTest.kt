package dev.wakemesh.app.ui.pairing

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class PairingFormTest {
    @Test
    fun `only a complete form can be sent`() {
        val form = PairingForm()
        assertFalse(form.isComplete)
        form.address = "192.0.2.1"
        listOf("", "0", "65536", "80a", "-1").forEach {
            form.port = it
            assertNull(form.portNumber, it)
            assertFalse(form.isComplete, it)
        }
        form.port = " 41234 "
        assertEquals(41_234, form.portNumber)
        assertTrue(form.isComplete)
    }

    @Test
    fun `the time left never goes below zero`() {
        assertEquals(listOf("2:00", "1:01", "0:01", "0:00", "0:00"), listOf(120_000L, 60_500, 1, 0, -5).map(::minutesAndSeconds))
    }
}
