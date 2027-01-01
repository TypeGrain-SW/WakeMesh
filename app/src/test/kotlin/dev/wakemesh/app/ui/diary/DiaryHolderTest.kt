package dev.wakemesh.app.ui.diary

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DiaryHolderTest {
    private val written = mutableListOf<String>()
    private var fileName: String? = "WakeMesh/diary.txt"

    private fun TestScope.holder() = DiaryHolder(this, StandardTestDispatcher(testScheduler)) {
        written += it
        fileName
    }

    private fun session(text: String?) = object : DiarySession {
        override suspend fun readDiary() = text
    }

    @Test
    fun `exactly the shown lines are saved`() = runTest {
        val holder = holder()
        holder.save()
        holder.open(session("1 ring\n2 stop\n"))
        assertEquals(DiaryUi.Loading, holder.ui.value)
        holder.save()
        runCurrent()
        assertEquals(DiaryUi.Shown(listOf("1 ring", "2 stop")), holder.ui.value)
        assertEquals(emptyList<String>(), written, "nothing is saved before the preview")

        holder.save()
        holder.save()
        runCurrent()
        assertEquals(listOf("1 ring\n2 stop\n"), written)
        assertEquals(DiaryUi.Shown(listOf("1 ring", "2 stop"), Saving.Done("WakeMesh/diary.txt")), holder.ui.value)
        assertFalse("ring" in holder.ui.value.toString())
    }

    @Test
    fun `a refusal and a failed file are told`() = runTest {
        val holder = holder()
        for (nothing in listOf(null, "", "\n")) {
            holder.open(session(nothing))
            runCurrent()
            assertEquals(DiaryUi.Unavailable, holder.ui.value)
        }
        fileName = null
        holder.open(session("1 ring"))
        runCurrent()
        holder.save()
        runCurrent()
        assertEquals(DiaryUi.Shown(listOf("1 ring"), Saving.Failed), holder.ui.value)
        fileName = "again"
        holder.save()
        runCurrent()
        assertEquals(DiaryUi.Shown(listOf("1 ring"), Saving.Done("again")), holder.ui.value)
    }

    @Test
    fun `a late answer does not come back to a closed screen`() = runTest {
        val holder = holder()
        val answer = CompletableDeferred<String?>()
        holder.open(object : DiarySession {
            override suspend fun readDiary() = answer.await()
        })
        runCurrent()
        holder.clear()
        answer.complete("1 ring")
        runCurrent()
        assertEquals(DiaryUi.Loading, holder.ui.value)
    }
}
