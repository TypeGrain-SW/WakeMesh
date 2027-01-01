package dev.wakemesh.app.ui.diary

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The diary of this device. Core gives it only to a session that manages. */
interface DiarySession {
    /** Null when it is empty, refused or unreadable. */
    suspend fun readDiary(): String?
}

sealed interface DiaryUi {
    data object Loading : DiaryUi

    data object Unavailable : DiaryUi

    /** [lines] are all that [DiaryHolder.save] writes. */
    data class Shown(val lines: List<String>, val saving: Saving = Saving.Idle) : DiaryUi {
        /** The diary tells when the owner gets up, so it stays out of any log. */
        override fun toString(): String = "Shown(lines=${lines.size}, saving=$saving)"
    }
}

sealed interface Saving {
    data object Idle : Saving

    data object Running : Saving

    data class Done(val fileName: String) : Saving

    data object Failed : Saving
}

/**
 * Preview and export. The text lives only while the screen shows it.
 *
 * @param write returns the name of the new file, or null
 * @param background splits and joins the text, which may be several megabytes
 */
class DiaryHolder(
    private val scope: CoroutineScope,
    private val background: CoroutineDispatcher = Dispatchers.Default,
    private val write: suspend (String) -> String?,
) {
    private val mutableUi = MutableStateFlow<DiaryUi>(DiaryUi.Loading)
    val ui: StateFlow<DiaryUi> = mutableUi.asStateFlow()
    private var work: Job? = null

    fun open(session: DiarySession) {
        clear()
        work = scope.launch {
            val lines = session.readDiary().orEmpty().let { text ->
                withContext(background) { text.lines().filter { it.isNotBlank() } }
            }
            mutableUi.value = if (lines.isEmpty()) DiaryUi.Unavailable else DiaryUi.Shown(lines)
        }
    }

    fun save() {
        val shown = mutableUi.value as? DiaryUi.Shown ?: return
        if (shown.saving == Saving.Running) return
        mutableUi.value = shown.copy(saving = Saving.Running)
        work = scope.launch {
            val name = write(withContext(background) { shown.lines.joinToString("\n", postfix = "\n") })
            mutableUi.value = shown.copy(saving = if (name == null) Saving.Failed else Saving.Done(name))
        }
    }

    fun clear() {
        work?.cancel()
        mutableUi.value = DiaryUi.Loading
    }
}
