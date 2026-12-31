package dev.wakemesh.runtime.audio

import dev.wakemesh.domain.model.EffectId
import dev.wakemesh.domain.model.EffectVersion
import dev.wakemesh.domain.model.OccurrenceId
import dev.wakemesh.runtime.receiver.WakeSource
import dev.wakemesh.runtime.storage.occ
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

private class FakePlayer(val name: String, private val now: () -> Long, private val moves: () -> Boolean) : AlarmPlayer {
    var volume = -1f
    var released = false

    override fun start(gain: Float) {
        volume = gain
    }

    override fun setGain(gain: Float) {
        volume = gain
    }

    override fun progress() = if (moves()) now() else 0

    override fun release() {
        released = true
    }
}

private class FakePlayers(private val now: () -> Long) : PlayerFactory {
    val created = mutableListOf<FakePlayer>()
    var brokenFile = false
    var brokenTone = false
    var moves = true
    val live get() = created.filter { !it.released }

    override fun local(soundProfile: String) = create("local", brokenFile)

    override fun fallbackTone() = create("tone", brokenTone)

    private fun create(name: String, broken: Boolean): AlarmPlayer {
        if (broken) throw java.io.IOException("broken")
        return FakePlayer(name, now) { moves || name == "tone" }.also { created += it }
    }
}

private class Log : AudioEvents {
    val playing = mutableListOf<String>()
    val failed = mutableListOf<String>()
    val timeouts = mutableListOf<OccurrenceId>()

    override fun onPlaying(request: SoundRequest) {
        playing += request.effectId.value
    }

    override fun onFailed(request: SoundRequest) {
        failed += request.effectId.value
    }

    override fun onTimeout(occurrenceId: OccurrenceId) {
        timeouts += occurrenceId
    }
}

class RingQueueTest {
    private var now = 1_000L
    private val players = FakePlayers { now }
    private val log = Log()
    private val queue = queue()
    private val first = occ("2027-01-04", "a")
    private val second = occ("2027-01-04", "b")

    private fun queue(output: PlaybackOutput = PlaybackOutput.AUDIBLE) = RingQueue(players, log, output) { now }

    private fun request(id: OccurrenceId, effect: String = id.alarmId.value, limit: Long = 600_000) =
        SoundRequest(id, EffectId(effect), EffectVersion(1, 0, 1), "default", limit)

    private fun RingQueue.run(ms: Long) {
        val end = now + ms
        while (now < end) {
            now += 200
            tick()
        }
    }

    @Test
    fun `a request is not a playing sound until the player moves`() {
        queue.add(request(first))
        assertEquals(PlaybackPhase.REQUESTED, queue.phaseOf(first))
        queue.tick()
        assertEquals(PlaybackPhase.REQUESTED, queue.phaseOf(first))
        assertTrue(log.playing.isEmpty())
        queue.run(400)
        assertEquals(PlaybackPhase.PLAYING, queue.phaseOf(first))
        assertEquals(listOf("a"), log.playing)
    }

    /** T18 */
    @Test
    fun `one player serves two alarms and stop of one keeps the other`() {
        queue.add(request(first))
        queue.add(request(second))
        queue.run(1_000)
        assertEquals(1, players.live.size)
        assertEquals(PlaybackPhase.QUEUED, queue.phaseOf(second))
        assertEquals(listOf("a", "b"), log.playing)

        queue.remove(first)
        queue.run(1_000)
        assertEquals(second, queue.state.current)
        assertEquals(PlaybackPhase.PLAYING, queue.phaseOf(second))
        assertEquals(1, players.live.size)

        queue.remove(second)
        assertTrue(players.live.isEmpty())
        assertTrue(queue.isEmpty)
    }

    @Test
    fun `stop of a waiting alarm does not interrupt the current one`() {
        queue.add(request(first))
        queue.add(request(second))
        queue.run(1_000)
        queue.remove(second)
        queue.run(1_000)
        assertEquals(1, players.created.size)
        assertEquals(PlaybackPhase.PLAYING, queue.phaseOf(first))
    }

    @Test
    fun `a repeated start keeps the player and the limit`() {
        queue.add(request(first, limit = 2_000))
        queue.run(1_000)
        queue.add(request(first, effect = "again", limit = 600_000))
        queue.run(400)
        assertEquals(1, players.created.size)
        assertEquals(listOf("a", "again"), log.playing)
        queue.run(800)
        assertEquals(listOf(first), log.timeouts)
    }

    @Test
    fun `a broken file is replaced by the tone`() {
        players.brokenFile = true
        queue.add(request(first))
        queue.run(1_000)
        assertEquals(PlaybackPhase.PLAYING, queue.phaseOf(first))
        assertTrue(queue.state.usesFallbackTone)
        assertTrue(log.failed.isEmpty())
    }

    @Test
    fun `a player that starts but does not move is replaced by the tone`() {
        players.moves = false
        queue.add(request(first))
        queue.run(2_000)
        assertEquals(PlaybackPhase.REQUESTED, queue.phaseOf(first))
        assertTrue(log.playing.isEmpty())
        queue.run(2_000)
        assertEquals("tone", players.live.single().name)
        assertEquals(PlaybackPhase.PLAYING, queue.phaseOf(first))
    }

    @Test
    fun `total failure is reported once and retried`() {
        players.brokenFile = true
        players.brokenTone = true
        queue.add(request(first))
        queue.run(5_000)
        assertEquals(PlaybackPhase.FAILED, queue.phaseOf(first))
        assertEquals(listOf("a"), log.failed)
        players.brokenFile = false
        queue.run(RingQueue.RETRY_MS)
        assertEquals(PlaybackPhase.PLAYING, queue.phaseOf(first))
        assertEquals(listOf("a"), log.playing)
    }

    @Test
    fun `each alarm has its own limit`() {
        queue.add(request(first, limit = 1_000))
        queue.run(600)
        queue.add(request(second, limit = 1_000))
        queue.run(600)
        assertEquals(listOf(first), log.timeouts)
        assertNull(queue.phaseOf(first))
        queue.run(600)
        assertEquals(listOf(first, second), log.timeouts)
        assertTrue(players.live.isEmpty())
    }

    @Test
    fun `volume grows, dips for a call and is zero in the silent test`() {
        queue.add(request(first))
        queue.run(200)
        val start = players.live.single().volume
        queue.run(30_000)
        assertTrue(start in 0.1f..0.3f)
        assertEquals(1f, players.live.single().volume)
        queue.focusGain = 0.25f
        queue.run(200)
        assertEquals(0.25f, players.live.single().volume)

        listOf(PlaybackOutput.SILENT_TEST, PlaybackOutput.SILENT_RAMP).forEach { output ->
            val silent = queue(output)
            silent.add(request(second))
            silent.run(40_000)
            assertEquals(0f, players.created.last().volume)
            assertEquals(PlaybackPhase.PLAYING, silent.phaseOf(second))
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class AlarmAudioControllerTest {
    private class FakeService : PlaybackService {
        var starts = 0
        var stops = 0
        var refuses = false

        override fun start(): Boolean {
            if (!refuses) starts++
            return !refuses
        }

        override fun stop() {
            stops++
        }
    }

    private class FakeFocus : AlarmFocus {
        var held = false

        override fun request(onGain: (Float) -> Unit) {
            held = true
        }

        override fun abandon() {
            held = false
        }
    }

    private class FakeVolume : RingVolume {
        val calls = mutableListOf<String>()

        override fun onRinging(elapsedMs: Long) {
            if (calls.lastOrNull() != "ringing") calls += "ringing"
        }

        override fun onSilence() {
            calls += "silence"
        }

        override fun recover() = Unit
    }

    private val service = FakeService()
    private val volume = FakeVolume()
    private val focus = FakeFocus()
    private val log = Log()
    private lateinit var players: FakePlayers
    private val first = occ("2027-01-04", "a")
    private val second = occ("2027-01-04", "b")

    private fun request(id: OccurrenceId, effect: String = id.alarmId.value) =
        SoundRequest(id, EffectId(effect), EffectVersion(1, 0, 1), "default", 600_000)

    private fun TestScope.controller(): AlarmAudioController {
        players = FakePlayers { currentTime }
        val thread = StandardTestDispatcher(testScheduler)
        val scope: CoroutineScope = backgroundScope
        return AlarmAudioController(RingQueue(players, log) { currentTime }, service, focus, volume, log, scope, thread)
    }

    @Test
    fun `sound starts only in the foreground and everything is released after stop`() = runTest {
        val audio = controller()
        assertEquals(AudioStart.ACCEPTED, audio.start(request(first), WakeSource.EXACT_ALARM))
        advanceTimeBy(1_000)
        assertTrue(players.created.isEmpty())

        assertTrue(audio.onServiceForeground())
        advanceTimeBy(1_000)
        assertEquals(PlaybackPhase.PLAYING, audio.state.value.phases[first])
        assertTrue(focus.held)
        assertEquals(AudioStart.PLAYING, audio.start(request(first, "again"), WakeSource.SYSTEM))

        audio.stop(first)
        assertEquals(1, service.stops)
        assertTrue(players.live.isEmpty())
        assertFalse(focus.held)
        assertEquals(listOf("ringing", "silence"), volume.calls)
        assertEquals(PlaybackState(), audio.state.value)
        assertEquals(listOf("a"), log.playing)
    }

    @Test
    fun `boot cannot start the service but may join a running sound`() = runTest {
        val audio = controller()
        assertEquals(AudioStart.NEEDS_EXACT_ALARM, audio.start(request(first), WakeSource.BOOT))
        assertEquals(0, service.starts)
        audio.start(request(first), WakeSource.EXACT_ALARM)
        audio.onServiceForeground()
        advanceTimeBy(1_000)
        assertEquals(AudioStart.ACCEPTED, audio.start(request(second), WakeSource.BOOT))
        audio.stop(first)
        assertEquals(0, service.stops)
        assertEquals(listOf("ringing"), volume.calls)
        advanceTimeBy(1_000)
        assertEquals(second, audio.state.value.current)
    }

    @Test
    fun `a refused service is a failure, not a loop`() = runTest {
        val audio = controller()
        service.refuses = true
        assertEquals(AudioStart.FAILED, audio.start(request(first), WakeSource.EXACT_ALARM))
        assertTrue(audio.state.value.phases.isEmpty())
    }

    @Test
    fun `a killed service reports the lost sounds`() = runTest {
        val audio = controller()
        audio.start(request(first), WakeSource.EXACT_ALARM)
        audio.onServiceForeground()
        advanceTimeBy(1_000)
        audio.onServiceDestroyed()
        assertEquals(listOf("a"), log.failed)
        assertTrue(players.live.isEmpty())
    }

    @Test
    fun `a late destroy of the old service does not drop the next sound`() = runTest {
        val audio = controller()
        audio.start(request(first), WakeSource.EXACT_ALARM)
        audio.onServiceForeground()
        audio.stop(first)
        audio.start(request(second), WakeSource.EXACT_ALARM)
        audio.onServiceDestroyed()
        audio.onServiceForeground()
        advanceTimeBy(1_000)
        assertEquals(PlaybackPhase.PLAYING, audio.state.value.phases[second])
    }

    @Test
    fun `stop before the foreground does not stop the service early`() = runTest {
        val audio = controller()
        audio.start(request(first), WakeSource.EXACT_ALARM)
        audio.stop(first)
        assertEquals(0, service.stops)
        assertFalse(audio.onServiceForeground())
        audio.stopServiceIfIdle()
        assertEquals(1, service.stops)
    }
}
