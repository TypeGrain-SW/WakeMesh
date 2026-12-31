package dev.wakemesh.protocol

import java.time.DateTimeException
import java.time.LocalDate
import java.time.ZoneId

// Explicit character classes: \d also matches non-ASCII digits in the Android regex engine.
private val UUID_PATTERN = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
private val DATE_PATTERN = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")
private val TIME_PATTERN = Regex("([01][0-9]|2[0-3]):[0-5][0-9]")
private val CAPABILITY_PATTERN = Regex("[a-z0-9][a-z0-9._-]{0,63}")

/** 9999-12-31T23:59:59.999Z. Keeps sums and differences of times far from overflow. */
private const val MAX_UTC_MS = 253_402_300_799_999L

// Region IDs only: offsets such as "+02:00" are not IANA zones and have no DST rules.
private val ianaZones: Set<String> by lazy { ZoneId.getAvailableZoneIds() }

internal data class OccurrenceId(val alarmId: String, val localDate: LocalDate)

internal fun isUuid(value: String): Boolean = UUID_PATTERN.matches(value)

internal fun parseDate(value: String): LocalDate? {
    if (!DATE_PATTERN.matches(value)) return null
    return try {
        LocalDate.parse(value)
    } catch (_: DateTimeException) {
        null
    }
}

internal fun parseOccurrenceId(value: String): OccurrenceId? {
    val alarmId = value.substringBefore('/', missingDelimiterValue = "")
    if (!isUuid(alarmId)) return null
    return parseDate(value.substringAfter('/'))?.let { OccurrenceId(alarmId, it) }
}

internal fun invalid(field: String, problem: String) = WireError(WireErrorCode.INVALID_FIELD, field, problem)

internal fun unsupported(field: String, problem: String) =
    WireError(WireErrorCode.UNSUPPORTED_VERSION, field, problem)

internal fun ensure(condition: Boolean, field: String, problem: String): WireError? =
    if (condition) null else invalid(field, problem)

internal fun checkUuid(value: String, field: String) =
    ensure(isUuid(value), field, "must be a canonical lowercase UUID")

internal fun checkOccurrenceId(value: String, field: String) =
    ensure(parseOccurrenceId(value) != null, field, "must be <alarm UUID>/<YYYY-MM-DD>")

// Java shows uint64 values above 2^63-1 as negative.
internal fun checkPositive(value: Long, field: String) = ensure(value > 0, field, "must be positive")

internal fun checkNotNegative(value: Long, field: String) = ensure(value >= 0, field, "is out of range")

internal fun checkRange(value: Int, range: IntRange, field: String) =
    ensure(value in range, field, "must be in $range")

internal fun checkUtcMs(value: Long, field: String) =
    ensure(value in 1..MAX_UTC_MS, field, "must be a UTC time in milliseconds")

internal fun checkLocalTime(value: String, field: String) =
    ensure(TIME_PATTERN.matches(value), field, "must be HH:MM")

internal fun checkZone(value: String, field: String) =
    ensure(value in ianaZones, field, "must be a known IANA zone")

internal fun checkCapabilities(values: List<String>, field: String): WireError? =
    ensure(values.size <= Wm1.MAX_CAPABILITIES, field, "has too many entries")
        ?: ensure(values.all { CAPABILITY_PATTERN.matches(it) }, field, "has a badly formed capability")
        ?: checkUnique(values, field)

internal fun checkUnique(values: List<*>, field: String) =
    ensure(values.toSet().size == values.size, field, "has duplicates")

internal inline fun <reified E : Enum<E>> checkKnown(value: String, field: String) =
    ensure(wireValueOrNull<E>(value) != null, field, "is not a known value")

internal inline fun <T> firstError(items: List<T>, field: String, check: (T, String) -> WireError?): WireError? {
    items.forEachIndexed { index, item ->
        check(item, "$field[$index]")?.let { return it }
    }
    return null
}
