package dev.wakemesh.app.ui.common

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.time.format.TextStyle
import java.time.temporal.ChronoUnit
import java.time.temporal.WeekFields
import java.util.Locale

private const val LEFT_TO_RIGHT_ISOLATE = '\u2066'
private const val FIRST_STRONG_ISOLATE = '\u2068'
private const val POP_ISOLATE = '\u2069'
private const val DAYS_SHOWN_BY_WEEKDAY = 6L
private const val SECONDS_PER_MINUTE = 60

/** Keeps digits and IDs in reading order inside right-to-left text. */
fun isolateLtr(text: String): String = "$LEFT_TO_RIGHT_ISOLATE$text$POP_ISOLATE"

/** Isolates user or locale text whose direction is decided by its own first strong letter. */
fun isolateAuto(text: String): String = "$FIRST_STRONG_ISOLATE$text$POP_ISOLATE"

/** Everything that decides how a moment looks. Built once per screen from the system settings. */
data class TimeStyle(val zone: ZoneId, val locale: Locale, val is24Hour: Boolean)

/** Hours and minutes, never seconds, for example 07:00 or 7:00 AM. */
fun formatTime(time: LocalTime, style: TimeStyle): String {
    if (style.is24Hour) return isolateLtr(DateTimeFormatter.ofPattern("HH:mm", style.locale).format(time))
    return isolateAuto(DateTimeFormatter.ofPattern("h:mm a", style.locale).format(time))
}

fun formatDate(date: LocalDate, locale: Locale): String =
    isolateAuto(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale).format(date))

fun formatFullDate(date: LocalDate, locale: Locale): String =
    isolateAuto(DateTimeFormatter.ofLocalizedDate(FormatStyle.FULL).withLocale(locale).format(date))

/** Adds the weekday or the date only when the moment is not today, so "until 07:10" stays short. */
fun formatMoment(utcMs: Long, nowUtcMs: Long, style: TimeStyle): String {
    val moment = Instant.ofEpochMilli(utcMs).atZone(style.zone)
    val today = Instant.ofEpochMilli(nowUtcMs).atZone(style.zone).toLocalDate()
    val time = formatTime(moment.toLocalTime(), style)
    val date = moment.toLocalDate()
    return when (ChronoUnit.DAYS.between(today, date)) {
        0L -> time
        in 1L..DAYS_SHOWN_BY_WEEKDAY -> "${dayName(date.dayOfWeek, style.locale, TextStyle.SHORT_STANDALONE)} $time"
        else -> "${formatDate(date, style.locale)} $time"
    }
}

fun dayName(day: DayOfWeek, locale: Locale, textStyle: TextStyle): String = day.getDisplayName(textStyle, locale)

/** ISO days 1..7 ordered from the first day of the week of the locale. */
fun orderedIsoDays(locale: Locale): List<Int> {
    val first = WeekFields.of(withRegion(locale)).firstDayOfWeek
    return List(DayOfWeek.entries.size) { first.plus(it.toLong()).value }
}

/** A per-app language may come without a region, and week data exists only for regions. */
private fun withRegion(locale: Locale): Locale {
    if (locale.country.isNotEmpty()) return locale
    val region = when (locale.language) {
        "iw", "he" -> "IL"
        "ru" -> "RU"
        else -> return locale
    }
    return Locale.Builder().setLocale(locale).setRegion(region).build()
}

data class MinutesAndSeconds(val minutes: Int, val seconds: Int)

/** Splits without rounding: a wrong snooze length on a button would be a false promise. */
fun splitSeconds(totalSec: Int): MinutesAndSeconds =
    MinutesAndSeconds(totalSec / SECONDS_PER_MINUTE, totalSec % SECONDS_PER_MINUTE)
