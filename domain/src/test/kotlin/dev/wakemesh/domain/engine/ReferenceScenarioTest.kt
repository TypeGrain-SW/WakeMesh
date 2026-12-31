package dev.wakemesh.domain.engine

import dev.wakemesh.domain.model.ArmState
import dev.wakemesh.domain.model.Authority
import dev.wakemesh.domain.model.Input
import dev.wakemesh.domain.model.Outbound
import dev.wakemesh.domain.model.Phase
import dev.wakemesh.domain.model.ReconcileReason
import dev.wakemesh.domain.model.ResultCode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** ORCHESTRATOR section 3, second demonstration; T02, T03, T04 in the pure part. */
class ReferenceScenarioTest {
    private val today = occ("2026-12-31")
    private val next = occ("2027-01-03")
    private val mesh = TestMesh(at("2026-12-30T22:00:00"))

    private fun planned(): TestMesh = mesh.apply {
        assertEquals(ResultCode.APPLIED, p.apply(Input.UpsertAlarm(local("create"), workAlarm())).reply.code)
        deliver()
    }

    private fun snoozedAt0701() {
        planned()
        mesh.offline += P
        mesh.runTo(at("2026-12-31T07:01:00"), off = setOf(P))
        assertEquals(setOf(today), mesh.b.playing)
        mesh.b.apply(Input.LocalSnooze(local("snooze-1", Authority.PUBLIC), today, 600))
    }

    @Test
    fun `P sees real ARMED receipts for the exact plan`() {
        planned()
        val targets = mesh.p.occurrence(today).targets
        assertTrue(targets.values.all { it.armState == ArmState.ARMED })
        assertEquals(at("2026-12-31T07:00:00"), targets.getValue(B).triggerUtcMs)
        assertEquals(at("2026-12-31T07:05:00"), targets.getValue(O).triggerUtcMs)
        assertEquals(Phase.ARMED, mesh.o.phase(today))
    }

    @Test
    fun `snooze and stop on B with a duplicated packet`() {
        snoozedAt0701()
        mesh.collect()
        val packet = mesh.inFlight.single { it.to == O && it.effect.message is Outbound.Snooze }
        assertEquals(ResultCode.APPLIED, mesh.hand(packet)!!.reply.code)
        val copy = mesh.hand(packet)!!.reply
        assertEquals(ResultCode.DUPLICATE to ResultCode.APPLIED, copy.code to copy.original)
        mesh.deliver()

        assertEquals(1_798_693_860_000L, mesh.b.trigger(today))
        assertEquals(listOf(1_798_693_860_000L), mesh.b.timersOf(today))
        assertEquals(listOf(at("2026-12-31T07:16:00")), mesh.o.timersOf(today))
        assertEquals(1, mesh.o.occurrence(today).round)

        mesh.runTo(at("2026-12-31T07:06:00"), off = setOf(P))
        assertTrue(mesh.o.rings.isEmpty() && mesh.b.playing.isEmpty())

        mesh.runTo(at("2026-12-31T07:11:00"), off = setOf(P))
        assertEquals(setOf(today), mesh.b.playing)
        mesh.b.apply(Input.LocalStop(local("stop-1", Authority.PUBLIC), today))
        mesh.deliver()

        for (station in listOf(mesh.b, mesh.o)) {
            assertEquals(Phase.DISMISSED, station.phase(today))
            assertTrue(station.playing.isEmpty() && station.timersOf(today).isEmpty())
            assertEquals(Phase.ARMED, station.phase(next))
        }
        assertEquals(listOf(at("2027-01-03T07:00:00")), mesh.b.timers.values.toList())
        assertEquals(listOf(at("2027-01-03T07:05:00")), mesh.o.timers.values.toList())
        mesh.runTo(at("2026-12-31T12:00:00"), off = setOf(P))
        assertTrue(mesh.o.rings.isEmpty())
        assertEquals(2, mesh.b.rings.size)
    }

    @Test
    fun `an old stop after P returns does not touch the next day`() {
        snoozedAt0701()
        mesh.deliver()
        mesh.runTo(at("2026-12-31T07:11:00"), off = setOf(P))
        mesh.b.apply(Input.LocalStop(local("stop-1"), today))
        mesh.deliver()

        mesh.p.reboot()
        mesh.p.clock.advanceTo(at("2027-01-02T20:00:00"))
        mesh.p.apply(Input.Reconcile(ReconcileReason.BOOT))
        assertEquals(Phase.MISSED, mesh.p.phase(today))
        mesh.offline.clear()
        mesh.deliver()

        assertEquals(Phase.DISMISSED, mesh.p.phase(today))
        assertTrue(mesh.p.rings.isEmpty())
        assertEquals(Phase.ARMED, mesh.p.phase(next))
        assertEquals(listOf(at("2027-01-03T07:00:00")), mesh.p.timersOf(next))
    }

    @Test
    fun `undelivered stop lets O ring and converges later without a new start`() {
        snoozedAt0701()
        mesh.deliver()
        mesh.runTo(at("2026-12-31T07:11:00"), off = setOf(P))
        mesh.offline += O
        mesh.b.apply(Input.LocalStop(local("stop-1"), today))
        mesh.deliver()
        assertTrue(O in mesh.b.occurrence(today).delivery!!.unconfirmed)

        mesh.runTo(at("2026-12-31T07:17:00"), off = setOf(P))
        assertEquals(listOf(today to at("2026-12-31T07:16:00")), mesh.o.rings)
        assertEquals(setOf(today), mesh.o.playing)

        mesh.offline -= O
        mesh.deliver()
        assertEquals(Phase.DISMISSED, mesh.o.phase(today))
        assertTrue(mesh.o.playing.isEmpty())
        assertTrue(O !in mesh.b.occurrence(today).delivery!!.unconfirmed)
        mesh.runTo(at("2026-12-31T10:00:00"), off = setOf(P))
        assertEquals(1, mesh.o.rings.size)
    }
}
