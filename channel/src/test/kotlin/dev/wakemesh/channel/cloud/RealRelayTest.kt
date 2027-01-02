package dev.wakemesh.channel.cloud

import com.google.protobuf.ByteString
import dev.wakemesh.channel.GROUP
import dev.wakemesh.channel.OpenResult
import dev.wakemesh.channel.TestNode
import dev.wakemesh.channel.bedroom
import dev.wakemesh.channel.ecKeyPair
import dev.wakemesh.channel.frame
import dev.wakemesh.channel.office
import dev.wakemesh.channel.open
import dev.wakemesh.channel.phone
import dev.wakemesh.channel.seal
import java.io.IOException
import java.net.URI
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable

/**
 * The app against the code of `cloud/worker`. `cloud/worker/test/with-relay.mjs` starts it on this computer. For a
 * deployed relay its key comes in `WAKEMESH_ENROLL_KEY`.
 */
@EnabledIfEnvironmentVariable(named = "WAKEMESH_RELAY_URL", matches = ".+")
class RealRelayTest {
    private val route = UUID.randomUUID().toString()

    private fun client(node: TestNode) = CloudRelay(URI(System.getenv("WAKEMESH_RELAY_URL")), route, node.id, node.signer)

    /** A deployed relay would keep the group of every test for months. */
    @AfterEach
    fun deleteGroup() {
        try {
            client(phone).deleteGroup()
        } catch (e: CloudRefusal) {
            if (e.status != 404) throw e
        }
    }

    private fun roster(epoch: Long, vararg members: TestNode) =
        CloudRoster(route, GROUP, epoch, phone.id, members.associate { it.id to it.signKey })

    private fun enroll() = client(phone).apply {
        val key = System.getenv("WAKEMESH_ENROLL_KEY") ?: "test-enroll-key"
        repeat(2) { createGroup(key, roster(1, phone, bedroom, office).sign(phone.signer)) }
    }

    private fun CloudRelay.send(frame: ByteArray, ttlSeconds: Long = 60) = send(frame, UUID.randomUUID().toString(), ttlSeconds)

    private fun refusal(block: () -> Unit) = assertThrows(CloudRefusal::class.java) { block() }.status

    @Test
    fun `a sealed frame reaches its recipient and only once`() {
        val _ = enroll()
        val frame = seal().frame()
        val key = UUID.randomUUID().toString()
        repeat(2) { client(bedroom).send(frame, key, ttlSeconds = 60) }

        val store = MemoryStore()
        val inbox = CloudInbox(client(office), store)
        inbox.pull()
        assertInstanceOf(OpenResult.Accepted::class.java, open(store.frames.single()))
        inbox.pull()
        assertEquals(1, store.frames.size)
        assertEquals(1, store.position().cursor)
        assertEquals(409, refusal { client(bedroom).send(seal().frame(), key, ttlSeconds = 60) })
    }

    @Test
    fun `more than a page comes in order`() {
        val _ = enroll()
        val sender = client(bedroom)
        val frames = List(40) { seal().frame() }
        frames.forEach { sender.send(it) }
        val store = MemoryStore()
        CloudInbox(client(office), store).pull()
        assertEquals(frames.map { it.toList() }, store.frames.map { it.toList() })
    }

    @Test
    fun `an expired frame is a loss and the next one still comes`() {
        val _ = enroll()
        val sender = client(bedroom)
        val store = MemoryStore()
        val inbox = CloudInbox(client(office), store)
        repeat(2) { round ->
            sender.send(seal().frame(), ttlSeconds = 1)
            Thread.sleep(1_200)
            sender.send(seal().frame())
            store.isLost = false
            inbox.pull()
            assertTrue(store.isLost)
            assertEquals(round + 1, store.frames.size)
        }
        store.isLost = false
        inbox.pull()
        assertFalse(store.isLost)
    }

    /** Listens on another thread until the relay ends the connection or [use] is over. */
    private fun listening(store: MemoryStore, use: (CompletableFuture<CloudEnd>) -> Unit) {
        val open = CompletableFuture<AutoCloseable>()
        val end = CompletableFuture<CloudEnd>()
        val _ = thread(isDaemon = true) {
            try {
                end.complete(CloudInbox(client(office), store).listen(open::complete))
            } catch (e: IOException) {
                open.completeExceptionally(e)
                end.completeExceptionally(e)
            }
        }
        open.get(20, TimeUnit.SECONDS).use { use(end) }
    }

    private fun waitFor(condition: () -> Boolean) {
        repeat(400) {
            if (condition()) return
            Thread.sleep(25)
        }
        throw AssertionError("it did not happen")
    }

    @Test
    fun `a live connection brings more frames than fit on their way`() {
        val _ = enroll()
        val sender = client(bedroom)
        val store = MemoryStore()
        val frames = List(40) { seal().frame() }
        frames.take(5).forEach { sender.send(it) }
        listening(store) { end ->
            frames.drop(5).forEach { sender.send(it) }
            waitFor { store.position().cursor == 40L }
            assertFalse(end.isDone)
        }
        assertEquals(frames.map { it.toList() }, store.frames.map { it.toList() })
        // All of them were confirmed: nothing comes twice.
        val later = MemoryStore(store.position())
        CloudInbox(client(office), later).pull()
        assertEquals(emptyList<ByteArray>(), later.frames)
    }

    @Test
    fun `receipts that got lost do not stop a live connection`() {
        val _ = enroll()
        val sender = client(bedroom)
        repeat(32) { sender.send(seal().frame()) }
        // Saved, but the process has ended before the receipt.
        val _ = client(office).read(CloudPosition())
        val store = MemoryStore(CloudPosition(32))
        listening(store) {
            sender.send(seal().frame())
            waitFor { store.position().cursor == 33L }
        }
    }

    @Test
    fun `the relay tells why a live connection ends`() {
        val owner = enroll()
        val first = MemoryStore()
        listening(first) { replaced ->
            listening(MemoryStore()) { removed ->
                assertEquals(CloudEnd.REPLACED, replaced.get(20, TimeUnit.SECONDS))
                owner.remove(office.id)
                assertEquals(CloudEnd.ACCESS_ENDED, removed.get(20, TimeUnit.SECONDS))
            }
        }
    }

    @Test
    fun `after a loss the mailbox comes first and then the live connection`() {
        val _ = enroll()
        val sender = client(bedroom)
        sender.send(seal().frame(), ttlSeconds = 1)
        Thread.sleep(1_200)
        val store = MemoryStore()
        val inbox = CloudInbox(client(office), store)
        assertEquals(CloudEnd.LOST, inbox.listen { throw AssertionError("opened") })
        inbox.pull()
        assertTrue(store.isLost)
        listening(store) {
            sender.send(seal().frame())
            waitFor { store.frames.size == 1 }
        }
    }

    @Test
    fun `only the owner changes who may use the group`() {
        val owner = enroll()
        val removed = client(office)
        assertFalse(removed.confirm(1))
        assertEquals(403, refusal { removed.replaceRoster(roster(2, phone, office).sign(office.signer)) })
        owner.remove(office.id)
        assertEquals(403, refusal { removed.confirm(1) })
        owner.replaceRoster(roster(2, phone, bedroom, office).sign(phone.signer))
        assertFalse(removed.confirm(1))
        assertEquals(409, refusal { owner.replaceRoster(roster(2, phone, bedroom).sign(phone.signer)) })
    }

    @Test
    fun `the owner deletes the whole group`() {
        val owner = enroll()
        val station = client(bedroom)
        station.send(seal().frame())
        assertEquals(403, refusal { station.deleteGroup() })
        listening(MemoryStore()) { end ->
            owner.deleteGroup()
            assertEquals(CloudEnd.ACCESS_ENDED, end.get(20, TimeUnit.SECONDS))
        }
        assertEquals(404, refusal { owner.deleteGroup() })
        assertEquals(404, refusal { station.confirm(1) })
    }

    @Test
    fun `strangers stay outside`() {
        val _ = enroll()
        val stranger = CloudRelay(URI(System.getenv("WAKEMESH_RELAY_URL")), route, office.id, bedroom.signer)
        assertEquals(403, refusal { stranger.confirm(1) })
        assertEquals(403, refusal { client(phone).createGroup("guess", roster(1, phone).sign(phone.signer)) })
        val forged = CloudRoster(route, GROUP, 2, phone.id, mapOf(phone.id to ByteString.copyFrom(ecKeyPair().public.encoded)))
        assertEquals(403, refusal { client(phone).replaceRoster(forged.sign(bedroom.signer)) })
    }
}
