package dev.wakemesh.channel.cloud

import java.io.IOException

/** Where the device keeps what it got from the relay. */
interface CloudInboxStore {
    fun position(): CloudPosition

    /**
     * In one transaction, which is over when this returns.
     *
     * @param isLost frames are missing before [position]. The mark must stay until the device has compared its whole
     * state with the others, also over a restart: the relay does not tell of this loss again. A comparison that began
     * before this call does not count, also when the number of the losses is the same
     */
    fun save(frames: List<ByteArray>, position: CloudPosition, isLost: Boolean)
}

/**
 * Takes the frames out of the relay, each at least once.
 *
 * A loss is first written down, and then the reading goes on at once. The comparison comes later and can use the relay
 * too: if it had to come first, two devices that meet only in the cloud would wait for each other for ever.
 */
class CloudInbox(private val relay: CloudRelay, private val store: CloudInboxStore) {
    /** Newest cursor that the relay knows to be stored here. Volatile: after a restart it is told once more. */
    private var confirmed = 0L

    /**
     * One call at a time.
     *
     * @return true when more may be waiting. A relay that always has more must not hold the thread
     * @throws IOException also after a part of the frames. What was saved stays, and the next call continues there
     */
    fun pull(): Boolean {
        var position = store.position()
        var losses = 0
        var pages = 0
        while (pages < MAX_PAGES) {
            when (val answer = relay.read(position)) {
                is CloudRead.Lost -> {
                    if (++losses > MAX_LOSSES) throw IOException("the relay does not accept its own position")
                    position = answer.position
                    // A group that was made again counts from the beginning.
                    confirmed = 0
                    store.save(emptyList(), position, isLost = true)
                }
                is CloudRead.Page -> {
                    pages++
                    val next = CloudPosition(answer.frames.lastOrNull()?.cursor ?: position.cursor, answer.newLosses ?: position.losses)
                    if (next != position) store.save(answer.frames.map { it.bytes }, next, isLost = answer.newLosses != null)
                    position = next
                    // Also without new frames: the process may have ended between the saving and the receipt.
                    confirm(position.cursor)
                    if (!answer.hasMore || answer.frames.isEmpty()) return false
                }
            }
        }
        return true
    }

    /**
     * Waits for new frames over a live connection and saves each at once, until the connection ends. Never together
     * with [pull], and best right after it.
     *
     * @param onOpen gets what ends the waiting from another thread; this call then throws
     * @throws IOException when the connection fails or is lost. What was saved stays
     */
    fun listen(onOpen: (AutoCloseable) -> Unit): CloudEnd {
        val position = store.position()
        // The relay keeps only a few frames without a receipt on their way, and counts the old ones too.
        confirm(position.cursor)
        val opened = try {
            relay.stream(position)
        } catch (e: CloudRefusal) {
            if (e.status == GONE) return CloudEnd.LOST
            throw e
        }
        opened.use { stream ->
            onOpen(stream)
            while (true) {
                when (val news = stream.next()) {
                    is CloudNews.End -> return news.reason
                    is CloudNews.Frame -> {
                        val cursor = news.frame.cursor
                        store.save(listOf(news.frame.bytes), position.copy(cursor = cursor), isLost = false)
                        stream.confirm(cursor)
                    }
                }
            }
        }
    }

    private fun confirm(cursor: Long) {
        if (cursor > confirmed && relay.confirm(cursor)) confirmed = cursor
    }

    private companion object {
        const val GONE = 410

        /** In one call. More losses after the first one come together with a page. */
        const val MAX_LOSSES = 3

        /** In one call. An honest relay keeps no more: 128 frames of each of 15 senders, 32 on a page. */
        const val MAX_PAGES = 64
    }
}
