package dev.wakemesh.runtime.diary

import android.content.Context
import android.util.Log
import dev.wakemesh.domain.model.TimeSample
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeParseException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

/** One file for each UTC day. Safe for threads. A lost line is not a problem, a full disk would be. */
internal class DiaryFiles(private val directory: File, private val maxBytesPerDay: Int = MAX_BYTES_PER_DAY) {
    private var fullDay: LocalDate? = null

    /** @throws IOException when nothing could be written */
    @Synchronized
    fun append(at: TimeSample, lines: List<String>) {
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("no directory")
        val today = Instant.ofEpochMilli(at.utcMs).atOffset(ZoneOffset.UTC).toLocalDate()
        val file = File(directory, "$today$SUFFIX")
        if (!file.exists()) forgetOld(today, at)
        val prefix = "${at.utcMs} ${at.monotonicMs} ${DiaryEvents.alias(at.bootId)}"
        val bytes = lines.joinToString("") { "$prefix $it\n" }.toByteArray()
        if (fullDay != today && file.length() + bytes.size <= maxBytesPerDay) return write(file, bytes)
        // Otherwise a cut day would look like a quiet one. The process may start again and again, so this has a limit too.
        if (fullDay != today && file.length() <= maxBytesPerDay + MARKER_BYTES) write(file, "$prefix full\n".toByteArray())
        fullDay = today
    }

    /** @throws IOException when a day cannot be read */
    @Synchronized
    fun read(): ByteArray = days().fold(ByteArray(0)) { all, (_, file) -> all + file.readBytes() }

    private fun days(): List<Pair<LocalDate, File>> =
        directory.listFiles().orEmpty().mapNotNull { file -> dateOf(file)?.let { it to file } }.sortedBy { it.first }

    private fun write(file: File, bytes: ByteArray) = FileOutputStream(file, true).use { it.write(bytes) }

    /** Right after a boot the clock may still be wrong, and then the whole diary would look old. */
    private fun forgetOld(today: LocalDate, at: TimeSample) {
        val files = days()
        val isClockSettled = at.monotonicMs >= SETTLED_CLOCK_MS
        // A date in the future comes from a wrong clock, and a diary of yesterday shows that it was not today's.
        val isTodayRight = files.any { (date, _) -> date == today.minusDays(1) }
        val old = files.filter { (date, _) ->
            isClockSettled && (date <= today.minusDays(DAYS) || isTodayRight && date > today.plusDays(1))
        }
        // Limits the size when the clock jumps from day to day.
        val surplus = files.dropLast(DAYS.toInt() - 1)
        (old + surplus).forEach { (_, file) -> file.delete() }
    }

    private fun dateOf(file: File): LocalDate? = try {
        LocalDate.parse(file.name.removeSuffix(SUFFIX))
    } catch (_: DateTimeParseException) {
        null
    }

    companion object {
        private const val SUFFIX = ".log"
        const val DAYS = 7L
        private const val MAX_BYTES_PER_DAY = 512 * 1024
        private const val MARKER_BYTES = 1024
        private const val SETTLED_CLOCK_MS = 15 * 60_000L
    }
}

/** Writes in the background. When the disk is slow, the oldest waiting entries are lost and not the alarm. */
internal class FileDiary(
    scope: CoroutineScope,
    private val files: DiaryFiles,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val log: (String) -> Unit,
) : Diary {
    private class Entry(val at: TimeSample, val describe: () -> List<String>)

    private val entries = Channel<Entry>(WAITING, BufferOverflow.DROP_OLDEST)

    init {
        scope.launch(dispatcher) { for (entry in entries) write(entry) }
    }

    override fun add(at: TimeSample, describe: () -> List<String>) {
        entries.trySend(Entry(at, describe))
    }

    override fun read(): ByteArray = files.read()

    /** Every failure ends here: the diary is never a reason for the core to stop. */
    @Suppress("TooGenericExceptionCaught")
    private fun write(entry: Entry) {
        try {
            val lines = entry.describe()
            if (lines.isNotEmpty()) files.append(entry.at, lines)
        } catch (e: Exception) {
            log("The diary lost an entry: ${e.javaClass.simpleName}")
        }
    }

    companion object {
        private const val WAITING = 256

        /** Before the first unlock it is needed too, so it lies in the storage that is open then. */
        fun open(context: Context, scope: CoroutineScope, tag: String): Diary {
            val directory = File(context.createDeviceProtectedStorageContext().filesDir, "diary")
            return FileDiary(scope, DiaryFiles(directory)) { Log.w(tag, it) }
        }
    }
}
