package dev.wakemesh.channel.cloud

import dev.wakemesh.channel.Watchdog
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

internal class RelayAnswer(val status: Int, val body: ByteArray, private val headers: (String) -> String?) {
    fun header(name: String): String? = headers(name)

    /**
     * A field of the flat JSON of the relay, which has only numbers and words without escapes (ADR-008).
     *
     * @throws IOException when it is not there
     */
    fun word(name: String): String = field("\"$name\"\\s*:\\s*\"([A-Za-z0-9_-]{1,128})\"") ?: throw IOException("no $name in the answer")

    fun number(name: String): Long =
        field("\"$name\"\\s*:\\s*([0-9]{1,16})[,}\\s]")?.let(::relayNumber) ?: throw IOException("no $name in the answer")

    private fun field(pattern: String): String? = Regex(pattern).find(body.decodeToString())?.groupValues?.get(1)
}

/** Null for what the relay would refuse. Once such a number is saved, every later request would fail. */
internal fun relayNumber(text: String): Long? = text.toLongOrNull()?.takeIf { it in 0..MAX_RELAY_NUMBER }

/** The largest whole number that JavaScript counts exactly. */
internal const val MAX_RELAY_NUMBER = 9_007_199_254_740_991L

/** One request at a time on the calling thread. Follows no redirects: the signature is for this server only. */
internal class RelayHttp(
    private val base: URI,
    private val timeoutMs: Int,
    private val tls: SSLSocketFactory = SSLSocketFactory.getDefault() as SSLSocketFactory,
    private val addresses: (String) -> Array<InetAddress> = InetAddress::getAllByName,
    private val newSocket: () -> Socket = ::Socket,
) {
    /** The name of the server as it sees itself. */
    val host: String

    init {
        val name = requireNotNull(base.host) { "no host" }.lowercase()
        require(base.scheme == "https" || (base.scheme == "http" && name == LOOPBACK)) { "the relay needs https" }
        require(base.rawUserInfo == null && base.rawQuery == null && base.rawFragment == null && base.rawPath.isNullOrEmpty()) {
            "only the address of the server"
        }
        val isDefaultPort = base.port == -1 || base.port == base.toURL().defaultPort
        host = if (isDefaultPort) name else "$name:${base.port}"
    }

    /** Some services refuse a client without a name. It says nothing of the device. */
    private val common = mapOf("Host" to host, "User-Agent" to "WakeMesh")

    fun request(method: String, path: String, headers: Map<String, String>, body: ByteArray?, maxAnswer: Int): RelayAnswer =
        connected { plain, socket ->
            try {
                val size = if (body == null) emptyMap() else mapOf("Content-Length" to body.size.toString())
                HttpWire.writeRequest(socket.getOutputStream(), method, path, common + ("Connection" to "close") + size + headers, body)
                val input = socket.getInputStream().buffered()
                val head = HttpWire.readHead(input)
                RelayAnswer(head.status, HttpWire.readBody(input, head, maxAnswer)) { head.fields[it.lowercase()] }
            } finally {
                closeBoth(plain, socket)
            }
        }

    /**
     * Opens a live connection. The time limit is for the opening only.
     *
     * @param pingMs how often a silent connection is checked. One that gives no sign until the next check is closed
     */
    fun connect(path: String, headers: Map<String, String>, maxMessage: Int, pingMs: Long): RelaySocket =
        connected { plain, socket ->
            RelaySocket.open(
                socket.getInputStream().buffered(), socket.getOutputStream(), path, common + headers, maxMessage, pingMs,
                closeNow = { closeBoth(plain, socket) },
            )
        }

    /**
     * Runs [use] with a new connection, all of it within the time limit. When the time is over, the socket is closed,
     * and that ends every wait, however slowly the server sends. `HttpURLConnection` cannot do it: a part of its
     * waits goes on after `disconnect`. A failure closes the socket too.
     */
    private fun <T> connected(use: (plain: Socket, socket: Socket) -> T): T {
        val current = AtomicReference<Socket?>()
        val isLate = AtomicBoolean()
        val abort: () -> Unit = {
            isLate.set(true)
            current.get()?.closeQuietly()
        }
        try {
            return Watchdog.limit(timeoutMs.toLong(), abort, { SocketTimeoutException("relay") }) {
                val plain = dial(current, isLate)
                use(plain, if (base.scheme == "https") secure(plain) else plain)
            }
        } catch (e: IOException) {
            current.get()?.closeQuietly()
            throw e
        } catch (e: RuntimeException) {
            // The platform TLS reports some faults without a checked exception.
            current.get()?.closeQuietly()
            throw IOException("no connection", e)
        }
    }

    /** In this order: closing TLS alone could wait for the other side. */
    private fun closeBoth(plain: Socket, socket: Socket) {
        plain.closeQuietly()
        socket.closeQuietly()
    }

    /** One of the addresses may not work, often that of IPv6. */
    private fun dial(current: AtomicReference<Socket?>, isLate: AtomicBoolean): Socket {
        val port = if (base.port == -1) base.toURL().defaultPort else base.port
        var failure: IOException? = null
        for (address in addresses(base.host)) {
            val socket = newSocket()
            current.set(socket)
            if (isLate.get()) break
            try {
                socket.connect(InetSocketAddress(address, port), minOf(timeoutMs / CONNECT_ATTEMPTS, CONNECT_MS))
                // Receipts are small and must not wait for each other.
                socket.tcpNoDelay = true
                return socket
            } catch (e: IOException) {
                socket.closeQuietly()
                failure = e
            }
        }
        throw failure ?: SocketTimeoutException("relay")
    }

    /** The certificate has to belong to the name, which a plain socket does not check by itself. */
    private fun secure(plain: Socket): Socket {
        val port = plain.port
        val socket = tls.createSocket(plain, base.host, port, true) as SSLSocket
        socket.sslParameters = socket.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
        socket.startHandshake()
        return socket
    }

    private fun Socket.closeQuietly() = try {
        close()
    } catch (_: IOException) {
        // It is over in any case.
    }

    private companion object {
        /** For tests with a local relay. */
        const val LOOPBACK = "127.0.0.1"

        /** At least so many addresses fit into the time limit when none of them answers. */
        const val CONNECT_ATTEMPTS = 3

        /** Leaves time for the others, TLS and the answer when a network drops all packets to some addresses. */
        const val CONNECT_MS = 5_000
    }
}
