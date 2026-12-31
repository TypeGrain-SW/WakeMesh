package dev.wakemesh.channel

import com.google.protobuf.ByteString
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyStore
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManager
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class PinnedTlsTest {
    private companion object {
        val stationStore = newKeyStore()
        val phoneStore = newKeyStore()
        val strangerStore = newKeyStore()
    }

    private val station = stationStore.identity
    private val phone = phoneStore.identity
    private val stranger = strangerStore.identity
    private val executor = Executors.newCachedThreadPool()
    private val listener = ServerSocket(0, 50, InetAddress.getLoopbackAddress())

    @AfterEach
    fun close() {
        listener.close()
        executor.shutdownNow()
    }

    private fun trusting(vararg identities: TlsIdentity) = PeerTrust { key -> identities.any { it.key == key } }

    private fun plainSocket() = Socket(listener.inetAddress, listener.localPort).apply { soTimeout = 5_000 }

    /** Greets the client after the handshake: in TLS 1.3 the client learns about a refusal only when it reads. */
    private fun serve(tls: PinnedTls) = executor.submit(
        Callable {
            val connection = tls.accept(listener.accept().apply { soTimeout = 5_000 })
            connection.socket.use {
                it.outputStream.write(7)
                // A client that hangs up right after the handshake may look like the ordinary end of the stream.
                if (it.inputStream.read() != 8) throw IOException("no answer")
            }
            connection.tlsKey
        },
    )

    private fun greet(tls: PinnedTls): ByteString {
        val connection = tls.connect(plainSocket())
        connection.socket.use {
            if (it.inputStream.read() != 7) throw IOException("no greeting")
            it.outputStream.write(8)
        }
        return connection.tlsKey
    }

    private fun assertRefused(block: () -> Any?) {
        val failure = runCatching(block).exceptionOrNull()
        val cause = if (failure is ExecutionException) failure.cause else failure
        assertInstanceOf(IOException::class.java, cause)
    }

    private fun <T> java.util.concurrent.Future<T>.result(): T = get(10, TimeUnit.SECONDS)

    /** A client of any kind that does not follow our rules. */
    private fun foreignClient(keys: Array<KeyManager>?, protocol: String): SSLSocket {
        val context = SSLContext.getInstance("TLS").apply { init(keys, arrayOf(PinnedTrustManager { true }), null) }
        val plain = plainSocket()
        return (context.socketFactory.createSocket(plain, "127.0.0.1", plain.port, true) as SSLSocket).apply {
            enabledProtocols = arrayOf(protocol)
        }
    }

    private fun keyManagers(store: KeyStore) =
        KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            .apply { init(store, PASSWORD.toCharArray()) }.keyManagers

    @Test
    fun `two nodes that know each other connect`() {
        val served = serve(PinnedTls(station, trusting(phone)))
        assertEquals(station.key, greet(PinnedTls(phone, trusting(station))))
        assertEquals(phone.key, served.result())
    }

    @Test
    fun `the station refuses an unknown client`() {
        val served = serve(PinnedTls(station, trusting(phone)))
        assertRefused { greet(PinnedTls(stranger, trusting(station))) }
        assertRefused { served.result() }
    }

    @Test
    fun `the client refuses another station before it sends anything`() {
        val served = serve(PinnedTls(stranger, PeerTrust { true }))
        assertRefused { PinnedTls(phone, trusting(station)).connect(plainSocket()) }
        assertRefused { served.result() }
    }

    @Test
    fun `a client without a certificate is refused`() {
        val served = serve(PinnedTls(station, PeerTrust { true }))
        assertRefused {
            foreignClient(keys = null, protocol = "TLSv1.3").use {
                if (it.inputStream.read() != 7) throw IOException("closed")
            }
        }
        assertRefused { served.result() }
    }

    @Test
    fun `an old protocol is refused even with a known key`() {
        val served = serve(PinnedTls(station, trusting(phone)))
        assertRefused { foreignClient(keyManagers(phoneStore), "TLSv1.2").use { it.startHandshake() } }
        assertRefused { served.result() }
    }

    @Test
    fun `a known certificate without its key is refused`() {
        val served = serve(PinnedTls(station, trusting(phone)))
        val thief = TlsIdentity(stranger.privateKey, phone.certificate)
        assertRefused { greet(PinnedTls(thief, trusting(station))) }
        assertRefused { served.result() }
    }

    @Test
    fun `a revoked node cannot come back with its session ticket`() {
        var isRevoked = false
        val stationTls = PinnedTls(station, PeerTrust { it == phone.key && !isRevoked })
        val phoneTls = PinnedTls(phone, trusting(station))
        repeat(2) {
            val served = serve(stationTls)
            greet(phoneTls)
            assertEquals(phone.key, served.result())
        }
        isRevoked = true
        val served = serve(stationTls)
        assertRefused { greet(phoneTls) }
        assertRefused { served.result() }
    }

    @Test
    fun `the client also forgets a revoked station`() {
        var isRevoked = false
        val stationTls = PinnedTls(station, trusting(phone))
        val phoneTls = PinnedTls(phone, PeerTrust { it == station.key && !isRevoked })
        val first = serve(stationTls)
        greet(phoneTls)
        first.result()
        isRevoked = true
        val second = serve(stationTls)
        assertRefused { phoneTls.connect(plainSocket()) }
        assertRefused { second.result() }
    }

    @Test
    fun `bytes that are not TLS are refused`() {
        val served = serve(PinnedTls(station, trusting(phone)))
        plainSocket().use { socket ->
            socket.outputStream.write("GET / HTTP/1.1\r\n\r\n".encodeToByteArray())
            assertRefused { served.result() }
        }
    }

    @Test
    fun `a silent peer ends with the timeout of the socket`() {
        val served = executor.submit(
            Callable { PinnedTls(station, trusting(phone)).accept(listener.accept().apply { soTimeout = 200 }) },
        )
        plainSocket().use { assertRefused { served.result() } }
    }

    /** Every byte restarts the timeout of the socket. */
    @Test
    fun `a peer that sends byte after byte ends with the limit of the handshake`() {
        val served = executor.submit(
            Callable {
                val plain = listener.accept().apply { soTimeout = 5_000 }
                val start = System.nanoTime()
                assertRefused { PinnedTls(station, trusting(phone), handshakeTimeoutMs = 300).accept(plain) }
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
            },
        )
        plainSocket().use { socket ->
            // The header of a long handshake record, and then its content without an end.
            socket.outputStream.write(byteArrayOf(0x16, 3, 1, 0x40, 0))
            executor.execute {
                val _ = runCatching {
                    while (true) {
                        socket.outputStream.write(1)
                        Thread.sleep(50)
                    }
                }
            }
            val tookMs = served.result()
            assertTrue(tookMs < 2_000, "$tookMs ms")
        }
    }

    @Test
    fun `the trust manager itself refuses an unknown key`() {
        val manager = PinnedTrustManager(trusting(phone))
        manager.checkClientTrusted(arrayOf(phone.certificate), "EC")
        // Only the first certificate belongs to the peer.
        val chain = arrayOf(stranger.certificate, phone.certificate)
        assertThrows<CertificateException> { manager.checkClientTrusted(chain, "EC") }
        assertThrows<CertificateException> { manager.checkServerTrusted(chain, "EC") }
    }

    @Test
    fun `closing does not wait for a silent peer`() {
        val served = executor.submit(
            Callable {
                val connection = PinnedTls(station, trusting(phone)).accept(listener.accept().apply { soTimeout = 60_000 })
                val start = System.nanoTime()
                connection.close()
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
            },
        )
        val silent = PinnedTls(phone, trusting(station)).connect(plainSocket())
        assertTrue(served.result() < 2_000)
        silent.close()
    }

    @Test
    fun `an empty chain is never trusted`() {
        val manager = PinnedTrustManager { true }
        for (chain in listOf(null, emptyArray<X509Certificate>())) {
            assertTrue(runCatching { manager.checkClientTrusted(chain, "EC") }.isFailure)
            assertTrue(runCatching { manager.checkServerTrusted(chain, "EC") }.isFailure)
        }
        assertEquals(0, manager.acceptedIssuers.size)
    }
}
