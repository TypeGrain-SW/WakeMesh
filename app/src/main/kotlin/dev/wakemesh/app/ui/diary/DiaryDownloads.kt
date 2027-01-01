package dev.wakemesh.app.ui.diary

import android.content.ContentResolver
import android.content.ContentValues
import android.database.sqlite.SQLiteException
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import java.io.IOException
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val FOLDER = "WakeMesh"

/** Saves into the shared Downloads, which needs no permission. Other applications do not see an unfinished file. */
class DiaryDownloads(private val resolver: ContentResolver, private val now: () -> LocalDateTime = LocalDateTime::now) {
    /** @return the path as the owner finds it, or null when nothing was saved */
    suspend fun save(text: String): String? = withContext(Dispatchers.IO) {
        try {
            write(text)
        } catch (_: IOException) {
            null
        } catch (_: IllegalStateException) {
            // The storage is not mounted or refuses the name.
            null
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: SecurityException) {
            null
        } catch (_: SQLiteException) {
            // A full disk stops the database of the media provider, and the error arrives here.
            null
        } catch (_: UnsupportedOperationException) {
            null
        }
    }

    private fun write(text: String): String? {
        val name = "wakemesh-diary-${now().format(STAMP)}.txt"
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, "text/plain")
            put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/$FOLDER")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val file = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
        var isSaved = false
        try {
            val output = resolver.openOutputStream(file) ?: return null
            output.use { it.write(text.toByteArray()) }
            isSaved = publish(file)
        } finally {
            if (!isSaved) resolver.delete(file, null, null)
        }
        return if (isSaved) "$FOLDER/$name" else null
    }

    private fun publish(file: Uri): Boolean =
        resolver.update(file, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null) > 0

    private companion object {
        /** With milliseconds: for a name in use the system would silently choose another one. */
        val STAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS", Locale.ROOT)
    }
}
