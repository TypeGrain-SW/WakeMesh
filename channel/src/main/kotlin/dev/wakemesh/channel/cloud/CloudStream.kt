package dev.wakemesh.channel.cloud

import dev.wakemesh.channel.SecureFrame
import java.io.IOException
import java.nio.ByteBuffer

/** Why the relay has ended a live connection. No reason means a removal from the group (ADR-008). */
enum class CloudEnd {
    /** This device has opened another one. */
    REPLACED,

    /** Frames were lost. Read the mailbox with [CloudInbox.pull] at once, it tells where to continue. */
    LOST,

    /** The relay does not let this device in any more. */
    ACCESS_ENDED,

    /** Anything else, for example a restart of the relay. */
    OTHER,
}

internal sealed interface CloudNews {
    class Frame(val frame: CloudFrame) : CloudNews

    data class End(val reason: CloudEnd) : CloudNews
}

/** A live connection to the mailbox of this device: a new frame comes at once. */
internal class CloudStream(private val socket: RelaySocket, after: Long) : AutoCloseable {
    private var last = after

    /** Waits. @throws IOException when the connection is lost or was closed here */
    fun next(): CloudNews = when (val message = socket.read()) {
        is SocketMessage.Binary -> CloudNews.Frame(frameOf(message.bytes))
        is SocketMessage.Close -> CloudNews.End(
            when (message.code) {
                REPLACED -> CloudEnd.REPLACED
                RESYNC_REQUIRED -> CloudEnd.LOST
                ACCESS_ENDED -> CloudEnd.ACCESS_ENDED
                else -> CloudEnd.OTHER
            },
        )
    }

    /** Everything up to [cursor], which came from here, is stored. */
    fun confirm(cursor: Long) = socket.send(ByteBuffer.allocate(Long.SIZE_BYTES).putLong(cursor).array())

    override fun close() = socket.close()

    private fun frameOf(message: ByteArray): CloudFrame {
        if (message.size <= Long.SIZE_BYTES) throw IOException("message of ${message.size} bytes")
        val cursor = ByteBuffer.wrap(message).getLong()
        if (cursor <= last || cursor > MAX_RELAY_NUMBER) throw IOException("the frames are not in order")
        last = cursor
        return CloudFrame(cursor, message.copyOfRange(Long.SIZE_BYTES, message.size))
    }

    companion object {
        const val MAX_MESSAGE = Long.SIZE_BYTES + SecureFrame.MAX_BYTES

        // `CLOSE` of the relay.
        private const val REPLACED = 4000
        private const val ACCESS_ENDED = 4403
        private const val RESYNC_REQUIRED = 4410
    }
}
