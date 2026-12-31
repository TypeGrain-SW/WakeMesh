package dev.wakemesh.app.ui.common

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.TextStyle
import java.util.Locale

class TimeTextTest {
    private val zone = ZoneId.of("Asia/Jerusalem")
    private val hebrew = Locale.forLanguageTag("he-IL")
    private val russian = Locale.forLanguageTag("ru-RU")
    private val style24 = TimeStyle(zone, russian, is24Hour = true)

    private fun plain(text: String) =
        text.filterNot { it in "\u2066\u2068\u2069" }.replace('\u202f', ' ').replace('\u00a0', ' ')

    private fun utcMs(date: LocalDate, hour: Int, minute: Int) =
        ZonedDateTime.of(date, LocalTime.of(hour, minute), zone).toInstant().toEpochMilli()

    @Test
    fun `24 hour time has two digit hours and no seconds in every locale`() {
        listOf(Locale.US, russian, hebrew).forEach {
            assertEquals("07:05", plain(formatTime(LocalTime.of(7, 5, 59), TimeStyle(zone, it, true))))
        }
    }

    @Test
    fun `12 hour time tells midnight from noon`() {
        val style = TimeStyle(zone, Locale.US, is24Hour = false)

        assertEquals("12:00 AM", plain(formatTime(LocalTime.MIDNIGHT, style)))
        assertEquals("12:00 PM", plain(formatTime(LocalTime.NOON, style)))
    }

    @Test
    fun `time is isolated so that right to left text cannot reorder it`() {
        val text = formatTime(LocalTime.of(7, 0), TimeStyle(zone, hebrew, true))

        assertEquals('\u2066', text.first())
        assertEquals('\u2069', text.last())
    }

    @Test
    fun `moment names the day only when it is not today`() {
        val today = LocalDate.of(2026, 12, 30)
        val now = utcMs(today, 23, 55)

        assertEquals("23:59", plain(formatMoment(utcMs(today, 23, 59), now, style24)))
        val tomorrow = plain(formatMoment(utcMs(today.plusDays(1), 0, 5), now, style24))
        assertEquals("${dayName(DayOfWeek.THURSDAY, russian, TextStyle.SHORT_STANDALONE)} 00:05", tomorrow)
        assertTrue(plain(formatMoment(utcMs(today.minusDays(2), 7, 0), now, style24)).contains("2026"))
    }

    @Test
    fun `week starts by region, also for a language without a region`() {
        assertEquals(listOf(7, 1, 2, 3, 4, 5, 6), orderedIsoDays(hebrew))
        assertEquals(7, orderedIsoDays(Locale.forLanguageTag("he")).first())
        assertEquals(1, orderedIsoDays(Locale.forLanguageTag("ru")).first())
        assertEquals(7, orderedIsoDays(Locale.forLanguageTag("ru-IL")).first())
        assertEquals(7, orderedIsoDays(Locale.US).first())
        assertEquals(1, orderedIsoDays(Locale.UK).first())
    }

    @Test
    fun `seconds are split and never rounded`() {
        assertEquals(MinutesAndSeconds(10, 0), splitSeconds(600))
        assertEquals(MinutesAndSeconds(1, 30), splitSeconds(90))
        assertEquals(MinutesAndSeconds(0, 30), splitSeconds(30))
    }

    @Test
    fun `burn in shift is rare, bounded and changes over time`() {
        val period = 10 * 60_000L
        assertEquals(burnInShift(0), burnInShift(period - 1))
        assertNotEquals(burnInShift(0), burnInShift(period))
        val all = (0 until 20L).map { burnInShift(it * period) }
        assertFalse(all.any { it.xDp !in -MAX_SHIFT_DP..MAX_SHIFT_DP || it.yDp !in -MAX_SHIFT_DP..MAX_SHIFT_DP })
    }
}
