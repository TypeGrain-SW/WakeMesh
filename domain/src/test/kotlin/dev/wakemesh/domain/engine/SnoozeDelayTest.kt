package dev.wakemesh.domain.engine

import dev.wakemesh.domain.model.AlarmTarget
import dev.wakemesh.domain.model.Authority
import dev.wakemesh.domain.model.DeviceId
import dev.wakemesh.domain.model.Input
import dev.wakemesh.domain.model.Outbound
import dev.wakemesh.domain.model.Reason
import dev.wakemesh.domain.model.ResultCode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Snooze rings exactly after the chosen time on the device where it was pressed (issue 88). O is 5 minutes late. */
class SnoozeDelayTest {
    private val today = occ("2026-12-31")

    private fun clock(time: String) = at("2026-12-31T$time")

    private fun mesh(offsets: Map<DeviceId, Int> = mapOf(P to 0, B to 0, O to 300)) = TestMesh(at("2026-12-30T22:00:00")).apply {
        val spec = workAlarm().copy(targets = offsets.map { (device, offset) -> AlarmTarget(device, offset) })
        assertEquals(ResultCode.APPLIED, p.apply(Input.UpsertAlarm(local("create"), spec)).reply.code)
        deliver()
    }

    private fun TestMesh.snooze(device: DeviceId, message: String, seconds: Int = 600) =
        nodes.getValue(device).apply(Input.LocalSnooze(local(message, Authority.PUBLIC), today, seconds)).reply.also { deliver() }

    private fun TestMesh.timers() = listOf(p, b, o).map { it.timersOf(today).singleOrNull() }

    @Test
    fun `a delayed station rings on time and the others not before it`() {
        val mesh = mesh()
        mesh.runTo(clock("07:05:00"))
        assertEquals(ResultCode.APPLIED, mesh.snooze(O, "s").code)
        assertEquals(List(3) { clock("07:15:00") }, mesh.timers())
        mesh.runTo(clock("07:15:00"))
        assertTrue(listOf(mesh.p, mesh.b, mesh.o).all { it.playing == setOf(today) })
    }

    @Test
    fun `the main device keeps the reserve behind it`() {
        val mesh = mesh()
        mesh.runTo(clock("07:01:00"))
        mesh.snooze(B, "s")
        assertEquals(listOf(clock("07:11:00"), clock("07:11:00"), clock("07:16:00")), mesh.timers())
    }

    @Test
    fun `every snooze counts from the device where it was pressed`() {
        val mesh = mesh()
        mesh.runTo(clock("07:05:00"))
        mesh.snooze(O, "first")
        mesh.runTo(clock("07:15:00"))
        mesh.snooze(B, "second")
        assertEquals(listOf(clock("07:25:00"), clock("07:25:00"), clock("07:30:00")), mesh.timers())
        mesh.runTo(clock("07:30:00"))
        mesh.snooze(O, "third")
        assertEquals(List(3) { clock("07:40:00") }, mesh.timers())
    }

    @Test
    fun `a station that rings alone keeps its promise`() {
        val mesh = mesh(mapOf(O to 1_800))
        mesh.runTo(clock("07:30:00"))
        mesh.snooze(O, "s")
        assertEquals(listOf(clock("07:40:00")), mesh.o.timersOf(today))
        assertEquals(clock("07:40:00"), mesh.p.occurrence(today).targets.getValue(O).triggerUtcMs)
    }

    @Test
    fun `a device without an own ring postpones the first target by the chosen time`() {
        val mesh = mesh(mapOf(B to 600, O to 1_800))
        mesh.runTo(clock("07:10:00"))
        val reply = mesh.p.apply(Input.LocalSnooze(local("s"), today, 300)).reply
        mesh.deliver()
        assertEquals(ResultCode.APPLIED, reply.code)
        assertEquals(listOf(clock("07:15:00")), mesh.b.timersOf(today))
        assertEquals(listOf(clock("07:35:00")), mesh.o.timersOf(today))
    }

    @Test
    fun `the window of two hours is counted by the last ring`() {
        val mesh = mesh(mapOf(B to 0, O to 7_200 - 600))
        mesh.runTo(clock("08:50:00"))
        // Nobody rings later than the station itself: 09:00 is the last moment of the window.
        assertEquals(Reason.OUT_OF_WINDOW, mesh.snooze(O, "over", 601).reason)
        assertEquals(ResultCode.APPLIED, mesh.snooze(O, "last", 600).code)
        assertEquals(listOf(clock("09:00:00")), mesh.o.timersOf(today))

        val other = mesh(mapOf(B to 0, O to 7_200 - 600))
        other.runTo(clock("07:01:00"))
        assertEquals(Reason.OUT_OF_WINDOW, other.snooze(B, "main", 600).reason)
        assertEquals(ResultCode.APPLIED, other.snooze(B, "short", 540).code)
        assertEquals(listOf(clock("09:00:00")), other.o.timersOf(today))
    }

    @Test
    fun `concurrent snoozes with one end give the same plan in any order`() {
        fun station(vararg order: Int): TestNode {
            val node = TestNode(O, FakeClock(at("2026-12-30T22:00:00")))
            node.apply(Input.UpsertAlarm(remote(P, "plan", node.clock.utcMs), workAlarm()))
            node.runTo(clock("07:01:00"))
            order.forEach {
                node.apply(Input.RemoteSnooze(remote(B, "s${999 - it}", node.clock.utcMs), today, 42, 1, clock("07:11:00"), it))
            }
            return node
        }
        assertEquals(listOf(clock("07:11:00")), station(0, 300).timersOf(today))
        assertEquals(listOf(clock("07:11:00")), station(300, 0).timersOf(today))
    }

    @Test
    fun `the message carries the delay that the others count from`() {
        val mesh = mesh()
        mesh.runTo(clock("07:05:00"))
        mesh.snooze(O, "s")
        val message = mesh.o.sent.map { it.message }.filterIsInstance<Outbound.Snooze>().single()
        assertEquals(Outbound.Snooze(today, 42, 1, clock("07:15:00"), 300), message)
    }
}
