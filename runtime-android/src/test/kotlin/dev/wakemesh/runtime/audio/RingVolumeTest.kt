package dev.wakemesh.runtime.audio

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

private class FakeDevice(initial: Int) : DeviceVolume {
    val history = mutableListOf<Int>()
    var headphones = false
    var refuses = false

    /** Android 17 without a foreground service: no exception and no change. */
    var ignores = false
    override var isInCall = false
    override val max = 15
    override val mayRaise get() = !headphones
    override var level = initial
        set(value) {
            if (refuses) throw SecurityException("refused")
            if (ignores) return
            field = value
            history += value
        }
}

private class FakeMemory : VolumeMemory {
    var saved: SavedVolume? = null
    var broken = false

    override fun load() = saved

    override fun save(volume: SavedVolume): Boolean {
        if (!broken) saved = volume
        return !broken
    }

    override fun clear() {
        saved = null
    }
}

class RingVolumeTest {
    private val memory = FakeMemory()

    private fun RingVolume.ring(fromMs: Long = 0, toMs: Long) = (fromMs..toMs step 200).forEach(::onRinging)

    @Test
    fun `the device grows to the maximum and gets its volume back`() {
        val device = FakeDevice(11)
        val volume = RaisedVolume(device, memory)
        volume.ring(toMs = 20_000)
        assertEquals(11, device.level)
        assertNull(memory.saved)

        volume.ring(fromMs = 20_200, toMs = 40_000)
        assertEquals(listOf(12, 13, 14, 15), device.history)
        assertEquals(11, memory.saved?.own)

        volume.onSilence()
        assertEquals(11, device.level)
        assertNull(memory.saved)
    }

    @Test
    fun `a quiet device becomes audible at once`() {
        val device = FakeDevice(0)
        val volume = RaisedVolume(device, memory)
        volume.onRinging(0)
        assertEquals(9, device.level)
        volume.ring(toMs = 40_000)
        assertEquals(15, device.level)
        volume.onSilence()
        assertEquals(0, device.level)
    }

    @Test
    fun `a device at the maximum is not touched`() {
        val device = FakeDevice(15)
        val volume = RaisedVolume(device, memory)
        volume.ring(toMs = 60_000)
        volume.onSilence()
        assertTrue(device.history.isEmpty())
    }

    @Test
    fun `a change by the user wins for this ring only`() {
        val device = FakeDevice(1)
        val volume = RaisedVolume(device, memory)
        volume.ring(toMs = 30_000)
        device.level = 4
        volume.ring(fromMs = 30_200, toMs = 60_000)
        assertEquals(4, device.level)
        volume.onSilence()
        assertEquals(4, device.level)
        assertNull(memory.saved)

        volume.ring(toMs = 40_000)
        assertEquals(15, device.level)
        volume.onSilence()
        assertEquals(4, device.level)
    }

    @Test
    fun `a new process gives back the volume of the dead one, then rings again`() {
        val device = FakeDevice(3)
        RaisedVolume(device, memory).ring(toMs = 40_000)
        assertEquals(15, device.level)

        val next = RaisedVolume(device, memory)
        next.recover()
        assertEquals(3, device.level)
        next.ring(toMs = 40_000)
        assertEquals(15, device.level)
        next.onSilence()
        assertEquals(3, device.level)
    }

    @Test
    fun `recovery does not raise a volume that the user has lowered`() {
        val device = FakeDevice(2)
        memory.saved = SavedVolume(own = 7, from = 14, to = 15)
        RaisedVolume(device, memory).recover()
        assertEquals(2, device.level)
        assertNull(memory.saved)
    }

    @Test
    fun `headphones are never made louder`() {
        val device = FakeDevice(5).apply { headphones = true }
        val volume = RaisedVolume(device, memory)
        volume.ring(toMs = 60_000)
        volume.onSilence()
        assertTrue(device.history.isEmpty())
    }

    @Test
    fun `headphones connected during the ring keep the volume of the speaker for later`() {
        val device = FakeDevice(5)
        val volume = RaisedVolume(device, memory)
        volume.ring(toMs = 10_000)
        device.headphones = true
        volume.ring(fromMs = 10_200, toMs = 60_000)
        volume.onSilence()
        assertEquals(listOf(9), device.history)
        assertEquals(5, memory.saved?.own)

        device.headphones = false
        volume.recover()
        assertEquals(5, device.level)
    }

    @Test
    fun `the next ring of the same process finds the volume of the user after headphones`() {
        val device = FakeDevice(5)
        val volume = RaisedVolume(device, memory)
        volume.ring(toMs = 40_000)
        device.headphones = true
        volume.onSilence()
        device.headphones = false
        assertEquals(15, device.level)

        volume.ring(toMs = 40_000)
        volume.recover()
        assertEquals(15, device.level)
        volume.onSilence()
        assertEquals(5, device.level)
    }

    @Test
    fun `a call that is older than the ring keeps the device quiet until its end`() {
        val device = FakeDevice(5).apply { isInCall = true }
        val volume = RaisedVolume(device, memory)
        volume.ring(toMs = 30_000)
        assertTrue(device.history.isEmpty())
        device.isInCall = false
        volume.ring(fromMs = 30_200, toMs = 40_000)
        assertEquals(15, device.level)
        volume.onSilence()
        assertEquals(5, device.level)
    }

    @Test
    fun `a refusal in the middle does not strand the raised volume`() {
        val device = FakeDevice(5)
        val volume = RaisedVolume(device, memory)
        volume.ring(toMs = 1_000)
        device.refuses = true
        volume.ring(fromMs = 1_200, toMs = 40_000)
        device.refuses = false
        volume.onSilence()
        assertEquals(5, device.level)
    }

    @Test
    fun `a process that dies during a ring gives the volume back although its first attempt is ignored`() {
        val device = FakeDevice(11)
        RaisedVolume(device, memory).ring(toMs = 40_000)
        assertEquals(15, device.level)

        val next = RaisedVolume(device, memory)
        device.ignores = true
        next.recover()
        assertEquals(11, memory.saved?.own)

        device.ignores = false
        next.ring(toMs = 5_000)
        assertEquals(11, device.level)
        next.onSilence()
        assertEquals(11, device.level)
        assertNull(memory.saved)
    }

    @Test
    fun `the old volume is not forgotten when the end of the ring is ignored`() {
        val device = FakeDevice(11)
        val volume = RaisedVolume(device, memory)
        volume.ring(toMs = 40_000)
        device.ignores = true
        volume.onSilence()
        assertEquals(11, memory.saved?.own)

        device.ignores = false
        volume.recover()
        assertEquals(11, device.level)
        assertNull(memory.saved)
    }

    @Test
    fun `an old saved level does not override what the user has set since`() {
        val device = FakeDevice(11)
        RaisedVolume(device, memory).ring(toMs = 40_000)
        val next = RaisedVolume(device, memory)
        device.ignores = true
        next.recover()
        device.ignores = false

        device.level = 13
        next.ring(toMs = 40_000)
        next.onSilence()
        assertEquals(13, device.level)
        assertNull(memory.saved)
    }

    @Test
    fun `a process that dies between two levels gives the volume back`() {
        for (level in listOf(13, 14)) {
            val device = FakeDevice(level)
            memory.saved = SavedVolume(own = 11, from = 13, to = 14)
            RaisedVolume(device, memory).recover()
            assertEquals(11, device.level)
            assertNull(memory.saved)
        }
    }

    @Test
    fun `a change right before the end of the ring stays`() {
        val device = FakeDevice(11)
        val volume = RaisedVolume(device, memory)
        volume.ring(toMs = 30_000)
        device.level = 4
        volume.onSilence()
        assertEquals(4, device.level)
        assertNull(memory.saved)
    }

    @Test
    fun `nothing is raised when the old volume cannot be saved or the system refuses`() {
        memory.broken = true
        val unsaved = FakeDevice(1)
        RaisedVolume(unsaved, memory).ring(toMs = 60_000)
        assertTrue(unsaved.history.isEmpty())

        memory.broken = false
        val refusing = FakeDevice(1).apply { refuses = true }
        val volume = RaisedVolume(refusing, memory)
        volume.ring(toMs = 60_000)
        volume.onSilence()
        assertEquals(1, refusing.level)
    }
}
