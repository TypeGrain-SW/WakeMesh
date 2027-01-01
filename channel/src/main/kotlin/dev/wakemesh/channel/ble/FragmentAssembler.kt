package dev.wakemesh.channel.ble

import java.io.ByteArrayOutputStream

/**
 * Joins the parts that one connection delivers. GATT keeps their order, so a missing or repeated part means an error:
 * the whole frame is dropped and the sender repeats it. The result is still not trusted: [dev.wakemesh.channel.FrameOpener]
 * checks the signature. Not thread-safe.
 *
 * @param nowMs monotonic time.
 */
class FragmentAssembler(private val nowMs: () -> Long) {
    /** Least recently continued first. */
    private val transfers = LinkedHashMap<Int, Transfer>()

    /** The frame when this was its last part, or null. Broken parts are ignored together with their frame. */
    fun accept(data: ByteArray): ByteArray? {
        val now = nowMs()
        transfers.values.removeAll { now - it.continuedMs >= TIMEOUT_MS }
        val fragment = Fragment.parse(data) ?: return null
        val known = transfers.remove(fragment.transferId)
        val transfer = when {
            fragment.index == 0 -> Transfer(fragment.count, fragment.totalLength)
            known != null && known.isContinuedBy(fragment) -> known
            else -> return null
        }
        if (!transfer.add(fragment, now)) return null
        if (transfer.isComplete) return transfer.toBytes()
        // The sender has abandoned the one that waits longest: it never has more than two on their way.
        if (transfers.size == MAX_TRANSFERS) transfers.remove(transfers.keys.first())
        transfers[fragment.transferId] = transfer
        return null
    }

    private class Transfer(private val count: Int, private val totalLength: Int) {
        // Grows with the received data: a promise of a long frame takes no memory.
        private val received = ByteArrayOutputStream()
        private var nextIndex = 0
        var continuedMs = 0L
            private set

        val isComplete: Boolean get() = nextIndex == count

        fun isContinuedBy(fragment: Fragment) =
            fragment.index == nextIndex && fragment.count == count && fragment.totalLength == totalLength

        /** False when the parts cannot give exactly the promised length. */
        fun add(fragment: Fragment, now: Long): Boolean {
            received.write(fragment.bytes)
            nextIndex++
            continuedMs = now
            val partsLeft = count - nextIndex
            val bytesLeft = totalLength - received.size()
            return if (partsLeft == 0) bytesLeft == 0 else bytesLeft >= partsLeft
        }

        fun toBytes(): ByteArray = received.toByteArray()
    }

    private companion object {
        /** Without a new part. A large frame over a small MTU takes longer than that as a whole. */
        const val TIMEOUT_MS = 10_000L
        const val MAX_TRANSFERS = 2
    }
}
