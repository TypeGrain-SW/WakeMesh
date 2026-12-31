package dev.wakemesh.runtime.core

import dev.wakemesh.domain.model.Effect
import java.io.File
import java.io.IOException

/** One ring. The id of the effect does not fit: it changes when a new process starts the sound again. */
internal fun ringOf(notice: Effect.Notify): String = "${notice.occurrenceId ?: notice.alarmId}/${notice.version.round}"

/**
 * The last shown events of one kind; several rings may fail at the same time. The player repeats a failed
 * start every few seconds, also in a new process, but a notice that the user has dismissed must not come
 * back. After a reboot the system has removed it, so it may be shown again.
 */
internal class ShownNotice(private val file: File, private val bootId: String) {
    /** Calls [show] unless [event] is already shown. A [show] that returns false is repeated next time. */
    fun once(event: String, show: () -> Boolean) {
        val shown = load()
        if (event in shown || !show()) return
        try {
            file.writeText((listOf(bootId) + (shown + event).takeLast(MAX_EVENTS)).joinToString("\n"))
        } catch (_: IOException) {
            // The notice may come once more, which is better than none.
        }
    }

    private fun load(): List<String> = try {
        val lines = if (file.exists()) file.readLines() else emptyList()
        if (lines.firstOrNull() == bootId) lines.drop(1) else emptyList()
    } catch (_: IOException) {
        emptyList()
    }

    private companion object {
        /** More rings than can overlap within the ring limit of ten minutes in practice. */
        const val MAX_EVENTS = 32
    }
}
