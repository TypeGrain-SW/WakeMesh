package dev.wakemesh.runtime.cloud

import dev.wakemesh.channel.cloud.CloudRefusal
import dev.wakemesh.domain.model.DeviceId
import dev.wakemesh.domain.model.TimeSample
import java.io.IOException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class HeldFramesTest {
    private val first = DeviceId("B")
    private val second = DeviceId("O")

    private fun TestScope.held() = HeldFrames { TimeSample(currentTime, currentTime, "boot") }

    @Test
    fun `a recipient that rests does not hold up the others, and comes back later`() = runTest {
        val held = held()
        held.add(first, byteArrayOf(1), 1_000_000)
        held.add(second, byteArrayOf(2), 1_000_000)
        assertEquals(first, held.next().peer)
        held.rest(first, 90_000)
        val other = held.next()
        assertEquals(second, other.peer)
        held.remove(other)
        assertEquals(first, held.next().peer)
        assertTrue(currentTime in 90_000..150_000)
    }

    @Test
    fun `a new frame is found at once, one that is over never`() = runTest {
        val held = held()
        held.add(first, byteArrayOf(1), 0)
        val next = async { held.next() }
        runCurrent()
        assertFalse(next.isCompleted)
        held.add(second, byteArrayOf(2), 1_000)
        assertEquals(second, next.await().peer)
        assertEquals(0, currentTime)
    }

    @Test
    fun `the pauses grow up to a limit, and the relay may ask for more`() {
        val pause = Pause()
        val lost = List(20) { pause.after(IOException()) }
        assertTrue(lost.first() in 1_000..1_200 && lost.last() in 300_000..360_000)
        assertTrue(pause.after(CloudRefusal(429, 3_600_000)) == 3_600_000L)
        pause.reset()
        assertTrue(pause.next() <= 1_200)
        pause.reset()
        assertTrue(pause.after(CloudRefusal(403, null)) >= 30_000)
    }
}
