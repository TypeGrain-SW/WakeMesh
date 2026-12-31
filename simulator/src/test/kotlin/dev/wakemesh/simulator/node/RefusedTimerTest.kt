package dev.wakemesh.simulator.node

import dev.wakemesh.domain.model.ArmFailure
import dev.wakemesh.domain.model.ArmState
import dev.wakemesh.domain.model.Authority
import dev.wakemesh.domain.model.Input
import dev.wakemesh.simulator.World
import dev.wakemesh.simulator.WorldSettings
import dev.wakemesh.simulator.check.InvariantChecker
import dev.wakemesh.simulator.net.Station
import dev.wakemesh.simulator.scenario.Step
import dev.wakemesh.simulator.scenario.alarmSpec
import dev.wakemesh.simulator.scenario.at
import dev.wakemesh.simulator.trace.Trace
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Test

class RefusedTimerTest {
    @Test
    fun `a refused system timer is never shown as ready`() {
        val world = World(WorldSettings(at("2026-12-30T21:59:00")), seed = 1, Trace(false))
        val checker = InvariantChecker(world)
        world.observer = checker
        world.start()
        world.node(Station.B).scheduler.failure = ArmFailure.EXACT_ALARM_DENIED

        world.node(Station.P).userAction(Authority.AUTHORIZED) { Input.UpsertAlarm(it, alarmSpec(Step.SetAlarm(42, "07:00"))) }
        world.loop.runTo(at("2026-12-30T22:10:00"))

        val seen = world.node(Station.P).state.occurrences.values.minBy { it.baseUtcMs }.targets
        assertNotEquals(ArmState.ARMED, seen.getValue(Station.B.id).armState)
        assertEquals(ArmState.ARMED, seen.getValue(Station.O.id).armState)
        assertEquals(emptyList<Any>(), checker.violations)
    }
}
