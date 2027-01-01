package dev.wakemesh.channel.cloud

import dev.wakemesh.channel.bedroom
import java.io.IOException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CloudInboxTest {
    private val confirmed = mutableListOf<String>()

    /** Answers to GET by its `after` and `resynced`. */
    private fun relay(receipt: Int = 204, pages: (String) -> Scripted) = ScriptedRelay { seen ->
        when {
            seen.call == "POST /v1/receipts" -> Scripted(receipt).also { confirmed += seen.body.decodeToString() }
            seen.call.startsWith("GET /v1/mailbox?") -> pages(seen.call.substringAfter('?'))
            else -> null
        }
    }

    private fun inbox(relay: ScriptedRelay, store: CloudInboxStore) =
        CloudInbox(CloudRelay(relay.uri, ROUTE, bedroom.id, bedroom.signer, timeoutMs = 5_000), store)

    private val more = mapOf("WakeMesh-More" to "1")

    @Test
    fun `all pages are saved before they are confirmed`() {
        val store = MemoryStore()
        relay { query ->
            when (query) {
                "after=0&resynced=0" -> page(1L to "a", 3L to "b", headers = more)
                "after=3&resynced=0" -> page(4L to "c")
                else -> page()
            }
        }.use { relay ->
            val inbox = inbox(relay, store)
            inbox.pull()
            assertEquals(listOf("a", "b", "c"), store.texts)
            assertEquals(listOf("""{"cursor":3}""", """{"cursor":4}"""), confirmed)
            assertFalse(store.isLost)

            inbox.pull()
            assertEquals(2, confirmed.size, "nothing new to confirm")
            assertEquals(CloudPosition(4), store.position())
        }
    }

    @Test
    fun `what was not saved is not confirmed`() {
        val store = MemoryStore().apply { failure = IOException("disk") }
        relay { page(1L to "a") }.use { relay ->
            val inbox = inbox(relay, store)
            assertThrows(IOException::class.java) { inbox.pull() }
            assertEquals(emptyList<String>(), confirmed)
            store.failure = null
            inbox.pull()
            assertEquals(listOf("a"), store.texts)
        }
    }

    @Test
    fun `after a restart the saved cursor is confirmed once more`() {
        relay { page() }.use { relay -> inbox(relay, MemoryStore(CloudPosition(7, 2))).pull() }
        assertEquals(listOf("""{"cursor":7}"""), confirmed)
    }

    @Test
    fun `a loss is written down and the frames after it come at once`() {
        val store = MemoryStore(CloudPosition(2))
        relay { query ->
            when (query) {
                "after=2&resynced=0" -> json(410, """{"error":"RESYNC_REQUIRED","losses":4,"resumeAfter":9}""")
                "after=9&resynced=4" -> page(10L to "stop")
                else -> Scripted(500)
            }
        }.use { relay -> inbox(relay, store).pull() }
        assertTrue(store.isLost)
        assertEquals(listOf("stop"), store.texts)
        assertEquals(CloudPosition(10, 4), store.position())
    }

    @Test
    fun `a loss that comes with a page is written down with it`() {
        for (frames in listOf(arrayOf(6L to "stop"), emptyArray())) {
            val store = MemoryStore(CloudPosition(5, 1))
            relay { page(*frames, headers = mapOf("WakeMesh-Losses" to "2")) }.use { relay -> inbox(relay, store).pull() }
            assertTrue(store.isLost)
            assertEquals(frames.map { it.second }, store.texts)
            assertEquals(CloudPosition(if (frames.isEmpty()) 5 else 6, 2), store.position())
        }
    }

    @Test
    fun `a group that was made again counts from the beginning`() {
        val store = MemoryStore()
        var isNew = false
        relay { query ->
            when {
                !isNew -> page(100L to "old")
                query == "after=100&resynced=0" -> json(410, """{"losses":0,"resumeAfter":0}""")
                else -> page(1L to "new")
            }
        }.use { relay ->
            val inbox = inbox(relay, store)
            inbox.pull()
            isNew = true
            inbox.pull()
        }
        assertEquals(listOf("old", "new"), store.texts)
        assertEquals("""{"cursor":1}""", confirmed.last())
    }

    @Test
    fun `an unknown cursor does not stop the reading`() {
        val store = MemoryStore(CloudPosition(9))
        relay(receipt = 409) { page(10L to "a") }.use { relay -> inbox(relay, store).pull() }
        assertEquals(listOf("a"), store.texts)
    }

    @Test
    fun `a relay that never agrees does not hold the thread`() {
        relay { json(410, """{"losses":1,"resumeAfter":0}""") }.use { relay ->
            assertThrows(IOException::class.java) { inbox(relay, MemoryStore()).pull() }
            assertEquals(4, relay.calls.count { it.startsWith("GET") })
        }
        relay { query -> page(query.substringAfter("after=").substringBefore('&').toLong() + 1 to "a", headers = more) }.use { relay ->
            val store = MemoryStore()
            assertTrue(inbox(relay, store).pull())
            assertEquals(64, store.frames.size)
        }
        // An empty page that promises more.
        relay { page(headers = more) }.use { relay ->
            inbox(relay, MemoryStore()).pull()
            assertEquals(1, relay.calls.count { it.startsWith("GET") })
        }
    }
}
