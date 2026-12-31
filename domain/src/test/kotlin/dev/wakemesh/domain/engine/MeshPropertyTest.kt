package dev.wakemesh.domain.engine

import dev.wakemesh.domain.model.Authority
import dev.wakemesh.domain.model.DeviceId
import dev.wakemesh.domain.model.Input
import dev.wakemesh.domain.model.Outbound
import dev.wakemesh.domain.model.Phase
import dev.wakemesh.domain.model.ReconcileReason
import kotlin.random.Random
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Seeded nights of three nodes with loss of links, reordering, duplicates, crashes and reboots.
 * Checks R1 (autonomous ring), R2 (no false ARMED), R3 (Stop ends one occurrence) and R4 (convergence).
 */
class MeshPropertyTest {
    private val ids = listOf(occ("2026-12-31", "first"), occ("2026-12-31", "second"))
    private val nextIds = listOf(occ("2027-01-03", "first"), occ("2027-01-03", "second"))
    private var stops = 0
    private var autonomous = 0

    @Test
    fun `random nights keep the invariants`() {
        repeat(NIGHTS) { night(it) }
        assertTrue(stops > NIGHTS / 4, "the generator must produce stops: $stops")
        assertTrue(autonomous > NIGHTS / 20, "the generator must produce untouched occurrences: $autonomous")
    }

    private fun night(seed: Int) {
        val random = Random(seed)
        val mesh = TestMesh(at("2026-12-31T06:58:00"))
        ids.forEach { mesh.p.apply(Input.UpsertAlarm(local("plan-${it.alarmId}"), workAlarm(id = it.alarmId.value))) }
        mesh.deliver()
        repeat(random.nextInt(5, 25)) { step ->
            event(mesh, random, step)
            check(mesh, "seed $seed step $step")
        }
        val touched = ids.associateWith { id -> mesh.nodes.values.any { it.occurrence(id).delivery != null } }
        mesh.offline.clear()
        mesh.runTo(at("2026-12-31T09:30:00"))
        mesh.nodes.values.forEach { it.apply(Input.Reconcile(ReconcileReason.PERIODIC)) }
        mesh.deliver()
        check(mesh, "seed $seed end")
        converged(mesh, touched, seed)
    }

    private fun event(mesh: TestMesh, random: Random, step: Int) {
        val node = mesh.nodes.values.random(random)
        val id = ids.random(random)
        when (random.nextInt(10)) {
            0, 1, 2 -> tick(mesh, random.nextLong(4 * 60_000L))
            3 -> node.apply(Input.LocalStop(local("stop-$step", Authority.PUBLIC), id))
            4, 5 -> node.apply(Input.LocalSnooze(local("snooze-$step", Authority.PUBLIC), id, random.nextInt(1, 901)))
            6 -> if (!mesh.offline.add(node.id)) mesh.offline.remove(node.id)
            7 -> shuffleDelivery(mesh, random)
            8 -> {
                node.reboot()
                node.apply(Input.Reconcile(ReconcileReason.BOOT))
            }
            else -> {
                // The process dies right after commit: the effects of the next input are lost.
                node.executes = false
                node.apply(Input.LocalSnooze(local("crash-$step", Authority.PUBLIC), id, 60))
                node.loseProcess()
                node.executes = true
                node.apply(Input.Reconcile(ReconcileReason.PROCESS_RESTART))
            }
        }
    }

    private fun tick(mesh: TestMesh, duration: Long) {
        val target = mesh.b.clock.utcMs + duration
        mesh.nodes.values.forEach { it.runTo(target) }
        mesh.collect()
    }

    private fun shuffleDelivery(mesh: TestMesh, random: Random) {
        mesh.collect()
        val ready = mesh.inFlight.filter { it.from !in mesh.offline && it.to !in mesh.offline && random.nextBoolean() }
        mesh.inFlight.removeAll(ready)
        (ready + ready.filter { random.nextInt(3) == 0 }).shuffled(random).forEach { mesh.hand(it) }
    }

    private fun check(mesh: TestMesh, at: String) = mesh.nodes.values.forEach { node ->
        node.state.occurrences.values.forEach { occurrence ->
            val armed = node.timersOf(occurrence.id)
            when (occurrence.phase) {
                Phase.DISMISSED, Phase.TIMED_OUT, Phase.MISSED ->
                    assertTrue(armed.isEmpty() && occurrence.id !in node.playing, "$at ${node.id} $occurrence")
                Phase.ARMED, Phase.SNOOZED -> {
                    assertEquals(listOf(node.trigger(occurrence.id)), armed, "$at ${node.id} $occurrence")
                    assertTrue(occurrence.id !in node.playing, "$at ${node.id} $occurrence")
                }
                Phase.RINGING -> assertTrue(occurrence.id in node.playing, "$at ${node.id} $occurrence")
                else -> Unit
            }
        }
        nextIds.forEach { assertTrue(node.phase(it) in FUTURE, "$at ${node.id}: tomorrow is ${node.phase(it)}") }
        assertTrue(node.state.pendingEffects.isEmpty(), "$at ${node.id}: ${node.state.pendingEffects.keys}")
    }

    private fun converged(mesh: TestMesh, touched: Map<*, Boolean>, seed: Int) = ids.forEach { id ->
        val sent = mesh.nodes.values.any { node ->
            node.sent.any { (it.message as? Outbound.Stop)?.occurrenceId == id }
        }
        val phases = mesh.nodes.mapValues { it.value.phase(id) }
        if (sent) {
            stops++
            assertTrue(phases.values.all { it == Phase.DISMISSED }, "seed $seed $id $phases")
        } else {
            assertTrue(phases.values.none { it == Phase.DISMISSED }, "seed $seed $id $phases")
            assertEquals(1, mesh.nodes.values.map { it.occurrence(id).snooze }.distinct().size, "seed $seed $id")
        }
        if (touched[id] == false && !sent) {
            autonomous++
            val starts = mapOf(P to "07:00:00", B to "07:00:00", O to "07:05:00")
            starts.forEach { (device: DeviceId, time) ->
                val first = mesh.nodes.getValue(device).rings.first { it.first == id }.second
                assertEquals(at("2026-12-31T$time"), first, "seed $seed $device rings on time")
            }
        }
    }

    private companion object {
        const val NIGHTS = 3_000
        val FUTURE = setOf(Phase.PENDING_ARM, Phase.ARMED)
    }
}
