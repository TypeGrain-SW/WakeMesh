package dev.wakemesh.channel.cloud

import dev.wakemesh.channel.SecureFrame
import dev.wakemesh.channel.PASSWORD
import dev.wakemesh.channel.bedroom
import dev.wakemesh.channel.cloud.ServerSide.Companion.BINARY
import dev.wakemesh.channel.cloud.ServerSide.Companion.CLOSE
import dev.wakemesh.channel.cloud.ServerSide.Companion.PING
import dev.wakemesh.channel.cloud.ServerSide.Companion.PONG
import dev.wakemesh.channel.cloud.ServerSide.Companion.accepting
import dev.wakemesh.channel.cloud.ServerSide.Companion.message
import dev.wakemesh.channel.newKeyStore
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.URI
import java.nio.ByteBuffer
import java.security.KeyStore
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.TrustManagerFactory
import kotlin.concurrent.thread
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout

@Timeout(30)
class CloudStreamTest {
    private val store = MemoryStore()

    private fun relay(server: ScriptedStream, timeoutMs: Int = 5_000, pingMs: Long = 60_000) =
        CloudRelay(server.uri, ROUTE, bedroom.id, bedroom.signer, timeoutMs, pingMs)

    private fun listen(server: ScriptedStream, pingMs: Long = 60_000, onOpen: (AutoCloseable) -> Unit = {}): CloudEnd =
        CloudInbox(relay(server, pingMs = pingMs), store).listen(onOpen)

    private fun served(script: ServerSide.() -> Unit): CloudEnd = ScriptedStream(stream = script).use { server ->
        listen(server).also { assertEquals(emptyList<Throwable>(), server.failures) }
    }

    private fun cursor(frame: Pair<Int, ByteArray>): Long {
        assertEquals(BINARY, frame.first)
        return ByteBuffer.wrap(frame.second).getLong()
    }

    @Test
    fun `each frame is saved and then confirmed`() {
        val confirmed = CompletableFuture<List<Long>>()
        val end = served {
            accept()
            send(3, "a")
            send(5, "b")
            confirmed.complete(List(2) { cursor(receive()) })
            close(4000)
        }
        assertEquals(CloudEnd.REPLACED, end)
        assertEquals(listOf("a", "b"), store.texts)
        assertEquals(CloudPosition(5), store.position())
        assertEquals(listOf(3L, 5L), confirmed.get())
    }

    @Test
    fun `it continues from the saved place and names it`() {
        val saved = MemoryStore(CloudPosition(7, 2))
        val asked = CompletableFuture<ServerSide>()
        ScriptedStream {
            asked.complete(this)
            accept()
            close(4000)
        }.use { server ->
            val _ = CloudInbox(relay(server), saved).listen {}
            assertEquals("""POST /v1/receipts {"cursor":7}""", server.calls.first { "receipts" in it })
        }
        assertEquals("GET /v1/stream?after=7&resynced=2", asked.get().request)
        assertEquals(ROUTE, asked.get().headers["wakemesh-route"])
        assertEquals("Bearer token-1", asked.get().headers["authorization"])
    }

    @Test
    fun `what was not saved is not confirmed`() {
        store.failure = IOException("disk")
        val next = CompletableFuture<Result<Pair<Int, ByteArray>>>()
        ScriptedStream {
            accept()
            send(1, "a")
            next.complete(runCatching { receive() })
        }.use { server -> assertEquals("disk", assertThrows(IOException::class.java) { listen(server) }.message) }
        assertTrue(next.get(5, TimeUnit.SECONDS).isFailure)
    }

    @Test
    fun `every end has its reason`() {
        val reasons = mapOf(
            4000 to CloudEnd.REPLACED, 4410 to CloudEnd.LOST, 4403 to CloudEnd.ACCESS_ENDED, 4400 to CloudEnd.OTHER, 1001 to CloudEnd.OTHER,
        )
        reasons.forEach { (code, reason) ->
            assertEquals(reason, served { accept(); close(code); assertEquals(CLOSE, receive().first) }, "$code")
        }
        assertEquals(CloudEnd.OTHER, served { accept(); frame(CLOSE, ByteArray(0)) })
    }

    @Test
    fun `a loss at the opening sends the device to the mailbox, other refusals have their status`() {
        assertEquals(CloudEnd.LOST, served { text("HTTP/1.1 410 Gone\r\n\r\n") })
        ScriptedStream { text("HTTP/1.1 429 Slow\r\nRetry-After: 7\r\n\r\n") }.use { server ->
            val refusal = assertThrows(CloudRefusal::class.java) { listen(server) }
            assertEquals(429 to 7_000L, refusal.status to refusal.retryAfterMs)
        }
        ScriptedStream { text("HTTP/1.1 403\r\n\r\n") }.use { server ->
            val refusal = assertThrows(CloudRefusal::class.java) { listen(server) }
            assertEquals(403, refusal.status)
            assertNull(refusal.retryAfterMs)
        }
    }

    @Test
    fun `an ended session is replaced once`() {
        val tokens = mutableListOf<String?>()
        val end = served {
            tokens += headers["authorization"]
            if (tokens.size == 1) text("HTTP/1.1 401 Unauthorized\r\n\r\n") else accept().also { close(4000) }
        }
        assertEquals(CloudEnd.REPLACED, end)
        assertEquals(listOf("Bearer token-1", "Bearer token-2"), tokens)
        ScriptedStream { text("HTTP/1.1 401 Unauthorized\r\n\r\n") }.use { server ->
            assertEquals(401, assertThrows(CloudRefusal::class.java) { listen(server) }.status)
            assertEquals(2, server.calls.count { "stream" in it })
        }
    }

    @Test
    fun `a message may come in parts with a ping between them`() {
        val pong = CompletableFuture<Pair<Int, ByteArray>>()
        val end = served {
            accept()
            val whole = message(1, "abcdef".encodeToByteArray())
            frame(0x02, whole.copyOf(3))
            frame(PING, byteArrayOf(1, 2))
            frame(0x00, whole.copyOfRange(3, 10))
            frame(0x80, whole.copyOfRange(10, whole.size))
            pong.complete(receive())
            assertEquals(1, cursor(receive()))
            close(4000)
        }
        assertEquals(CloudEnd.REPLACED, end)
        assertEquals(listOf("abcdef"), store.texts)
        assertEquals(PONG to listOf<Byte>(1, 2), pong.get().let { it.first to it.second.toList() })
    }

    @Test
    fun `the largest frame passes and nothing larger is read`() {
        val largest = ByteArray(SecureFrame.MAX_BYTES) { 1 }
        val _ = served {
            accept()
            frame(BINARY, message(1, largest))
            val _ = receive()
            close(4000)
        }
        assertEquals(largest.size, store.frames.single().size)
        assertBroken { frame(BINARY, message(2, largest + 1)) }
        // Only the announcement: 2^62 bytes never come, and nothing may be reserved for them.
        assertBroken { raw(BINARY, 127, 0x40, 0, 0, 0, 0, 0, 0, 0) }
        assertBroken { raw(BINARY, 127, 0xff, 0, 0, 0, 0, 0, 0, 0) }
        assertBroken {
            frame(0x02, message(2, largest))
            frame(0x80, byteArrayOf(1))
        }
    }

    private fun assertBroken(name: String = "", script: ServerSide.() -> Unit) {
        ScriptedStream {
            accept()
            script()
            // The client has to leave by itself.
            while (true) {
                val _ = receive()
            }
        }.use { server ->
            assertThrows(IOException::class.java, { listen(server) }, name)
            assertEquals(emptyList<Throwable>(), server.failures)
        }
    }

    @Test
    fun `a server that breaks the protocol is left`() {
        assertBroken("text") { frame(0x81, "pong".encodeToByteArray()) }
        assertBroken("compressed") { frame(0xc2, message(1, byteArrayOf(1))) }
        assertBroken("masked") { raw(BINARY, 0x81, 0, 0, 0, 0, 1) }
        assertBroken("a part of nothing") { frame(0x80, message(1, byteArrayOf(1))) }
        assertBroken("a new message inside another one") { repeat(2) { frame(0x02, byteArrayOf(1)) } }
        assertBroken("unknown type") { frame(0x8b, ByteArray(0)) }
        assertBroken("long ping") { frame(PING, ByteArray(126)) }
        assertBroken("ping in parts") { frame(0x09, ByteArray(1)) }
        assertBroken("close without a whole code") { frame(CLOSE, ByteArray(1)) }
        assertBroken("no frame after the cursor") { frame(BINARY, message(1, ByteArray(0))) }
        assertBroken("cursor too large") { frame(BINARY, message(MAX_RELAY_NUMBER + 1, byteArrayOf(1))) }
        assertEquals(emptyList<String>(), store.texts)
        assertBroken("the same cursor again") { repeat(2) { send(1, "a") } }
        assertEquals(listOf("a"), store.texts)
    }

    @Test
    fun `only a real answer opens the connection`() {
        val answers = mapOf<String, ServerSide.() -> Unit>(
            "answer to another request" to {
                text("HTTP/1.1 101 x\r\nUpgrade: websocket\r\nSec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=\r\n\r\n")
            },
            "extension" to { accept("Sec-WebSocket-Extensions: permessage-deflate\r\n") },
            "not HTTP" to { text("hello\r\n\r\n") },
            "endless head" to { text("HTTP/1.1 101 x\r\nA: " + "a".repeat(20_000)) },
            "end" to { text("HTTP/1.1 101") },
        )
        answers.forEach { (name, answer) ->
            ScriptedStream { answer() }.use { server ->
                val error = assertThrows(IOException::class.java, { listen(server) }, name)
                assertTrue(error !is CloudRefusal, name)
            }
        }
    }

    @Test
    fun `a slow answer does not hold the thread`() {
        ScriptedStream {
            text("HTTP/1.1 101 x\r\nA: ")
            while (true) {
                Thread.sleep(20)
                text("a")
            }
        }.use { server ->
            assertThrows(SocketTimeoutException::class.java) { relay(server, timeoutMs = 500).stream(CloudPosition()) }
        }
    }

    @Test
    fun `a silent connection is closed and one that answers stays`() {
        ScriptedStream {
            accept()
            while (true) {
                val _ = receive()
            }
        }.use { server -> assertThrows(IOException::class.java) { listen(server, pingMs = 100) } }

        val end = ScriptedStream {
            accept()
            repeat(3) {
                val (type, body) = receive()
                assertEquals(PING, type)
                frame(PONG, body)
            }
            close(4000)
        }.use { server -> listen(server, pingMs = 500).also { assertEquals(emptyList<Throwable>(), server.failures) } }
        assertEquals(CloudEnd.REPLACED, end)
    }

    /** The network takes nothing more, so the ping itself never ends. */
    @Test
    fun `a ping that cannot be written does not keep the connection`() = closesAfterPing { closed ->
        closed.await()
        throw IOException("closed")
    }

    /** The platform TLS reports some faults without a checked exception. */
    @Test
    fun `a ping that fails in an unexpected way ends the connection`() = closesAfterPing { error("broken") }

    private fun closesAfterPing(ping: (closed: CountDownLatch) -> Unit) {
        val closed = CountDownLatch(1)
        val answer = CompletableFuture<ByteArrayInputStream>()
        val output = object : ByteArrayOutputStream() {
            override fun write(bytes: ByteArray) {
                if (answer.isDone) return ping(closed)
                super.write(bytes)
                val key = toString(Charsets.UTF_8).substringAfter("Sec-WebSocket-Key: ").substringBefore("\r\n")
                answer.complete(accepting(key).byteInputStream())
            }
        }
        val input = object : InputStream() {
            override fun read(): Int = answer.get().read().also { if (it < 0) closed.await() }
        }
        val _ = RelaySocket.open(input, output, "/v1/stream", emptyMap(), 100, pingMs = 50, closeNow = closed::countDown)
        assertTrue(closed.await(5, TimeUnit.SECONDS))
    }

    @Test
    fun `another thread ends the waiting`() {
        ScriptedStream {
            accept()
            val _ = receive()
        }.use { server ->
            assertThrows(IOException::class.java) {
                listen(server) { stream ->
                    val _ = thread {
                        Thread.sleep(100)
                        stream.close()
                    }
                }
            }
        }
    }

    @Test
    fun `the certificate has to be known and to belong to the name`() {
        val own = newKeyStore("-keyalg", "EC", "-groupname", "secp256r1", "-ext", "san=dns:localhost")
        val foreignName = newKeyStore("-keyalg", "EC", "-groupname", "secp256r1", "-ext", "san=dns:example.org")
        connectTls(own, trusted = own).close()
        assertThrows(SSLException::class.java) { connectTls(foreignName, trusted = foreignName) }
        assertThrows(SSLException::class.java) { connectTls(own, trusted = foreignName) }
    }

    private fun connectTls(server: KeyStore, trusted: KeyStore): RelaySocket {
        val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(server, PASSWORD.toCharArray()) }
        val context = SSLContext.getInstance("TLS").apply { init(keys.keyManagers, null, null) }
        val anchors = KeyStore.getInstance("PKCS12").apply {
            load(null, null)
            setCertificateEntry("server", trusted.getCertificate("tls"))
        }
        val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(anchors) }
        val client = SSLContext.getInstance("TLS").apply { init(null, trust.trustManagers, null) }
        val socket = context.serverSocketFactory.createServerSocket(0, 0, InetAddress.getByName("localhost")) as SSLServerSocket
        return ScriptedStream(socket) { accept(); val _ = receive() }.use {
            RelayHttp(URI("https://localhost:${socket.localPort}"), 5_000, client.socketFactory).connect("/v1/stream", emptyMap(), 100, 60_000)
        }
    }
}
