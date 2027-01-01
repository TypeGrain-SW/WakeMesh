package dev.wakemesh.channel.link

import com.google.protobuf.ByteString
import dev.wakemesh.channel.PinnedConnection
import dev.wakemesh.channel.SecureFrame
import dev.wakemesh.channel.Watchdog
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/** Without content. The accepting side greets with it, and both sides send it when they have nothing to say. */
private val EMPTY = ByteArray(0)

/**
 * Reads `uint32 length, big-endian | bytes` (RFC section 9).
 *
 * @throws IOException at the end of the stream, or when the length is not allowed. Nothing is allocated then.
 */
internal fun InputStream.readFrame(): ByteArray {
    val data = DataInputStream(this)
    val size = data.readInt()
    if (size !in 0..SecureFrame.MAX_BYTES) throw IOException("frame of ${size.toUInt()} bytes")
    return ByteArray(size).also(data::readFully)
}

/** The bytes for one write, so that the length does not travel in a TLS record of its own. */
internal fun framed(frame: ByteArray): ByteArray =
    ByteBuffer.allocate(Int.SIZE_BYTES + frame.size).putInt(frame.size).put(frame).array()

/** One connection to a member of the group. One thread reads and another one writes. */
internal class PeerLink(
    val peer: String,
    private val connection: PinnedConnection,
    /** Whether this node made the connection. */
    val isDialed: Boolean,
    private val timing: LinkTiming,
) {
    private val outgoing = ArrayBlockingQueue<ByteArray>(MAX_QUEUED)
    private val sinceNanos = System.nanoTime()

    @Volatile
    private var isOpen = true

    val tlsKey: ByteString get() = connection.tlsKey

    /** Where the peer is. Null when the socket has never been connected. */
    val address: InetAddress? = connection.socket.inetAddress

    val ageMs: Long get() = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - sinceNanos)

    /** Does not wait. False when the link is closed or the peer reads too slowly. */
    fun send(frame: ByteArray): Boolean = isOpen && outgoing.offer(frame)

    fun greet() {
        val _ = outgoing.offer(EMPTY)
    }

    /** In TLS 1.3 the client learns only by reading whether the other side has accepted it. */
    fun awaitGreeting() {
        // For a platform where closing the socket does not end the reading at once.
        connection.socket.soTimeout = timing.greetingMs
        Watchdog.limit(timing.greetingMs.toLong(), connection::abort, { SocketTimeoutException("greeting") }) {
            if (DataInputStream(connection.socket.inputStream).readInt() != 0) throw IOException("no greeting")
        }
    }

    /** Returns only with an exception: the link has ended then. */
    fun read(onFrame: (ByteArray) -> Unit): Nothing {
        connection.socket.soTimeout = timing.silenceMs
        val input = connection.socket.inputStream.buffered()
        while (true) {
            val frame = input.readFrame()
            if (frame.isNotEmpty()) onFrame(frame)
        }
    }

    /** Ends when the link is closed. A peer that takes no data for too long closes it. */
    fun write() {
        val output = connection.socket.outputStream
        while (true) {
            val frame = outgoing.poll(timing.keepAliveMs.toLong(), TimeUnit.MILLISECONDS) ?: EMPTY
            if (!isOpen) return
            Watchdog.limit(timing.silenceMs.toLong(), connection::abort, { SocketTimeoutException("write") }) {
                output.write(framed(frame))
                output.flush()
            }
        }
    }

    /** Does not wait. Both threads end soon after. */
    fun abort() {
        isOpen = false
        connection.abort()
        outgoing.clear()
        // Wakes the writer.
        val _ = outgoing.offer(EMPTY)
    }

    fun close() {
        abort()
        connection.close()
    }

    private companion object {
        /** At most 4 MiB. The delivery sends again what does not fit. */
        const val MAX_QUEUED = 64
    }
}
