package dev.wakemesh.domain.publicapi

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class PublicStationStateTest {
    private val ambient = PublicStationState(PublicMode.AMBIENT, PublicReadiness.UNKNOWN, null, null)

    @Test
    fun `public state exposes only the allow listed fields`() {
        val fields = PublicStationState::class.java.declaredFields.map { it.name }.toSet()

        assertEquals(
            setOf(
                "mode", "readiness", "batteryPercent", "externalPower",
                "ringing", "snoozedUntilUtcMs", "nextAlarmUtcMs",
            ),
            fields,
        )
        assertEquals(
            setOf("token", "allowedActions", "snoozeSec"),
            PublicRinging::class.java.declaredFields.map { it.name }.toSet(),
        )
    }

    @Test
    fun `ringing details cannot leak into another mode`() {
        val ringing = PublicRinging("opaque", setOf(PublicAction.STOP), 600)

        assertThrows(IllegalArgumentException::class.java) { ambient.copy(ringing = ringing) }
        assertThrows(IllegalArgumentException::class.java) { ambient.copy(mode = PublicMode.RINGING) }
    }

    @Test
    fun `snooze deadline belongs to snoozed mode`() {
        assertThrows(IllegalArgumentException::class.java) { ambient.copy(mode = PublicMode.SNOOZED) }
        assertThrows(IllegalArgumentException::class.java) { ambient.copy(snoozedUntilUtcMs = 1L) }
    }
}
