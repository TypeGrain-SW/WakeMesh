package dev.wakemesh.channel.ble

import dev.wakemesh.channel.SecureFrame

/**
 * Cuts frames for one connection. An urgent frame (Stop or Snooze) goes between the parts of an ordinary one, so a long
 * schedule does not delay it. At most one frame of each kind is on its way: the receiver assembles only two at once.
 *
 * After an error the connection is closed, and the delivery sends the whole frame again through a new sender.
 * Not thread-safe.
 *
 * @param maxBytes what one write can carry: the MTU without the 3 bytes of ATT, and at most 512.
 */
class FragmentSender(maxBytes: Int) {
    private val partBytes = maxBytes - Fragment.HEADER_BYTES
    private val urgent = ArrayDeque<ByteArray>()
    private val ordinary = ArrayDeque<ByteArray>()
    private var currentUrgent: Transfer? = null
    private var currentOrdinary: Transfer? = null
    private var lastTransferId = 0

    init {
        require(maxBytes in Fragment.MIN_SIZE..MAX_ATTRIBUTE_BYTES) { "$maxBytes bytes" }
    }

    /** False when the peer takes frames too slowly. */
    fun offer(frame: ByteArray, isUrgent: Boolean): Boolean {
        require(frame.size in 1..SecureFrame.MAX_BYTES) { "frame of ${frame.size} bytes" }
        val queue = if (isUrgent) urgent else ordinary
        return queue.size < MAX_QUEUED && queue.add(frame)
    }

    /** The next write, or null when everything is sent. Call it after the earlier write was confirmed. */
    fun next(): ByteArray? {
        currentUrgent = currentUrgent?.takeUnless { it.isSent } ?: urgent.removeFirstOrNull()?.let(::start)
        currentUrgent?.let { return it.next() }
        currentOrdinary = currentOrdinary?.takeUnless { it.isSent } ?: ordinary.removeFirstOrNull()?.let(::start)
        return currentOrdinary?.next()
    }

    private fun start(frame: ByteArray) = Transfer(++lastTransferId, frame)

    private inner class Transfer(private val id: Int, private val frame: ByteArray) {
        private val count = (frame.size + partBytes - 1) / partBytes
        private var index = 0

        val isSent: Boolean get() = index == count

        fun next(): ByteArray {
            val start = index * partBytes
            val part = frame.copyOfRange(start, minOf(start + partBytes, frame.size))
            return Fragment(id, index++, count, frame.size, part).toBytes()
        }
    }

    private companion object {
        /** The largest value of a GATT attribute. */
        const val MAX_ATTRIBUTE_BYTES = 512

        /** At most 1 MiB of each kind. */
        const val MAX_QUEUED = 16
    }
}
