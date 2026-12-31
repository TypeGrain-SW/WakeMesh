package dev.wakemesh.domain.engine

import dev.wakemesh.domain.model.DeviceId
import dev.wakemesh.domain.model.Input
import dev.wakemesh.domain.model.OccurrenceId
import dev.wakemesh.domain.model.Phase
import dev.wakemesh.domain.model.SnoozeVector
import kotlin.random.Random
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** 10 000 seeded sets of Stop and Snooze delivered twice in different order with duplicates. */
class DeliveryPropertyTest {
    private val ids = listOf(occ("2026-12-31", "first"), occ("2026-12-31", "second"))

    @Test
    fun `delivery order and duplicates do not change the outcome`() {
        val prepared = TestNode(O, FakeClock(at("2026-12-30T22:00:00")))
        ids.forEach {
            val spec = workAlarm(id = it.alarmId.value)
            prepared.apply(Input.UpsertAlarm(remote(P, "plan-${it.alarmId}", prepared.clock.utcMs), spec))
        }
        val outcomes = HashMap<Phase, Int>()
        repeat(SEQUENCES) { seed ->
            val random = Random(seed)
            val time = at("2026-12-31T07:01:00") + random.nextLong(9 * 60_000L)
            val actions = List(random.nextInt(1, 7)) { action(random, it, time) }
            val first = deliver(prepared, random, actions, time, seed)
            val second = deliver(prepared, random, actions, time, seed)
            assertEquals(ids.map { summary(first, it) }, ids.map { summary(second, it) }, "seed $seed")
            ids.forEach { id ->
                val stopped = actions.any { it is Input.RemoteStop && it.occurrenceId == id }
                assertEquals(stopped, first.phase(id) == Phase.DISMISSED, "seed $seed: only its own Stop ends $id")
                outcomes.merge(first.phase(id), 1, Int::plus)
            }
        }
        // The generator must reach all interesting outcomes, otherwise the property is empty.
        assertTrue(outcomes.keys.containsAll(setOf(Phase.DISMISSED, Phase.SNOOZED, Phase.RINGING)), "$outcomes")
    }

    private fun action(random: Random, index: Int, time: Long): Input {
        val sender = if (random.nextBoolean()) P else B
        val id = ids.random(random)
        // Fixed small numbers of IDs also produce equal rounds and equal times.
        val origin = remote(sender, "action-$index", time)
        if (random.nextInt(4) == 0) return Input.RemoteStop(origin, id, 42, random.nextInt(4))
        val resume = time + random.nextInt(-8, 16) * 60_000L
        return Input.RemoteSnooze(origin, id, 42, random.nextInt(1, 4), maxOf(resume, at("2026-12-31T07:00:00")))
    }

    private fun deliver(prepared: TestNode, random: Random, actions: List<Input>, time: Long, seed: Int): TestNode {
        val node = prepared.fork()
        node.runTo(time)
        val copies = actions + actions.filter { random.nextBoolean() }
        val stopped = HashSet<OccurrenceId>()
        for (input in copies.shuffled(random)) {
            val other = ids.associateWith { node.state.occurrences.getValue(it) }
            node.apply(input)
            val touched = touched(input)
            if (input is Input.RemoteStop) stopped += touched
            (ids - touched).forEach { assertEquals(other[it], node.occurrence(it), "seed $seed: foreign alarm") }
            assertStopped(node, stopped, seed)
        }
        return node
    }

    private fun touched(input: Input): OccurrenceId = when (input) {
        is Input.RemoteStop -> input.occurrenceId
        is Input.RemoteSnooze -> input.occurrenceId
        else -> error("unexpected $input")
    }

    private fun assertStopped(node: TestNode, stopped: Set<OccurrenceId>, seed: Int) = stopped.forEach {
        assertTrue(it !in node.playing && node.timersOf(it).isEmpty(), "seed $seed: sound or timer after Stop of $it")
        assertEquals(Phase.DISMISSED, node.phase(it), "seed $seed")
    }

    private data class Summary(val phase: Phase, val by: DeviceId?, val snooze: SnoozeVector?, val timers: List<Long>)

    /** The snooze register of a stopped occurrence has no meaning and is not compared. */
    private fun summary(node: TestNode, id: OccurrenceId): Summary {
        val occurrence = node.occurrence(id)
        val snooze = occurrence.snooze.takeIf { occurrence.phase != Phase.DISMISSED }
        return Summary(occurrence.phase, occurrence.dismissal?.senderId, snooze, node.timersOf(id))
    }

    private companion object {
        const val SEQUENCES = 10_000
    }
}
