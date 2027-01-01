package dev.wakemesh.runtime.core

import dev.wakemesh.domain.model.DeviceId
import dev.wakemesh.protocol.Readiness
import dev.wakemesh.protocol.v1.DeviceStatus
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class PeerReadinessTest {
    private val station = DeviceId("b0000000-0000-4000-8000-000000000001")
    private val readiness = PeerReadiness()

    private fun told(seq: Long, value: String) =
        readiness.onStatus(station, DeviceStatus.newBuilder().setSeq(seq).setReadiness(value).build())

    private fun assertNotReady(expected: Boolean) =
        assertEquals(if (expected) setOf(station.value) else emptySet(), readiness.notReady(setOf(station)))

    @Test
    fun `an older status of the same connection changes nothing`() {
        told(seq = 5, Readiness.NOT_READY.name)
        told(seq = 4, Readiness.READY.name)
        assertNotReady(true)
        told(seq = 6, Readiness.READY.name)
        assertNotReady(false)
    }

    @Test
    fun `a new connection may begin with a smaller number and keeps what was told until then`() {
        told(seq = 5, Readiness.NOT_READY.name)
        readiness.onLinkUp(station)
        assertNotReady(true)
        told(seq = 1, Readiness.READY.name)
        assertNotReady(false)
    }

    @Test
    fun `a device that is no longer a member is not reported`() {
        told(seq = 5, Readiness.NOT_READY.name)
        assertEquals(emptySet<String>(), readiness.notReady(emptySet()))
    }
}
