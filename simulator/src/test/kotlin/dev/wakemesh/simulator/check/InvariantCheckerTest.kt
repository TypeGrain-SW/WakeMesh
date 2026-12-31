package dev.wakemesh.simulator.check

import dev.wakemesh.domain.engine.Engine
import dev.wakemesh.domain.engine.WakeEngine
import dev.wakemesh.domain.model.Effect
import dev.wakemesh.domain.model.EffectId
import dev.wakemesh.domain.model.Input
import dev.wakemesh.domain.model.MessageId
import dev.wakemesh.domain.model.Outbound
import dev.wakemesh.domain.model.PresenceRule
import dev.wakemesh.domain.model.PresenceRule.ALWAYS
import dev.wakemesh.domain.model.PresenceRule.AWAY_ONLY
import dev.wakemesh.domain.model.PresenceRule.HOME_ONLY
import dev.wakemesh.domain.model.PresenceStatus
import dev.wakemesh.domain.model.PresenceStatus.AWAY_CONFIRMED
import dev.wakemesh.domain.model.PresenceStatus.HOME_CONFIRMED
import dev.wakemesh.domain.model.PresenceStatus.HOME_PROBABLE
import dev.wakemesh.domain.model.State
import dev.wakemesh.domain.model.TimeSample
import dev.wakemesh.domain.model.Transition
import dev.wakemesh.domain.model.UnknownPolicy
import dev.wakemesh.simulator.net.Station
import dev.wakemesh.simulator.scenario.AcceptanceScenarios
import dev.wakemesh.simulator.scenario.ScenarioRunner
import dev.wakemesh.simulator.scenario.at
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The checker must notice engines that are wrong on purpose. */
class InvariantCheckerTest {
    private val engine = WakeEngine()

    private fun brokenEngine(step: (State, Input, TimeSample) -> Transition) = object : Engine {
        override fun reduce(state: State, input: Input, now: TimeSample): Transition = step(state, input, now)
    }

    private fun violations(scenario: String, broken: Engine): List<Violation> =
        ScenarioRunner(AcceptanceScenarios.all.first { it.name == scenario }, seed = 42, broken).run().violations

    @Test
    fun `the presence table is the one of the RFC`() {
        val decided = mapOf(
            (HOME_ONLY to HOME_CONFIRMED) to true, (HOME_ONLY to HOME_PROBABLE) to true, (HOME_ONLY to AWAY_CONFIRMED) to false,
            (AWAY_ONLY to AWAY_CONFIRMED) to true, (AWAY_ONLY to HOME_CONFIRMED) to false,
        )
        for (rule in PresenceRule.entries) for (status in PresenceStatus.entries) for (policy in UnknownPolicy.entries) {
            val expected = rule == ALWAYS || decided[rule to status] ?: (policy == UnknownPolicy.RING)
            assertEquals(expected, ExpectedPlan.mustRing(rule, policy, status), "$rule $status $policy")
        }
    }

    @Test
    fun `a ring instead of the required silence is noticed`() {
        val deafToPresence = brokenEngine { state, input, now ->
            val targets = (input as? Input.UpsertAlarm)?.spec?.targets?.map { it.copy(presence = ALWAYS) }
            val changed = if (targets != null && state.self == Station.B.id) input.copy(spec = input.spec.copy(targets = targets)) else input
            engine.reduce(state, changed, now)
        }
        for (scenario in listOf("away-only-at-home", "silent-when-unknown", "t12-confirmed-exit")) {
            val found = violations(scenario, deafToPresence)
            assertTrue(found.any { it.rule == "R6" && it.node == "B" && "must be silent" in it.text }, "$scenario: $found")
        }
    }

    @Test
    fun `a report of a later round without its sound is noticed`() {
        // The first round has rung, so only the round tells that this report is false.
        val boastful = brokenEngine { state, input, now ->
            val transition = engine.reduce(state, input, now)
            val sound = transition.effects.filterIsInstance<Effect.StartAudio>().firstOrNull { it.version.round == 1 }
            if (state.self != Station.B.id || sound == null) return@brokenEngine transition
            val message = Outbound.Triggered(sound.occurrenceId, sound.version.planRevision, sound.version.round)
            val id = MessageId("00000000-0000-4000-8000-000000000001")
            val report = Effect.Broadcast(EffectId("send/$id"), sound.version, id, setOf(Station.P.id), message)
            val changed = transition.state.copy(pendingEffects = transition.state.pendingEffects - sound.id + (report.id to report))
            transition.copy(state = changed, effects = transition.effects - sound + report)
        }
        val found = violations("t03-duplicate-snooze", boastful)
        assertTrue(found.any { it.rule == "R5" && it.node == "B" && "round 1" in it.text }, found.toString())
    }

    @Test
    fun `a missing ring after the first horizon is noticed`() {
        val silentLater = brokenEngine { state, input, now ->
            val transition = engine.reduce(state, input, now)
            val broken = state.self == Station.B.id && now.utcMs > at("2027-01-20T00:00:00")
            if (broken) transition.copy(effects = transition.effects.filter { it !is Effect.StartAudio }) else transition
        }
        val found = violations("long-plan", silentLater)
        assertTrue(found.any { it.rule == "R1" && it.node == "B" && "2027-01-20" in it.text }, found.toString())
    }
}
