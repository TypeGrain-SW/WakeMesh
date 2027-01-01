package dev.wakemesh.channel.cloud

import dev.wakemesh.channel.Watchdog
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** What the server sends over a [RelaySocket]. */
internal sealed interface SocketMessage {
    class Binary(val bytes: ByteArray) : SocketMessage

    /** The server has ended the connection. [code] is [RelaySocket.NO_CODE] when it gave none. */
    data class Close(val code: Int) : SocketMessage
}

/** The answer to the request for a connection that was not granted. */
internal class UpgradeRefused(val status: Int, val retryAfter: String?) : IOException("no connection, status $status")

/**
 * The client side of one WebSocket (RFC 6455), only as far as the relay needs it: binary messages, no extensions.
 *
 * Own code, because the common libraries read a message of any length and offer compression: a broken relay could
 * use up the memory of the process that rings (ADR-008). Here a message has at most [maxMessage] bytes.
 *
 * One thread calls [read]. [send] and [close] may come from any thread.
 *
 * @param closeNow ends the connection without waiting for anything
 */
internal class RelaySocket private constructor(
    private val input: ActiveInput,
    private val output: OutputStream,
    private val maxMessage: Int,
    private val closeNow: () -> Unit,
) : AutoCloseable {
    private val data = DataInputStream(input)
    private val random = SecureRandom()
    private val writing = ReentrantLock()
    private val pinger = ScheduledThreadPoolExecutor(1) { task -> Thread(task, "wakemesh-cloud-ping").apply { isDaemon = true } }

    /** Without an answer the other side may be gone for hours before the system notices. */
    private fun keepAlive(intervalMs: Long) {
        var seenAtPing = -1L
        val check = Runnable {
            val seen = input.total
            if (seen == seenAtPing) {
                close()
            } else {
                seenAtPing = seen
                // A blocked writer is as good as a ping: nothing comes back either, and the next round ends it.
                if (writing.tryLock()) {
                    try {
                        // The write may block too, and then there would be no next round.
                        Watchdog.limit(intervalMs, ::close, { IOException("ping", it) }) { write(PING, ByteArray(0)) }
                    } catch (@Suppress("TooGenericExceptionCaught") _: Exception) {
                        // Any fault: one that got out of here would end all later rounds without a word.
                        close()
                    } finally {
                        writing.unlock()
                    }
                }
            }
        }
        val _ = pinger.scheduleWithFixedDelay(check, intervalMs, intervalMs, TimeUnit.MILLISECONDS)
    }

    /**
     * Waits for the next message.
     *
     * @throws IOException when the connection is lost, closed here, or the server breaks the protocol
     */
    fun read(): SocketMessage {
        var message: ByteArrayOutputStream? = null
        while (true) {
            val first = data.readUnsignedByte()
            val second = data.readUnsignedByte()
            val isLast = first and FIN != 0
            val code = first and OPCODE
            if (first and RESERVED != 0) throw IOException("an extension that was not agreed")
            if (second and MASKED != 0) throw IOException("a masked frame from the server")
            val size = readSize(second and SHORT_SIZE)
            if (code >= CLOSE) {
                if (!isLast || size > MAX_CONTROL) throw IOException("bad control frame")
                val body = ByteArray(size.toInt()).also(data::readFully)
                when (code) {
                    CLOSE -> return answerClose(body)
                    PING -> writing.withLock { write(PONG, body) }
                    PONG -> Unit
                    else -> throw IOException("frame of type $code")
                }
                continue
            }
            if (code != (if (message == null) BINARY else CONTINUATION)) throw IOException("frame of type $code")
            val whole = message ?: ByteArrayOutputStream()
            if (size > maxMessage - whole.size()) throw IOException("message of more than $maxMessage bytes")
            whole.write(ByteArray(size.toInt()).also(data::readFully))
            if (isLast) return SocketMessage.Binary(whole.toByteArray())
            message = whole
        }
    }

    fun send(bytes: ByteArray) = writing.withLock { write(BINARY, bytes) }

    override fun close() {
        pinger.shutdownNow()
        closeNow()
    }

    private fun readSize(short: Int): Long {
        val size = when (short) {
            SIZE_16 -> data.readUnsignedShort().toLong()
            SIZE_64 -> data.readLong()
            else -> short.toLong()
        }
        if (size < 0) throw IOException("bad size of a frame")
        return size
    }

    private fun answerClose(body: ByteArray): SocketMessage {
        if (body.size == 1) throw IOException("bad close frame")
        val code = if (body.isEmpty()) NO_CODE else ByteBuffer.wrap(body).getShort().toInt() and 0xffff
        try {
            writing.withLock { write(CLOSE, body.copyOf(minOf(body.size, Short.SIZE_BYTES))) }
        } catch (_: IOException) {
            // The server is gone already. Its reason is known.
        }
        close()
        return SocketMessage.Close(code)
    }

    /** Call it under [writing]. A client has to mask what it sends. */
    private fun write(code: Int, body: ByteArray) {
        require(body.size <= MAX_CONTROL) { "message of ${body.size} bytes" }
        val mask = ByteArray(MASK_BYTES).also(random::nextBytes)
        val frame = ByteBuffer.allocate(2 + MASK_BYTES + body.size)
        frame.put((FIN or code).toByte()).put((MASKED or body.size).toByte()).put(mask)
        body.forEachIndexed { i, byte -> frame.put((byte.toInt() xor mask[i % MASK_BYTES].toInt()).toByte()) }
        output.write(frame.array())
        output.flush()
    }

    /** Counts what has come, for [keepAlive]. */
    private class ActiveInput(source: InputStream) : FilterInputStream(source) {
        @Volatile
        var total = 0L
            private set

        override fun read(): Int = super.read().also { if (it >= 0) total++ }

        override fun read(target: ByteArray, offset: Int, length: Int): Int =
            super.read(target, offset, length).also { if (it > 0) total += it }
    }

    companion object {
        const val NO_CODE = 1005

        /**
         * Asks the server behind the open streams for a connection. The caller limits the time.
         *
         * @throws UpgradeRefused when it answers something else
         */
        fun open(
            input: InputStream,
            output: OutputStream,
            path: String,
            headers: Map<String, String>,
            maxMessage: Int,
            pingMs: Long,
            closeNow: () -> Unit,
        ): RelaySocket {
            val key = Base64.getEncoder().encodeToString(ByteArray(KEY_BYTES).also(SecureRandom()::nextBytes))
            val upgrade = mapOf(
                "Connection" to "Upgrade",
                "Upgrade" to "websocket",
                "Sec-WebSocket-Version" to "13",
                "Sec-WebSocket-Key" to key,
            )
            HttpWire.writeRequest(output, "GET", path, headers + upgrade)

            val source = ActiveInput(input)
            val head = HttpWire.readHead(source)
            if (head.status != HttpWire.SWITCHING) throw UpgradeRefused(head.status, head.fields["retry-after"])
            if (!head.fields["upgrade"].equals("websocket", ignoreCase = true) || head.fields["sec-websocket-accept"] != accept(key)) {
                throw IOException("not an answer to this request")
            }
            if ("sec-websocket-extensions" in head.fields) throw IOException("an extension that was not asked for")
            return RelaySocket(source, output, maxMessage, closeNow).also { it.keepAlive(pingMs) }
        }

        private fun accept(key: String): String =
            Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1").digest("$key$ACCEPT_SUFFIX".encodeToByteArray()))

        private const val KEY_BYTES = 16
        private const val MASK_BYTES = 4

        /** Fixed by RFC 6455. */
        private const val ACCEPT_SUFFIX = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

        private const val FIN = 0x80
        private const val RESERVED = 0x70
        private const val OPCODE = 0x0f
        private const val MASKED = 0x80
        private const val SHORT_SIZE = 0x7f
        private const val SIZE_16 = 126
        private const val SIZE_64 = 127
        private const val MAX_CONTROL = 125

        private const val CONTINUATION = 0
        private const val BINARY = 2
        private const val CLOSE = 8
        private const val PING = 9
        private const val PONG = 10
    }
}
