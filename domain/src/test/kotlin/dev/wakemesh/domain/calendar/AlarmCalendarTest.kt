package dev.wakemesh.domain.calendar

import dev.wakemesh.domain.model.AlarmId
import dev.wakemesh.domain.model.AlarmSpec
import dev.wakemesh.domain.model.AlarmTarget
import dev.wakemesh.domain.model.DeviceId
import dev.wakemesh.domain.model.OccurrenceId
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class AlarmCalendarTest {
    private val jerusalem = ZoneId.of("Asia/Jerusalem")
    private val workdays = listOf(7, 1, 2, 3, 4).map(DayOfWeek::of).toSet()

    private fun spec(
        time: String,
        zone: ZoneId = jerusalem,
        weekdays: Set<DayOfWeek> = workdays,
        oneShot: LocalDate? = null,
    ) = AlarmSpec(
        alarmId = AlarmId("a"),
        revision = 1,
        writerId = DeviceId("P"),
        zoneId = zone,
        localTime = LocalTime.parse(time),
        targets = listOf(AlarmTarget(DeviceId("P"))),
        weekdays = if (oneShot == null) weekdays else emptySet(),
        oneShotDate = oneShot,
    )

    private fun ms(utc: String) = Instant.parse(utc).toEpochMilli()

    @Test
    fun `reference date has the UTC value from the RFC`() {
        val base = AlarmCalendar.baseUtcMs(spec("07:11"), LocalDate.parse("2026-12-31"))
        assertEquals(1_798_693_860_000L, base)
    }

    @Test
    fun `fourteen days hold only scheduled ISO weekdays`() {
        val dates = AlarmCalendar.materialize(spec("07:00"), ms("2026-12-30T20:00:00Z"), 14).map { it.date.toString() }
        assertEquals(
            listOf(
                "2026-12-31", "2027-01-03", "2027-01-04", "2027-01-05", "2027-01-06",
                "2027-01-07", "2027-01-10", "2027-01-11", "2027-01-12",
            ),
            dates,
        )
    }

    @Test
    fun `spring gap moves to the first valid minute`() {
        val gapDay = LocalDate.parse("2026-03-27")
        val everyDay = DayOfWeek.entries.toSet()
        val base = AlarmCalendar.baseUtcMs(spec("02:30", weekdays = everyDay), gapDay)
        assertEquals(ms("2026-03-27T00:00:00Z"), base)
        assertEquals("03:00", Instant.ofEpochMilli(base).atZone(jerusalem).toLocalTime().toString())
        assertEquals(ms("2026-03-26T00:30:00Z"), AlarmCalendar.baseUtcMs(spec("02:30"), gapDay.minusDays(1)))
    }

    @Test
    fun `autumn overlap uses the earlier offset once`() {
        val overlapDay = LocalDate.parse("2026-10-25")
        val spec = spec("01:30")
        assertEquals(ms("2026-10-24T22:30:00Z"), AlarmCalendar.baseUtcMs(spec, overlapDay))
        val planned = AlarmCalendar.materialize(spec, ms("2026-10-24T12:00:00Z"), 14)
        assertEquals(1, planned.count { it.date == overlapDay })
    }

    @Test
    fun `half hour gap is handled by the zone rules`() {
        val zone = ZoneId.of("Australia/Lord_Howe")
        val base = AlarmCalendar.baseUtcMs(spec("02:15", zone), LocalDate.parse("2026-10-04"))
        assertEquals("02:30", Instant.ofEpochMilli(base).atZone(zone).toLocalTime().toString())
    }

    @Test
    fun `one shot beyond the horizon is found as the next occurrence`() {
        val spec = spec("07:00", oneShot = LocalDate.parse("2027-03-01"))
        val now = ms("2026-12-31T00:00:00Z")
        assertEquals(emptyList<PlannedDate>(), AlarmCalendar.materialize(spec, now, 14))
        assertEquals(LocalDate.parse("2027-03-01"), AlarmCalendar.next(spec, now) { false }?.date)
        assertNull(AlarmCalendar.next(spec, ms("2027-03-02T00:00:00Z")) { false })
    }

    @Test
    fun `next skips excluded dates`() {
        val now = ms("2026-12-30T20:00:00Z")
        val next = AlarmCalendar.next(spec("07:00"), now) { it <= LocalDate.parse("2027-01-20") }
        assertEquals(LocalDate.parse("2027-01-21"), next?.date)
    }

    @Test
    fun `occurrence id round trip and malformed text`() {
        val id = OccurrenceId(AlarmId("morning-work"), LocalDate.parse("2026-12-31"))
        assertEquals("morning-work/2026-12-31", id.toString())
        assertEquals(id, OccurrenceId.parse(id.toString()))
        listOf("", "x", "/2026-12-31", "a/2026-13-01", "a/b/2026-12-31", " /2026-12-31").forEach {
            assertNull(OccurrenceId.parse(it), it)
        }
    }
}
