package dev.wakemesh.app.ui.schedule

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

class AlarmDraftTest {
    private val stations = setOf("b", "o")
    private val now = ZonedDateTime.of(2026, 12, 31, 7, 0, 0, 0, ZoneId.of("Asia/Jerusalem"))
    private val valid = AlarmDraft(isoDays = setOf(7, 1), targets = mapOf("b" to 0, "o" to 300))

    private fun errors(draft: AlarmDraft) = validateDraft(draft, stations, now)

    @Test
    fun `complete weekly draft is valid`() = assertEquals(emptySet<DraftError>(), errors(valid))

    @Test
    fun `weekly draft needs ISO days`() {
        assertEquals(setOf(DraftError.NO_DAYS), errors(valid.copy(isoDays = emptySet())))
        assertEquals(setOf(DraftError.INVALID_DAY), errors(valid.copy(isoDays = setOf(0))))
    }

    @Test
    fun `one shot must be in the future unless the alarm is off`() {
        val once = valid.copy(repeat = RepeatMode.ONCE, time = LocalTime.of(7, 0))
        val today = LocalDate.of(2026, 12, 31)

        assertEquals(setOf(DraftError.NO_DATE), errors(once))
        assertEquals(setOf(DraftError.IN_PAST), errors(once.copy(oneShotDate = today)))
        assertEquals(emptySet<DraftError>(), errors(once.copy(oneShotDate = today, time = LocalTime.of(7, 1))))
        assertEquals(emptySet<DraftError>(), errors(once.copy(oneShotDate = today, enabled = false)))
    }

    @Test
    fun `targets must exist and have a delay in range`() {
        assertEquals(setOf(DraftError.NO_TARGETS), errors(valid.copy(targets = emptyMap())))
        assertEquals(setOf(DraftError.UNKNOWN_TARGET), errors(valid.copy(targets = mapOf("gone" to 0))))
        assertEquals(setOf(DraftError.DELAY_RANGE), errors(valid.copy(targets = mapOf("b" to -1))))
        assertEquals(setOf(DraftError.DELAY_RANGE), errors(valid.copy(targets = mapOf("b" to MAX_DELAY_SEC + 1))))
    }

    @Test
    fun `snooze and label have limits`() {
        assertEquals(setOf(DraftError.SNOOZE_RANGE), errors(valid.copy(snoozeSec = 0)))
        // RFC 7 and WM/1 allow at most 15 minutes.
        assertEquals(emptySet<DraftError>(), errors(valid.copy(snoozeSec = 15 * 60)))
        assertEquals(setOf(DraftError.SNOOZE_RANGE), errors(valid.copy(snoozeSec = 15 * 60 + 1)))
        assertEquals(setOf(DraftError.LABEL_TOO_LONG), errors(valid.copy(label = "x".repeat(MAX_LABEL_LENGTH + 1))))
    }

    @Test
    fun `values of the unused repeat mode do not reach Core`() {
        val both = valid.copy(oneShotDate = LocalDate.of(2027, 1, 1), label = " Work ")

        assertEquals(valid.copy(label = "Work"), both.normalized())
        assertEquals(emptySet<Int>(), both.copy(repeat = RepeatMode.ONCE).normalized().isoDays)
    }

    @Test
    fun `only targets can be silent, and the alarm rings nowhere when all of them are`() {
        val draft = valid.copy(homeOnly = setOf("b", "gone"))
        assertEquals(setOf("b"), draft.normalized().homeOnly)
        assertEquals(false, draft.isSilentWhenAway)
        assertEquals(true, draft.copy(homeOnly = setOf("b", "o")).isSilentWhenAway)
        assertEquals(false, draft.copy(targets = emptyMap()).isSilentWhenAway)
    }

    @Test
    fun `steps land on whole minutes and stay in range`() {
        val range = 0..MAX_DELAY_SEC
        assertEquals(120, stepSeconds(90, up = true, range))
        assertEquals(60, stepSeconds(90, up = false, range))
        assertEquals(60, stepSeconds(120, up = false, range))
        assertEquals(0, stepSeconds(0, up = false, range))
        assertEquals(MAX_DELAY_SEC, stepSeconds(MAX_DELAY_SEC, up = true, range))
    }
}
