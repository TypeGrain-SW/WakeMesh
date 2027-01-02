package dev.wakemesh.channel.cloud

import com.google.protobuf.ByteString
import dev.wakemesh.channel.EcdsaP256Verifier
import dev.wakemesh.channel.FrameSigner
import dev.wakemesh.channel.GROUP
import dev.wakemesh.channel.bedroom
import dev.wakemesh.channel.office
import dev.wakemesh.channel.phone
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketTimeoutException
import java.net.URI
import java.security.ProviderException
import java.time.Duration
import java.util.Base64
import kotlin.concurrent.thread
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

internal const val ROUTE = "50000000-0000-4000-8000-000000000001"
private const val KEY = "60000000-0000-4000-8000-000000000001"

class CloudRelayTest {
    private fun client(relay: ScriptedRelay, signer: FrameSigner = bedroom.signer) =
        CloudRelay(relay.uri, ROUTE, bedroom.id, signer, timeoutMs = 5_000)

    @Test
    fun `the proof names the group, the device, the challenge and the server`() = ScriptedRelay { seen ->
        Scripted(202).takeIf { seen.call == "POST /v1/mailbox" }
    }.use { relay ->
        client(relay).send(byteArrayOf(1, 2), KEY, ttlSeconds = 60)

        assertEquals(listOf("POST /v1/challenges", "POST /v1/sessions", "POST /v1/mailbox"), relay.calls)
        val proof = relay.seen[1].body.decodeToString()
        val signature = Base64.getUrlDecoder().decode(Regex("\"signature\":\"([^\"]+)\"").find(proof)!!.groupValues[1])
        val signed = cloudContext(
            "session", uuidBytes(ROUTE), uuidBytes(bedroom.id), ByteArray(56) { 7 }, relay.uri.authority.encodeToByteArray(),
        )
        assertTrue(EcdsaP256Verifier.verify(bedroom.signKey, signed, ByteString.copyFrom(signature)))

        val sent = relay.seen[2]
        assertArrayEquals(byteArrayOf(1, 2), sent.body)
        assertEquals("Bearer token-1", sent.headers["authorization"])
        assertEquals(KEY, sent.headers["idempotency-key"])
        assertEquals("60", sent.headers["wakemesh-ttl"])
        assertTrue(relay.seen.all { it.headers["wakemesh-route"] == ROUTE })
    }

    @Test
    fun `a session that has ended is replaced once`() {
        var accepted = "Bearer token-1"
        ScriptedRelay { seen ->
            if (seen.call != "POST /v1/receipts") null else Scripted(if (seen.headers["authorization"] == accepted) 204 else 401)
        }.use { relay ->
            val client = client(relay)
            assertTrue(client.confirm(1))
            accepted = "Bearer token-2"
            assertTrue(client.confirm(2))
            assertTrue(client.confirm(3))
            assertEquals(2, relay.calls.count { it == "POST /v1/sessions" })

            accepted = "nobody"
            val before = relay.seen.size
            assertEquals(401, assertThrows(CloudRefusal::class.java) { client.confirm(4) }.status)
            assertEquals(4, relay.seen.size - before)
        }
    }

    @Test
    fun `a refusal tells how long to wait`() {
        var headers = mapOf("Retry-After" to "60")
        ScriptedRelay { Scripted(429, headers = headers) }.use { relay ->
            fun refusal() = assertThrows(CloudRefusal::class.java) { client(relay).read(CloudPosition()) }
            assertEquals(429, refusal().status)
            assertEquals(60_000L, refusal().retryAfterMs)
            for (odd in listOf("soon", "-1", "99999999999999999")) {
                headers = mapOf("Retry-After" to odd)
                assertNull(refusal().retryAfterMs)
            }
        }
    }

    @Test
    fun `a challenge of another length is not signed`() {
        for (size in listOf(0, 55, 57)) {
            var signatures = 0
            ScriptedRelay { seen ->
                json(200, """{"challenge":"${base64(ByteArray(size))}"}""").takeIf { seen.call == "POST /v1/challenges" }
            }.use { relay ->
                val client = client(relay) { signatures++; ByteArray(70) }
                assertThrows(IOException::class.java) { client.confirm(1) }
                assertEquals(0, signatures)
            }
        }
    }

    @Test
    fun `a key store that fails is an ordinary failure`() = ScriptedRelay { null }.use { relay ->
        val _ = assertThrows(IOException::class.java) { client(relay) { throw ProviderException("busy") }.confirm(1) }
    }

    @Test
    fun `a redirect is not followed`() = ScriptedRelay { seen ->
        Scripted(307, headers = mapOf("Location" to "/elsewhere")).takeIf { seen.call == "POST /v1/challenges" }
    }.use { relay ->
        assertEquals(307, assertThrows(CloudRefusal::class.java) { client(relay).confirm(1) }.status)
        assertEquals(listOf("POST /v1/challenges"), relay.calls)
    }

    @Test
    fun `a broken page is refused as a whole`() {
        val good = page(5L to "a", 6L to "b").body
        val broken = mapOf(
            "cut in the header" to good.copyOf(8),
            "cut in the frame" to good.copyOf(good.size - 1),
            "not newer" to page(4L to "a").body,
            "not in order" to page(6L to "a", 5L to "b").body,
            "a number that the relay itself refuses" to page(9_007_199_254_740_992L to "a").body,
            "an empty frame" to page(5L to "").body,
            "too long for any page" to ByteArray(3_000_000),
        )
        for ((name, body) in broken) {
            ScriptedRelay { if ("mailbox" in it.call) Scripted(200, body) else null }.use { relay ->
                assertThrows(IOException::class.java, { client(relay).read(CloudPosition(4)) }, name)
            }
        }
    }

    @Test
    fun `a position that the relay would refuse is not taken`() {
        val tooLarge = "9007199254740992"
        val answers = listOf(
            json(410, """{"losses":$tooLarge,"resumeAfter":1}"""),
            json(410, """{"losses":1,"resumeAfter":$tooLarge}"""),
            page(5L to "a", headers = mapOf("WakeMesh-Losses" to tooLarge)),
            page(5L to "a", headers = mapOf("WakeMesh-Losses" to "-1")),
            page(5L to "a", headers = mapOf("WakeMesh-Losses" to "0")),
        )
        for (answer in answers) {
            ScriptedRelay { if ("mailbox" in it.call) answer else null }.use { relay ->
                assertThrows(IOException::class.java) { client(relay).read(CloudPosition()) }
            }
        }
        val largest = json(410, """{"losses":1,"resumeAfter":9007199254740991}""")
        ScriptedRelay { if ("mailbox" in it.call) largest else null }.use { relay ->
            assertEquals(CloudRead.Lost(CloudPosition(9_007_199_254_740_991, 1)), client(relay).read(CloudPosition()))
        }
    }

    @Test
    fun `a wrong route is not repeated in the error`() {
        val error = assertThrows(IllegalArgumentException::class.java) {
            CloudRelay(URI("https://relay.test"), "secret-route", bedroom.id, bedroom.signer)
        }
        assertFalse("secret" in error.toString())
    }

    @Test
    fun `a relay that answers byte by byte does not hold the thread`() = answeringSlowly { address ->
        val client = CloudRelay(address, ROUTE, bedroom.id, bedroom.signer, timeoutMs = 500)
        val _ = assertThrows(SocketTimeoutException::class.java) { client.confirm(1) }
    }

    @Test
    fun `a request whose time is over before it has a connection ends as well`() = answeringSlowly { address ->
        val slow = RelayHttp(address, 200, addresses = { name -> InetAddress.getAllByName(name).also { Thread.sleep(600) } })
        val _ = assertThrows(SocketTimeoutException::class.java) { slow.request("GET", "/", emptyMap(), null, 100) }
    }

    /** As behind a home router with broken IPv6. The limit is not waited for, only compared. */
    @Test
    fun `an address that does not answer leaves time for the next one`() = ScriptedRelay { json(200, "{}") }.use { relay ->
        val limits = mutableListOf<Int>()
        val http = RelayHttp(
            relay.uri, 30_000,
            addresses = { name -> Array(2) { InetAddress.getByName(name) } },
            newSocket = {
                object : Socket() {
                    override fun connect(endpoint: SocketAddress, timeout: Int) {
                        limits += timeout
                        if (limits.size == 1) throw SocketTimeoutException("silence")
                        super.connect(endpoint, timeout)
                    }
                }
            },
        )
        assertEquals(200, http.request("GET", "/", emptyMap(), null, 1_000).status)
        assertEquals(listOf(5_000, 5_000), limits)
    }

    /** The pause between two bytes is short, so a limit for one read never ends it. */
    private fun answeringSlowly(call: (URI) -> Unit) {
        for (start in listOf("HTTP/1.1 200 OK\r\nX: ", "HTTP/1.1 200 OK\r\nContent-Length: 4000\r\n\r\n", "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n1;")) {
            ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
                val _ = thread(isDaemon = true) {
                    try {
                        server.accept().use { socket ->
                            socket.outputStream.write(start.encodeToByteArray())
                            while (true) {
                                socket.outputStream.write('a'.code)
                                Thread.sleep(20)
                            }
                        }
                    } catch (_: IOException) {
                        // The client has gone.
                    }
                }
                // Without a limit it would take for ever. A busy computer needs more than the limit itself.
                assertTimeoutPreemptively(Duration.ofSeconds(10), { call(URI("http://127.0.0.1:${server.localPort}")) }, start)
            }
        }
    }

    @Test
    fun `only the plain address of a safe server is accepted`() {
        val wrong = listOf(
            "http://relay.test", "http://localhost", "ftp://relay.test", "https://me@relay.test", "https://relay.test/v1",
            "https://relay.test?a=b", "https://relay.test#a", "relay.test",
        )
        for (uri in wrong) {
            assertThrows(IllegalArgumentException::class.java, { CloudRelay(URI(uri), ROUTE, bedroom.id, bedroom.signer) }, uri)
        }
        assertEquals("relay.test", RelayHttp(URI("https://Relay.test:443"), 1).host)
        assertEquals("relay.test:8443", RelayHttp(URI("https://relay.test:8443"), 1).host)
    }

    @Test
    fun `a roster has the owner and only good keys`() {
        val keys = mapOf(phone.id to phone.signKey, office.id to office.signKey)
        val wrong = listOf(
            { CloudRoster(ROUTE, GROUP, 0, phone.id, keys) },
            { CloudRoster(ROUTE, GROUP, 1, bedroom.id, keys) },
            { CloudRoster(ROUTE.uppercase().replace('5', 'A'), GROUP, 1, phone.id, keys) },
            { CloudRoster(ROUTE, GROUP, 1, phone.id, keys + (bedroom.id to ByteString.copyFromUtf8("key"))) },
        )
        for (make in wrong) assertThrows(IllegalArgumentException::class.java) { val _ = make() }
        assertFalse(CloudRoster(ROUTE, GROUP, 1, phone.id, keys).sign(phone.signer).isEmpty())
    }
}
