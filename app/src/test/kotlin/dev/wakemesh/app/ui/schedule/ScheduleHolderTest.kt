package dev.wakemesh.app.ui.schedule

import dev.wakemesh.runtime.core.EditResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

class ScheduleHolderTest {
    private val scope = CoroutineScope(Dispatchers.Unconfined)
    private val session = ScriptedSession()
    private val sessions = MutableStateFlow<PrivateScheduleSession?>(session)
    private val clock = Clock.fixed(Instant.parse("2026-12-31T05:00:00Z"), ZoneOffset.UTC)
    private val holder = ScheduleHolder(sessions, scope, clock)

    @AfterEach
    fun tearDown() = scope.cancel()

    private inline fun <reified T : ScheduleUi> await(crossinline condition: (T) -> Boolean = { true }): T =
        runBlocking { withTimeout(5_000) { holder.ui.first { it is T && condition(it) } as T } }

    private fun editValidDraft() {
        holder.edit("alarm-1")
        holder.change { it.copy(label = "Secret") }
        await<ScheduleUi.Editing> { it.draft.label == "Secret" }
    }

    @Test
    fun `losing the session closes the editor and drops the draft`() {
        editValidDraft()

        sessions.value = null
        await<ScheduleUi.Locked>()
        holder.change { it.copy(label = "late") }
        holder.save()
        sessions.value = session

        await<ScheduleUi.Alarms>()
        assertTrue(session.saved.isEmpty())
    }

    @Test
    fun `another session never sees the draft of the previous one`() {
        editValidDraft()

        sessions.value = ScriptedSession()

        await<ScheduleUi.Alarms>()
    }

    @Test
    fun `losing the session cancels a save in progress`() {
        editValidDraft()
        holder.save()
        await<ScheduleUi.Editing> { it.isSaving }

        sessions.value = null
        await<ScheduleUi.Locked>()

        assertTrue(session.wasCancelled)
    }

    @Test
    fun `nothing opens without a session`() {
        sessions.value = null
        await<ScheduleUi.Locked>()

        holder.create()
        holder.edit("alarm-1")

        await<ScheduleUi.Locked>()
    }

    @Test
    fun `invalid draft is not sent and errors appear only after the attempt`() {
        holder.create()
        assertTrue(await<ScheduleUi.Editing>().errors.isEmpty())

        holder.save()

        assertEquals(setOf(DraftError.NO_DAYS), await<ScheduleUi.Editing> { it.errors.isNotEmpty() }.errors)
        assertTrue(session.saved.isEmpty())
    }

    @Test
    fun `double save sends one draft and closes only after success`() {
        editValidDraft()

        holder.save()
        holder.save()
        await<ScheduleUi.Editing> { it.isSaving }
        session.answer.complete(EditResult.SAVED)

        await<ScheduleUi.Alarms>()
        assertEquals(listOf("Secret"), session.saved.map { it.label })
        assertEquals(4L, session.saved.single().baseRevision)
    }

    @Test
    fun `refused save keeps the draft and shows the reason`() {
        editValidDraft()
        holder.save()
        session.answer.complete(EditResult.CONFLICT)

        val ui = await<ScheduleUi.Editing> { it.saveError == EditResult.CONFLICT }
        assertEquals("Secret", ui.draft.label)
        assertEquals(false, ui.isSaving)
    }

    @Test
    fun `deleting asks first and closes the editor only after Core has agreed`() {
        holder.edit("alarm-1")
        holder.askToDelete()
        await<ScheduleUi.Editing> { it.confirmation == EditorConfirmation.DELETE }
        assertTrue(session.calls.isEmpty())

        holder.delete()
        holder.delete()
        await<ScheduleUi.Editing> { it.isSaving && it.confirmation == null }
        session.answer.complete(EditResult.SAVED)
        await<ScheduleUi.Alarms>()
        assertEquals(listOf("delete:alarm-1:4"), session.calls)
    }

    @Test
    fun `a new alarm cannot be deleted`() {
        holder.create()
        holder.askToDelete()
        holder.delete()

        assertEquals(null, await<ScheduleUi.Editing>().confirmation)
        assertTrue(session.calls.isEmpty())
    }

    @Test
    fun `a refused time keeps the draft of the same alarm`() {
        editValidDraft()
        holder.save()
        session.answer.complete(EditResult.IN_PAST)

        val refused = await<ScheduleUi.Editing> { it.saveError == EditResult.IN_PAST }
        assertEquals("alarm-1", refused.draft.alarmId)
        assertEquals("Secret", refused.draft.label)
    }

    @Test
    fun `a refused skip explains itself in the list`() {
        holder.setSkipped("alarm-1", LocalDate.parse("2027-01-04"), true)
        holder.setSkipped("alarm-1", LocalDate.parse("2027-01-11"), true)
        await<ScheduleUi.Alarms> { it.isBusy }
        session.answer.complete(EditResult.SKIP_LIMIT)

        assertEquals(EditResult.SKIP_LIMIT, await<ScheduleUi.Alarms> { !it.isBusy && it.error != null }.error)
        assertEquals(listOf("skip:alarm-1:2027-01-04:true"), session.calls)
    }

    @Test
    fun `being away is sent once and its refusal is shown`() {
        holder.setAway(LocalDate.parse("2027-01-10"))
        await<ScheduleUi.Alarms> { it.isBusy }
        holder.setAway(null)
        session.answer.complete(EditResult.IN_PAST)

        assertEquals(EditResult.IN_PAST, await<ScheduleUi.Alarms> { !it.isBusy && it.error != null }.error)
        assertEquals(listOf("away:2027-01-10"), session.calls)
    }

    @Test
    fun `editing keeps the session alive`() {
        editValidDraft()
        assertTrue(session.touches > 0)
    }

    @Test
    fun `the past is judged in the zone of the alarm`() {
        // 05:00 UTC is 14:00 in Tokyo and 07:00 at the station.
        holder.edit("alarm-1")
        holder.change {
            it.copy(
                zone = ZoneId.of("Asia/Tokyo"), repeat = RepeatMode.ONCE,
                oneShotDate = LocalDate.parse("2026-12-31"), time = java.time.LocalTime.of(13, 0),
            )
        }
        holder.save()

        assertEquals(setOf(DraftError.IN_PAST), await<ScheduleUi.Editing> { it.errors.isNotEmpty() }.errors)
    }

    @Test
    fun `closing asks only when changes would be lost`() {
        holder.edit("alarm-1")
        await<ScheduleUi.Editing>()
        holder.close()
        await<ScheduleUi.Alarms>()

        editValidDraft()
        holder.close()
        await<ScheduleUi.Editing> { it.confirmation == EditorConfirmation.DISCARD }
        holder.discard()
        await<ScheduleUi.Alarms>()
    }
}

private class ScriptedSession : PrivateScheduleSession {
    private val alarm = AlarmDraft("alarm-1", 4L, isoDays = setOf(1), targets = mapOf("b" to 90))
    override val schedule = MutableStateFlow<ScheduleSnapshot?>(
        ScheduleSnapshot(ZoneId.of("Asia/Jerusalem"), selfId = "b", listOf(AlarmItem(alarm, emptyList()))),
    )
    val saved = mutableListOf<AlarmDraft>()
    val answer = CompletableDeferred<EditResult>()
    val calls = mutableListOf<String>()
    var touches = 0
    var wasCancelled = false

    override suspend fun save(draft: AlarmDraft): EditResult {
        saved += draft
        try {
            return answer.await()
        } catch (e: kotlinx.coroutines.CancellationException) {
            wasCancelled = true
            throw e
        }
    }

    override suspend fun delete(alarmId: String, baseRevision: Long): EditResult {
        calls += "delete:$alarmId:$baseRevision"
        return answer.await()
    }

    override suspend fun setSkipped(alarmId: String, date: LocalDate, skipped: Boolean): EditResult {
        calls += "skip:$alarmId:$date:$skipped"
        return answer.await()
    }

    override suspend fun setAway(returnDate: LocalDate?): EditResult {
        calls += "away:$returnDate"
        return answer.await()
    }

    override suspend fun dismissRemoval(): EditResult {
        calls += "seen"
        return answer.await()
    }

    override fun touch() {
        touches++
    }
}
