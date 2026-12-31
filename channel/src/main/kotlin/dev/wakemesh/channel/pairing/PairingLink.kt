package dev.wakemesh.channel.pairing

import com.google.protobuf.InvalidProtocolBufferException
import dev.wakemesh.channel.PinnedConnection
import dev.wakemesh.channel.Watchdog
import dev.wakemesh.protocol.v1.PairingMessage
import dev.wakemesh.protocol.v1.PairingRefused
import dev.wakemesh.protocol.wireValueOrNull
import java.io.Closeable
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.net.SocketTimeoutException
import java.nio.ByteBuffer

/** Why a pairing ended. The names up to [STORAGE_ERROR] also travel in `PairingRefused.reason`. */
enum class PairingFailure {
    WRONG_NONCE,

    /** Another device was faster. */
    ALREADY_USED,

    /** The invitation has expired or was cancelled. */
    CLOSED,

    /** The owner said no on the other device. */
    DECLINED,

    /** The other device does not follow the protocol. */
    INVALID,
    UNSUPPORTED_VERSION,

    /** The station could not save the composition. */
    STORAGE_ERROR,

    /** No answer in time. */
    TIMEOUT,

    /** The connection failed, or the key is not the one of the QR code. */
    CONNECTION,
}

class PairingException(val failure: PairingFailure, cause: Throwable? = null) : Exception(failure.name, cause)

/** The storage of the caller may fail in its own way. */
internal fun storing(store: () -> Unit) = try {
    store()
} catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
    throw PairingException(PairingFailure.STORAGE_ERROR, e)
}

/** Messages of a pairing over one connection. Blocking, not thread-safe except for [close] and [abort]. */
internal class PairingLink(
    private val connection: PinnedConnection,
    private val hangUpTimeoutMs: Long = HANG_UP_TIMEOUT_MS,
) : Closeable {
    val peerKey get() = connection.tlsKey
    private val input = connection.socket.inputStream
    private val output = DataOutputStream(connection.socket.outputStream)

    fun send(message: PairingMessage) = connected(SEND_TIMEOUT_MS) {
        val bytes = message.toByteArray()
        output.writeInt(bytes.size)
        output.write(bytes)
        output.flush()
    }

    /** @throws PairingException also when the peer refuses or sends another message than [expected]. */
    fun receive(expected: PairingMessage.BodyCase, timeoutMs: Long): PairingMessage {
        val waitMs = timeoutMs.coerceIn(1, MAX_WAIT_MS)
        // The socket reports an ordinary timeout first, and then the peer can still be told.
        val bytes = connected(waitMs + GRACE_MS) {
            val deadlineNs = System.nanoTime() + waitMs * 1_000_000
            val size = ByteBuffer.wrap(read(Int.SIZE_BYTES, deadlineNs)).getInt()
            // Checked before the memory is allocated.
            if (size !in 1..MAX_MESSAGE_BYTES) throw PairingException(PairingFailure.INVALID)
            read(size, deadlineNs)
        }
        val message = try {
            PairingMessage.parseFrom(bytes)
        } catch (e: InvalidProtocolBufferException) {
            throw PairingException(PairingFailure.INVALID, e)
        }
        if (message.bodyCase == PairingMessage.BodyCase.REFUSED) {
            // The peer waits for it, see closeAfterPeer.
            close()
            throw PairingException(message.refused.failure())
        }
        if (message.bodyCase != expected) throw PairingException(PairingFailure.INVALID)
        return message
    }

    /** One limit for the whole message: a peer that sends byte by byte must not hold the pairing. */
    private fun read(size: Int, deadlineNs: Long): ByteArray {
        val bytes = ByteArray(size)
        var count = 0
        while (count < size) {
            val leftMs = (deadlineNs - System.nanoTime()) / 1_000_000
            if (leftMs <= 0) throw SocketTimeoutException()
            connection.socket.soTimeout = leftMs.toInt()
            val read = input.read(bytes, count, size - count)
            if (read < 0) throw EOFException()
            count += read
        }
        return bytes
    }

    /**
     * For the side that has sent the last message. Closing at once can destroy a message that the peer has not
     * read yet, so the peer hangs up first. Whatever it still sends is ignored, and a silent peer gets only
     * [hangUpTimeoutMs].
     */
    fun closeAfterPeer() {
        try {
            connected(hangUpTimeoutMs) {
                connection.socket.soTimeout = hangUpTimeoutMs.toInt()
                val ignored = ByteArray(1024)
                while (input.read(ignored) >= 0) {
                    // Until the peer hangs up.
                }
            }
        } catch (_: PairingException) {
            // Lost or too slow. There is nothing more to say.
        }
        close()
    }

    /** Tells the peer why and hangs up. The connection may be gone already. */
    fun refuse(failure: PairingFailure) {
        try {
            send(PairingMessage.newBuilder().setRefused(PairingRefused.newBuilder().setReason(failure.name)).build())
        } catch (_: PairingException) {
            // The peer sees the closed connection instead.
            return close()
        }
        closeAfterPeer()
    }

    override fun close() = connection.close()

    /** Hangs up without a word and without blocking. */
    fun abort() = connection.abort()

    private fun PairingRefused.failure(): PairingFailure =
        wireValueOrNull<PairingFailure>(reason)?.takeIf { it <= PairingFailure.STORAGE_ERROR } ?: PairingFailure.INVALID

    private fun <T> connected(limitMs: Long, block: () -> T): T = try {
        Watchdog.limit(limitMs, connection::abort, { SocketTimeoutException() }, block)
    } catch (e: SocketTimeoutException) {
        throw PairingException(PairingFailure.TIMEOUT, e)
    } catch (e: IOException) {
        throw PairingException(PairingFailure.CONNECTION, e)
    }

    companion object {
        const val HANG_UP_TIMEOUT_MS = 2_000L

        /** The largest message carries a composition: 48 KiB with a signature of 4 KiB. */
        private const val MAX_MESSAGE_BYTES = 56 * 1024
        private const val SEND_TIMEOUT_MS = 10_000L
        private const val GRACE_MS = 500L
        private const val MAX_WAIT_MS = PairingInvitation.LIFETIME_MS
    }
}
