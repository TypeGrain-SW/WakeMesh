package dev.wakemesh.app.ui.schedule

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
        session.answer.complete(SaveResult.SAVED)

        await<ScheduleUi.Alarms>()
        assertEquals(listOf("Secret"), session.saved.map { it.label })
        assertEquals(4L, session.saved.single().baseRevision)
    }

    @Test
    fun `refused save keeps the draft and shows the reason`() {
        editValidDraft()
        holder.save()
        session.answer.complete(SaveResult.REVISION_CONFLICT)

        val ui = await<ScheduleUi.Editing> { it.saveError == SaveResult.REVISION_CONFLICT }
        assertEquals("Secret", ui.draft.label)
        assertEquals(false, ui.isSaving)
    }

    @Test
    fun `closing asks only when changes would be lost`() {
        holder.edit("alarm-1")
        await<ScheduleUi.Editing>()
        holder.close()
        await<ScheduleUi.Alarms>()

        editValidDraft()
        holder.close()
        await<ScheduleUi.Editing> { it.isConfirmingDiscard }
        holder.discard()
        await<ScheduleUi.Alarms>()
    }
}

private class ScriptedSession : PrivateScheduleSession {
    private val alarm = AlarmDraft("alarm-1", 4L, isoDays = setOf(1), targets = mapOf("b" to 90))
    override val schedule = MutableStateFlow<ScheduleSnapshot?>(
        ScheduleSnapshot(ZoneId.of("Asia/Jerusalem"), listOf(Station("b", "Bedroom")), listOf(AlarmItem(alarm, emptyList()))),
    )
    val saved = mutableListOf<AlarmDraft>()
    val answer = CompletableDeferred<SaveResult>()
    var wasCancelled = false

    override suspend fun save(draft: AlarmDraft): SaveResult {
        saved += draft
        try {
            return answer.await()
        } catch (e: kotlinx.coroutines.CancellationException) {
            wasCancelled = true
            throw e
        }
    }
}
