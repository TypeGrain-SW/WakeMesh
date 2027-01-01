package dev.wakemesh.app.core

import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteFullException
import android.net.Uri
import android.provider.MediaStore
import dev.wakemesh.app.client.PrivateSession
import dev.wakemesh.app.ui.diary.DiaryDownloads
import dev.wakemesh.runtime.security.AuthMethod
import java.time.LocalDateTime
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** The diary of the real core through the Binder into a real file. The file of the test is deleted. */
class DiaryExportTest {
    @get:Rule
    val station = StationOnDevice()

    private val access get() = station.app.clients.private

    private suspend fun signIn(manages: Boolean): PrivateSession {
        // The first call may still meet the core that the silent mode has ended.
        val _ = station.signIn()
        assertTrue(access.finish(checkNotNull(access.begin(manages)), AuthMethod.DEVICE_CREDENTIAL))
        return checkNotNull(access.session.value)
    }

    @Test
    fun onlyAManagingSessionReadsIt(): Unit = runBlocking {
        assertNull(signIn(manages = false).readDiary())
        val session = signIn(manages = true)
        val text = checkNotNull(session.readDiary())
        assertTrue(text.lines().any { " open mode=FULL " in it })
        assertTrue(text.endsWith("\n"))
        access.hidden()
        // The screen tells it to the core without waiting.
        Thread.sleep(SETTLE_MS)
        assertNull(session.readDiary())
    }

    @Test
    fun theFileIsInDownloads(): Unit = runBlocking {
        val resolver = station.context.contentResolver
        val downloads = DiaryDownloads(resolver) { LocalDateTime.of(2001, 2, 3, 4, 5, 6, 7_000_000) }
        val text = "1 2 b00t ring occ=a\n"
        assertEquals("WakeMesh/$NAME", downloads.save(text))

        val columns = arrayOf(MediaStore.Downloads._ID, MediaStore.Downloads.IS_PENDING, MediaStore.Downloads.RELATIVE_PATH)
        val table = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val file = resolver.query(table, columns, "${MediaStore.Downloads.DISPLAY_NAME} = ?", arrayOf(NAME), null).use {
            assertNotNull(it)
            assertTrue(checkNotNull(it).moveToFirst())
            assertEquals(0, it.getInt(1))
            assertEquals("Download/WakeMesh/", it.getString(2))
            ContentUris.withAppendedId(table, it.getLong(0))
        }
        try {
            assertEquals(text, resolver.openInputStream(file)?.bufferedReader()?.use { it.readText() })
        } finally {
            assertEquals(1, resolver.delete(file, null, null))
        }
    }

    @Test
    fun aRefusalOfTheMediaStoreIsNotACrash(): Unit = runBlocking {
        for (error in listOf(SQLiteFullException(), UnsupportedOperationException(), IllegalStateException())) {
            assertNull(DiaryDownloads(ContentResolver.wrap(BrokenStore(error))).save("1 ring\n"))
        }
    }

    private class BrokenStore(private val error: RuntimeException) : ContentProvider() {
        override fun onCreate() = true

        override fun insert(uri: Uri, values: ContentValues?): Uri? = throw error

        override fun query(uri: Uri, columns: Array<String>?, where: String?, args: Array<String>?, order: String?): Cursor? = null

        override fun getType(uri: Uri): String? = null

        override fun update(uri: Uri, values: ContentValues?, where: String?, args: Array<String>?) = 0

        override fun delete(uri: Uri, where: String?, args: Array<String>?) = 0
    }

    private companion object {
        const val NAME = "wakemesh-diary-20010203-040506-007.txt"
        const val SETTLE_MS = 500L
    }
}
