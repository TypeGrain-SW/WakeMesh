package dev.wakemesh.runtime.core

import dev.wakemesh.domain.engine.Limits
import dev.wakemesh.domain.model.Notice
import dev.wakemesh.domain.model.Phase
import dev.wakemesh.domain.model.TriggerPurpose
import dev.wakemesh.domain.publicapi.PublicAction
import dev.wakemesh.runtime.audio.AlarmAudioController
import dev.wakemesh.runtime.audio.AlarmPlayer
import dev.wakemesh.runtime.audio.CoreAudioEvents
import dev.wakemesh.runtime.audio.NoFocus
import dev.wakemesh.runtime.audio.PlaybackPhase
import dev.wakemesh.runtime.audio.PlaybackService
import dev.wakemesh.runtime.audio.PlayerFactory
import dev.wakemesh.runtime.audio.RingQueue
import dev.wakemesh.runtime.audio.UntouchedVolume
import dev.wakemesh.runtime.scheduling.FakeAudio
import dev.wakemesh.runtime.scheduling.RingWatchdog
import dev.wakemesh.runtime.security.OWN_UID
import dev.wakemesh.runtime.storage.at
import java.io.File
import java.io.IOException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/** A refused or lost playback service must not leave a ring silent (R4). */
@OptIn(ExperimentalCoroutinesApi::class)
class SoundRecoveryTest {
    @TempDir
    lateinit var directory: File

    private class Service : PlaybackService {
        var starts = 0
        var refuses = false

        override fun start(): Boolean {
            starts++
            return !refuses
        }

        override fun stop() = Unit
    }

    private class Players(private val now: () -> Long) : PlayerFactory {
        var broken = false

        override fun local(soundProfile: String): AlarmPlayer = if (broken) throw IOException("broken") else player()

        override fun fallbackTone(): AlarmPlayer = local("tone")

        private fun player() = object : AlarmPlayer {
            override fun start(gain: Float) = Unit

            override fun setGain(gain: Float) = Unit

            override fun progress() = now()

            override fun release() = Unit
        }
    }

    private class Sound(test: TestScope, device: CoreDevice) {
        val service = Service()
        val players = Players { test.currentTime }
        private val events = CoreAudioEvents(test.backgroundScope) { device.core }
        val controller = AlarmAudioController(
            queue = RingQueue(players, events) { test.currentTime },
            service = service,
            focus = NoFocus,
            volume = UntouchedVolume,
            events = events,
            scope = test.backgroundScope,
            thread = UnconfinedTestDispatcher(test.testScheduler),
        )
        val phases get() = controller.state.value.phases.values.toList()
    }

    private fun onDevice(test: suspend TestScope.(CoreDevice) -> Unit) = runTest(UnconfinedTestDispatcher()) {
        val device = CoreDevice(this, directory)
        device.core.refresh()
        device.save(daily(device))
        test(device)
    }

    @Test
    fun `a refused start is repeated by an exact alarm`() = onDevice {
        val audio = it.audio as FakeAudio
        audio.fails = true
        it.advanceTo("2027-01-04T07:00")
        assertTrue(Notice.AUDIO_FAILED in it.notices)
        assertTrue(it.playing.isEmpty())

        audio.fails = false
        it.advanceTo("2027-01-04T07:01")
        assertEquals(setOf(it.occurrence("2027-01-04")), it.playing)
        assertEquals(1, audio.starts.size)
    }

    @Test
    fun `the repetition has a pause and ends with the ring`() = onDevice {
        (it.audio as FakeAudio).fails = true
        it.advanceTo("2027-01-04T07:00")
        it.soundSources.clear()
        it.advanceTo("2027-01-04T07:30")

        assertEquals(Phase.TIMED_OUT, it.phase(it.occurrence("2027-01-04")))
        assertTrue(it.soundSources.size in 10..(Limits.RING_MS / 10_000).toInt(), "${it.soundSources.size} attempts")
        assertEquals(at("2027-01-05T07:00"), it.nextTimer, "nothing is left to repeat")
    }

    @Test
    fun `a stop ends the repetition`() = onDevice {
        val audio = it.audio as FakeAudio
        audio.fails = true
        it.advanceTo("2027-01-04T07:00")
        val token = checkNotNull(it.public.station.ringing).token
        it.hub.openPublic(OWN_UID) {}.act(OWN_UID, token, PublicAction.STOP)
        audio.fails = false
        it.advanceTo("2027-01-04T07:30")
        assertTrue(audio.starts.isEmpty())
        assertEquals(at("2027-01-05T07:00"), it.nextTimer)
    }

    @Test
    fun `a service that dies in the middle of a ring is started again`() = onDevice {
        val sound = Sound(this, it)
        it.audio = sound.controller
        it.advanceTo("2027-01-04T07:00")
        sound.controller.onServiceForeground()
        advanceTimeBy(1_000)
        assertEquals(listOf(PlaybackPhase.PLAYING), sound.phases)

        it.clock.advanceTo(at("2027-01-04T07:02"))
        sound.controller.onServiceDestroyed()
        advanceTimeBy(1_000)
        assertTrue(sound.phases.isEmpty())
        assertEquals(Phase.RINGING, it.phase(it.occurrence("2027-01-04")))

        it.advanceTo("2027-01-04T07:02:15")
        assertEquals(2, sound.service.starts)
        sound.controller.onServiceForeground()
        advanceTimeBy(1_000)
        assertEquals(listOf(PlaybackPhase.PLAYING), sound.phases)
    }

    @Test
    fun `two rings at once both come back after the service is lost`() = onDevice {
        it.save(daily(it, "07:01"))
        val sound = Sound(this, it)
        it.audio = sound.controller
        it.advanceTo("2027-01-04T07:00")
        sound.controller.onServiceForeground()
        it.advanceTo("2027-01-04T07:01")
        advanceTimeBy(1_000)
        val both = listOf(PlaybackPhase.PLAYING, PlaybackPhase.QUEUED)
        assertEquals(both, sound.phases)
        val rings = it.state.occurrences.values.filter { ring -> ring.phase == Phase.RINGING }.map { ring -> ring.id }.toSet()
        assertEquals(2, rings.size)

        it.clock.advanceTo(at("2027-01-04T07:02"))
        sound.controller.onServiceDestroyed()
        advanceTimeBy(1_000)
        assertTrue(sound.phases.isEmpty())
        it.advanceTo("2027-01-04T07:02:30")
        sound.controller.onServiceForeground()
        advanceTimeBy(1_000)

        assertEquals(both, sound.phases)
        assertEquals(rings, sound.controller.state.value.phases.keys)
        assertTrue(rings.all { id -> it.phase(id) == Phase.RINGING })
        val first = checkNotNull(sound.controller.state.value.current)
        repeat(2) { _ -> pressStop(it) }
        advanceTimeBy(1_000)
        assertTrue(sound.phases.isEmpty(), "$first and the other one are stopped")
        assertTrue(rings.all { id -> it.phase(id) == Phase.DISMISSED })
    }

    private suspend fun pressStop(device: CoreDevice) {
        val token = checkNotNull(device.public.station.ringing).token
        device.hub.openPublic(OWN_UID) {}.act(OWN_UID, token, PublicAction.STOP)
    }

    @Test
    fun `a service refused after its start is started again`() = onDevice {
        val sound = Sound(this, it)
        it.audio = sound.controller
        it.advanceTo("2027-01-04T07:00")
        sound.controller.onServiceLost()
        assertTrue(Notice.AUDIO_FAILED in it.notices)

        it.advanceTo("2027-01-04T07:00:15")
        assertEquals(2, sound.service.starts)
    }

    @Test
    fun `a broken player in a living service is left to the queue`() = onDevice {
        val sound = Sound(this, it)
        sound.players.broken = true
        it.audio = sound.controller
        it.advanceTo("2027-01-04T07:00")
        sound.controller.onServiceForeground()
        advanceTimeBy(1_000)
        assertEquals(listOf(PlaybackPhase.FAILED), sound.phases)

        it.advanceTo("2027-01-04T07:01")
        assertEquals(1, sound.service.starts)
    }

    /** Android restarts a killed service later and later; the exact alarm does not wait for that. */
    @Test
    fun `every death of the process in a ring is repaired by the next check`() = onDevice {
        it.advanceTo("2027-01-04T07:00")
        for (check in listOf("07:00:15", "07:00:30", "07:00:45")) {
            it.restartProcess()
            assertTrue(it.playing.isEmpty())
            it.advanceTo("2027-01-04T$check")
            assertEquals(setOf(it.occurrence("2027-01-04")), it.playing, check)
        }
    }

    @Test
    fun `a check does not touch a sounding ring`() = onDevice {
        it.advanceTo("2027-01-04T07:00")
        val shown = it.public.station.ringing
        val notices = it.notices.toList()
        it.advanceTo("2027-01-04T07:05")

        assertEquals(1, it.soundSources.size)
        assertEquals(notices, it.notices)
        assertEquals(shown, it.public.station.ringing)
        assertEquals(at("2027-01-04T07:05:15"), it.nextTimer, "the guard goes on")
    }

    @Test
    fun `a check that comes early is armed again`() = onDevice {
        it.advanceTo("2027-01-04T07:00")
        it.clock.advanceTo(at("2027-01-04T07:00:14"))
        it.fire(it.alarms.timers.minByOrNull { entry -> entry.value }!!.key)
        assertEquals(at("2027-01-04T07:00:29"), it.nextTimer)
    }

    @Test
    fun `a stop and a snooze take the check away`() = onDevice {
        fun checks() = it.alarms.ringTimers().keys.count { key -> key.purpose == TriggerPurpose.CHECK }
        suspend fun press(action: PublicAction) {
            val token = checkNotNull(it.public.station.ringing).token
            it.hub.openPublic(OWN_UID) {}.act(OWN_UID, token, action)
        }
        it.advanceTo("2027-01-04T07:00")
        assertEquals(1, checks())
        press(PublicAction.SNOOZE)
        assertEquals(0, checks())

        it.advanceTo("2027-01-04T07:10")
        assertEquals(1, checks())
        press(PublicAction.STOP)
        assertEquals(0, checks())
    }

    @Test
    fun `the ring notification is shown again while another app is in front`() = runTest(UnconfinedTestDispatcher()) {
        val token = MutableStateFlow<String?>("ring")
        var reach = RingReach.OTHER_APP
        val shown = mutableListOf<Long>()
        val reopened = mutableListOf<Long>()
        backgroundScope.launch {
            val again = { now: RingReach ->
                when (now) {
                    RingReach.OTHER_APP -> shown += currentTime
                    RingReach.LOCK_SCREEN, RingReach.OVER_APP -> reopened += currentTime
                    RingReach.OWN_SCREEN, RingReach.LEAVE -> Unit
                }
            }
            followRing(token, MutableStateFlow(true), { reach }, { shown += currentTime }, again, {})
        }
        advanceTimeBy(2 * SHOW_AGAIN_MS + 1)
        assertEquals(listOf(0, SHOW_AGAIN_MS, 2 * SHOW_AGAIN_MS), shown)

        reach = RingReach.OWN_SCREEN
        advanceTimeBy(5 * SHOW_AGAIN_MS)
        assertEquals(3, shown.size, "the ring screen has its own buttons")
        assertEquals(0, reopened.size)
        reach = RingReach.LOCK_SCREEN
        advanceTimeBy(SHOW_AGAIN_MS)
        assertEquals(3 to 1, shown.size to reopened.size, "the lock screen has no buttons")
        advanceTimeBy(REOPEN_PAUSE_MS - SHOW_AGAIN_MS)
        assertEquals(1, reopened.size, "the user may be entering the PIN")
        advanceTimeBy(SHOW_AGAIN_MS)
        assertEquals(REOPEN_PAUSE_MS, reopened[1] - reopened[0])
        token.value = null
        advanceTimeBy(5 * SHOW_AGAIN_MS)
        assertEquals(3 to 2, shown.size to reopened.size, "nothing comes back after a Stop")
    }

    @Test
    fun `the ring screen opens over another app at once and comes back after a while`() = runTest(UnconfinedTestDispatcher()) {
        val token = MutableStateFlow<String?>(null)
        val sound = MutableStateFlow(false)
        var reach = RingReach.OVER_APP
        val opened = mutableListOf<Long>()
        val shown = mutableListOf<Long>()
        backgroundScope.launch {
            val again = { now: RingReach ->
                if (now == RingReach.OVER_APP) opened += currentTime
                if (now == RingReach.OTHER_APP) shown += currentTime
            }
            followRing(token, sound, { reach }, {}, again, {})
        }
        assertEquals(0, opened.size, "nothing rings")
        token.value = "ring"
        assertEquals(listOf(0L), opened)
        sound.value = true
        assertEquals(listOf(0L), opened, "the sound belongs to the same ring")

        advanceTimeBy(REOPEN_PAUSE_MS - 1)
        assertEquals(listOf(0L), opened, "the owner has left the screen on purpose")
        assertEquals(listOf(SHOW_AGAIN_MS, 2 * SHOW_AGAIN_MS, 3 * SHOW_AGAIN_MS), shown, "Stop is in the notification meanwhile")
        advanceTimeBy(2)
        assertEquals(listOf(0L, REOPEN_PAUSE_MS), opened)

        reach = RingReach.OWN_SCREEN
        advanceTimeBy(2 * REOPEN_PAUSE_MS)
        assertEquals(2, opened.size)
        reach = RingReach.OVER_APP
        token.value = "after the snooze"
        assertEquals(3, opened.size, "a new ring does not wait")
    }

    @Test
    fun `the ring notification stays without a sound and goes with the ring`() = runTest(UnconfinedTestDispatcher()) {
        val token = MutableStateFlow<String?>(null)
        val sound = MutableStateFlow(false)
        val calls = mutableListOf<String>()
        backgroundScope.launch { followRing(token, sound, { RingReach.LEAVE }, { calls += "show" }, {}, { calls += "hide" }) }
        calls.clear()

        token.value = "ring"
        assertEquals("show", calls.last(), "the service may refuse, the buttons must be there")
        sound.value = true
        sound.value = false
        assertEquals("show", calls.last())
        token.value = null
        assertEquals("hide", calls.last())
    }
}
