package dev.wakemesh.simulator.mapping

import dev.wakemesh.domain.engine.Limits
import dev.wakemesh.domain.engine.WakeEngine
import dev.wakemesh.domain.model.Authority
import dev.wakemesh.domain.model.Household
import dev.wakemesh.domain.model.Input
import dev.wakemesh.domain.model.MessageId
import dev.wakemesh.domain.model.OccurrenceId
import dev.wakemesh.domain.model.Origin
import dev.wakemesh.domain.model.ReconcileReason
import dev.wakemesh.domain.model.State
import dev.wakemesh.domain.model.TimeSample
import dev.wakemesh.protocol.v1.Occurrence
import dev.wakemesh.simulator.World
import dev.wakemesh.simulator.net.Station
import dev.wakemesh.simulator.scenario.Step
import dev.wakemesh.simulator.scenario.alarmSpec
import dev.wakemesh.simulator.scenario.at
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.LocalDate

class SnapshotMappingTest {
    private val engine = WakeEngine()
    private val start = at("2026-12-30T22:00:00")
    private val household = Household(Station.P.id, 1, Station.entries.map { it.id }.toSet())

    private fun State.reduce(input: Input, day: Int): State =
        engine.reduce(this, input, TimeSample(start + day * DAY_MS, day * DAY_MS, "boot")).state

    private fun local(name: String) = Origin.Local(Authority.AUTHORIZED, MessageId(name))

    private fun labels(state: State, day: Int): List<Occurrence> =
        state.toSnapshotRecords(start + day * DAY_MS).single { it.hasAlarm() }.alarm.occurrencesList

    @Test
    fun `an old daily plan keeps its future labels and drops the oldest ones`() {
        var state = State(Station.P.id, household)
            .reduce(Input.UpsertAlarm(local("plan"), alarmSpec(Step.SetAlarm(42, "07:00", weekdays = (1..7).toList()))), day = 0)
        for (day in 1..40) state = state.reduce(Input.Reconcile(ReconcileReason.PERIODIC), day)
        val skipped = LocalDate.parse("2027-02-20")
        state = state.reduce(Input.SkipOccurrence(local("skip"), OccurrenceId(World.alarmId(1), skipped), 43, true), day = 40)

        val dates = labels(state, day = 40).map { checkNotNull(OccurrenceId.parse(it.occurrenceId)).date }

        assertEquals(Limits.MAX_STAMPS, dates.size)
        assertEquals(dates.sorted(), dates)
        // The evening of 08.02.2027: thirteen days are planned ahead, and the skipped one lies even further.
        val today = LocalDate.parse("2027-02-08")
        assertTrue(dates.containsAll((1L..13L).map(today::plusDays) - skipped + skipped), dates.toString())
        assertTrue(today in dates, "the last past dates are kept: $dates")
    }

    private companion object {
        const val DAY_MS = 86_400_000L
    }
}
