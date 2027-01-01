package dev.wakemesh.channel.cloud

import java.io.IOException

/** Where the device keeps what it got from the relay. */
interface CloudInboxStore {
    fun position(): CloudPosition

    /**
     * In one transaction, which is over when this returns.
     *
     * @param isLost frames are missing before [position]. The mark must stay until the device has compared its whole
     * state with the others, also over a restart: the relay does not tell of this loss again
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
     * Returns when nothing is waiting any more. One call at a time.
     *
     * @throws IOException also after a part of the frames. What was saved stays, and the next call continues there
     */
    fun pull() {
        var position = store.position()
        var losses = 0
        while (true) {
            when (val answer = relay.read(position)) {
                is CloudRead.Lost -> {
                    if (++losses > MAX_LOSSES) throw IOException("the relay does not accept its own position")
                    position = answer.position
                    // A group that was made again counts from the beginning.
                    confirmed = 0
                    store.save(emptyList(), position, isLost = true)
                }
                is CloudRead.Page -> {
                    val next = CloudPosition(answer.frames.lastOrNull()?.cursor ?: position.cursor, answer.newLosses ?: position.losses)
                    if (next != position) store.save(answer.frames.map { it.bytes }, next, isLost = answer.newLosses != null)
                    position = next
                    // Also without new frames: the process may have ended between the saving and the receipt.
                    confirm(position.cursor)
                    if (!answer.hasMore || answer.frames.isEmpty()) return
                }
            }
        }
    }

    private fun confirm(cursor: Long) {
        if (cursor > confirmed && relay.confirm(cursor)) confirmed = cursor
    }

    private companion object {
        /** In one call. More losses after the first one come together with a page. */
        const val MAX_LOSSES = 3
    }
}
