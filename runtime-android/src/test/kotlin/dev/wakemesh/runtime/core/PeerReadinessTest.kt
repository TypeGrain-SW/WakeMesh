package dev.wakemesh.runtime.core

import dev.wakemesh.domain.model.DeviceId
import dev.wakemesh.protocol.Readiness
import dev.wakemesh.protocol.v1.DeviceStatus
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class PeerReadinessTest {
    private val station = DeviceId("b0000000-0000-4000-8000-000000000001")
    private val store = MemoryNotReady()
    private val readiness = PeerReadiness(store, emptySet()) {}

    private suspend fun told(seq: Long, value: String) =
        readiness.onStatus(station, DeviceStatus.newBuilder().setSeq(seq).setReadiness(value).build())

    private fun assertNotReady(expected: Boolean) =
        assertEquals(if (expected) setOf(station.value) else emptySet(), readiness.notReady(setOf(station)))

    @Test
    fun `an older status of the same connection changes nothing`() = runTest {
        told(seq = 5, Readiness.NOT_READY.name)
        told(seq = 4, Readiness.READY.name)
        assertNotReady(true)
        told(seq = 6, Readiness.READY.name)
        assertNotReady(false)
    }

    @Test
    fun `a new connection may begin with a smaller number and keeps what was told until then`() = runTest {
        told(seq = 5, Readiness.NOT_READY.name)
        readiness.onLinkUp(station)
        assertNotReady(true)
        told(seq = 1, Readiness.READY.name)
        assertNotReady(false)
    }

    @Test
    fun `a device that is no longer a member is not reported`() = runTest {
        told(seq = 5, Readiness.NOT_READY.name)
        assertEquals(emptySet<String>(), readiness.notReady(emptySet()))
        readiness.retain(emptySet())
        assertEquals(emptySet<String>(), store.rows)
    }

    @Test
    fun `only the bad news is saved, and a refused write is repeated`() = runTest {
        told(seq = 1, Readiness.READY.name)
        assertEquals(emptySet<String>(), store.rows)
        store.isBroken = true
        told(seq = 2, Readiness.NOT_READY.name)
        assertNotReady(true)
        store.isBroken = false
        readiness.retain(setOf(station))
        assertEquals(setOf(station.value), store.rows)

        store.isBroken = true
        told(seq = 3, Readiness.READY.name)
        store.isBroken = false
        readiness.retain(setOf(station))
        assertEquals(emptySet<String>(), store.rows)
    }

    @Test
    fun `an unreadable disk leaves the risk open and is read again`() = runTest {
        val other = DeviceId("b0000000-0000-4000-8000-000000000002")
        val members = setOf(station, other)
        store.rows += listOf(station.value, other.value)
        store.isBroken = true
        val started = PeerReadiness(store, saved = null) {}
        assertEquals(setOf(station.value, other.value), started.unclear(members))
        started.onStatus(station, DeviceStatus.newBuilder().setSeq(1).setReadiness(Readiness.READY.name).build())
        assertEquals(setOf(other.value), started.unclear(members))

        store.isBroken = false
        started.retain(members)
        assertEquals(setOf(other.value), store.rows)
        assertEquals(setOf(other.value), started.notReady(members))
        assertEquals(emptySet<String>(), started.unclear(members))
    }

    @Test
    fun `a device that has left is forgotten also when its row is read late`() = runTest {
        store.rows += station.value
        val started = PeerReadiness(store, saved = null) {}
        started.retain(emptySet())
        assertEquals(emptySet<String>(), store.rows)
        assertEquals(emptySet<String>(), started.notReady(setOf(station)))
    }

    @Test
    fun `an expired status is unclear until a later one comes`() = runTest {
        readiness.onExpired(station)
        assertEquals(setOf(station.value), readiness.unclear(setOf(station)))
        told(seq = 1, Readiness.READY.name)
        assertEquals(emptySet<String>(), readiness.unclear(setOf(station)))
    }
}
