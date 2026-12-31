package dev.wakemesh.runtime.audio

import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith

/** Silent: the gain of the player is zero. It checks progress, not audibility. */
@RunWith(AndroidJUnit4::class)
class AndroidPlayersTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val factory = AndroidPlayerFactory(instrumentation.targetContext)

    @Test
    fun bundledSoundMoves() = assertMoves { factory.local("default") }

    @Test
    fun fallbackToneMoves() = assertMoves { factory.fallbackTone() }

    private fun assertMoves(create: () -> AlarmPlayer) {
        lateinit var player: AlarmPlayer
        instrumentation.runOnMainSync { player = create().also { it.start(0f) } }
        try {
            SystemClock.sleep(300)
            val before = player.progress()
            SystemClock.sleep(300)
            assertNotEquals(before, player.progress())
        } finally {
            instrumentation.runOnMainSync(player::release)
        }
    }
}
