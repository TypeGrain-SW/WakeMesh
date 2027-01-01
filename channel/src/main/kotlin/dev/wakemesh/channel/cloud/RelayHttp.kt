package dev.wakemesh.channel.cloud

import dev.wakemesh.channel.Watchdog
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URI
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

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
internal class RelayHttp(private val base: URI, private val timeoutMs: Int) {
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

    fun request(method: String, path: String, headers: Map<String, String>, body: ByteArray?, maxAnswer: Int): RelayAnswer {
        val connection = base.resolve(path).toURL().openConnection() as HttpURLConnection
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.toLong())
        val isOver = AtomicBoolean()
        // Ends the wait for the status. It may have to wait itself, and then the watchdog must not. Repeated, because
        // it does nothing while the request has no connection yet.
        val abort = {
            val _ = thread(name = "wakemesh-cloud-abort", isDaemon = true) {
                while (!isOver.get()) {
                    connection.disconnect()
                    Thread.sleep(ABORT_PAUSE_MS)
                }
            }
        }
        return Watchdog.limit(timeoutMs.toLong(), abort, { SocketTimeoutException("relay") }) {
            try {
                connection.exchange(method, headers, body, maxAnswer, deadline)
            } finally {
                isOver.set(true)
            }
        }
    }

    private fun HttpURLConnection.exchange(
        method: String,
        headers: Map<String, String>,
        body: ByteArray?,
        maxAnswer: Int,
        deadlineNanos: Long,
    ): RelayAnswer {
        instanceFollowRedirects = false
        useCaches = false
        connectTimeout = timeoutMs
        readTimeout = timeoutMs
        requestMethod = method
        headers.forEach(::setRequestProperty)
        if (body != null) {
            doOutput = true
            outputStream.use { it.write(body) }
        }
        val status = responseCode
        if (status < 0) throw IOException("not an HTTP answer")
        val stream = if (status < HttpURLConnection.HTTP_BAD_REQUEST) inputStream else errorStream
        return RelayAnswer(status, stream?.use { it.readUpTo(maxAnswer, deadlineNanos) } ?: ByteArray(0), ::getHeaderField)
    }

    /**
     * Does not believe the length in the header. Looks at the clock itself: [HttpURLConnection.disconnect] does not
     * end the reading of a body that comes slowly.
     */
    private fun InputStream.readUpTo(limit: Int, deadlineNanos: Long): ByteArray {
        val bytes = ByteArrayOutputStream()
        val chunk = ByteArray(CHUNK_BYTES)
        while (true) {
            val size = read(chunk)
            if (size < 0) return bytes.toByteArray()
            bytes.write(chunk, 0, size)
            if (bytes.size() > limit) throw IOException("answer of more than $limit bytes")
            if (System.nanoTime() - deadlineNanos > 0) throw SocketTimeoutException("relay")
        }
    }

    private companion object {
        /** For tests with a local relay. */
        const val LOOPBACK = "127.0.0.1"
        const val CHUNK_BYTES = 16 * 1024
        const val ABORT_PAUSE_MS = 50L
    }
}
