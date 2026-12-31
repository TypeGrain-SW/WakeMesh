package dev.wakemesh.delivery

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
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.DayOfWeek
import java.time.LocalDate

class SnapshotMappingTest {
    private val engine = WakeEngine()
    private val start = at("2026-12-30T22:00:00")
    private val household = Household(PHONE, 1, setOf(PHONE, BEDROOM, OFFICE))

    private fun State.reduce(input: Input, day: Int): State =
        engine.reduce(this, input, TimeSample(start + day * DAY_MS, day * DAY_MS, "boot")).state

    private fun local(name: String) = Origin.Local(Authority.AUTHORIZED, MessageId(name))

    private fun labels(state: State, day: Int): List<Occurrence> =
        state.toSnapshotRecords(start + day * DAY_MS).single { it.hasAlarm() }.alarm.occurrencesList

    @Test
    fun `an old daily plan keeps its future labels and drops the oldest ones`() {
        var state = State(PHONE, household)
            .reduce(Input.UpsertAlarm(local("plan"), alarmSpec(DayOfWeek.entries.toSet())), day = 0)
        for (day in 1..40) state = state.reduce(Input.Reconcile(ReconcileReason.PERIODIC), day)
        val skipped = LocalDate.parse("2027-02-20")
        state = state.reduce(Input.SkipOccurrence(local("skip"), OccurrenceId(ALARM, skipped), 43, true), day = 40)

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
