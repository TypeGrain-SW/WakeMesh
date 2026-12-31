package dev.wakemesh.runtime.audio

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Changes the real alarm volume without any player, so nothing sounds. */
@RunWith(AndroidJUnit4::class)
class SystemAlarmVolumeTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val device = SystemAlarmVolume(context)
    private val file = File(context.cacheDir, "ring-volume-test")
    private var original = 0

    /** In total silence the tests are skipped and the hidden level must stay as it was. */
    @Before
    fun setUp() {
        assumeTrue("Fixed or muted volume, or headphones", device.mayRaise)
        original = device.level
        file.delete()
    }

    @After
    fun tearDown() {
        if (original > 0) device.level = original
        file.delete()
    }

    @Test
    fun theRealVolumeGrowsToTheMaximumAndReturns() {
        device.level = 1
        val volume = RaisedVolume(device, VolumeFile(file))
        volume.onRinging(0)
        assertEquals((device.max * 0.6f).toInt(), device.level)
        for (elapsed in 0L..40_000L step 1_000) volume.onRinging(elapsed)
        assertEquals(device.max, device.level)
        assertEquals(1, VolumeFile(file).load()?.own)

        volume.onSilence()
        assertEquals(1, device.level)
        assertNull(VolumeFile(file).load())
    }

    /** Some devices let the user turn the alarms down to nothing. */
    @Test
    fun theLowestLevelIsRaisedToo() {
        device.level = 0
        val lowest = device.level
        val volume = RaisedVolume(device, VolumeFile(file))
        volume.onRinging(0)
        assertEquals("from $lowest", (device.max * 0.6f).toInt(), device.level)
        volume.onSilence()
        assertEquals(lowest, device.level)
    }

    @Test
    fun totalSilenceDuringTheRingOnlyDelaysTheReturn() {
        device.level = 2
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val volume = RaisedVolume(device, VolumeFile(file))
        instrumentation.runOnMainSync {
            device.onMaybeVisible(volume::recover)
            volume.onRinging(40_000)
        }
        try {
            shell("cmd notification set_dnd none")
            waitUntil { !device.mayRaise }
            instrumentation.runOnMainSync(volume::onSilence)
            assertEquals(2, VolumeFile(file).load()?.own)
        } finally {
            shell("cmd notification set_dnd off")
        }
        waitUntil { VolumeFile(file).load() == null }
        assertEquals(2, device.level)
    }

    private fun shell(command: String) {
        InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command).close()
    }

    private fun waitUntil(condition: () -> Boolean) {
        repeat(50) {
            if (condition()) return
            Thread.sleep(100)
        }
        fail("The condition has not come true in 5 s")
    }

    @Test
    fun aNewProcessReturnsTheVolumeOfTheDeadOne() {
        device.level = 2
        RaisedVolume(device, VolumeFile(file)).onRinging(40_000)
        assertEquals(device.max, device.level)

        RaisedVolume(device, VolumeFile(file)).recover()
        assertEquals(2, device.level)
        assertNull(VolumeFile(file).load())
    }
}
