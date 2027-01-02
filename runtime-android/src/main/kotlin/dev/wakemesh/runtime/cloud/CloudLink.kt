package dev.wakemesh.runtime.cloud

import dev.wakemesh.channel.FrameSigner
import dev.wakemesh.channel.cloud.CloudEnd
import dev.wakemesh.channel.cloud.CloudInbox
import dev.wakemesh.channel.cloud.CloudInboxStore
import dev.wakemesh.channel.cloud.CloudPosition
import dev.wakemesh.channel.cloud.CloudRelay
import java.io.IOException
import java.net.URI
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

/** Takes what came out of the mailbox of this node. */
interface CloudSink {
    fun position(): CloudPosition

    /** See [CloudInboxStore.save]. @throws IOException when nothing may be confirmed to the relay */
    suspend fun save(frames: List<ByteArray>, position: CloudPosition, isLost: Boolean)
}

/** The relay as one device of one group sees it. Every function throws an [IOException] when it fails. */
interface CloudLink {
    suspend fun createGroup(enrollKey: String, roster: ByteArray)

    suspend fun replaceRoster(roster: ByteArray)

    suspend fun deleteGroup()

    suspend fun send(frame: ByteArray, key: String, ttlSeconds: Long)

    /** @return true when more may be waiting */
    suspend fun pull(sink: CloudSink): Boolean

    /** Returns when the connection ends. */
    suspend fun listen(sink: CloudSink): CloudEnd
}

/** Blocks threads that are made for it. A request that has begun is waited for, also after a cancellation. */
internal class RelayLink(server: URI, route: String, deviceId: String, signer: FrameSigner) : CloudLink {
    private val relay = CloudRelay(server, route, deviceId, signer)
    private var inbox: Pair<CloudSink, CloudInbox>? = null

    override suspend fun createGroup(enrollKey: String, roster: ByteArray) = blocking { relay.createGroup(enrollKey, roster) }

    override suspend fun replaceRoster(roster: ByteArray) = blocking { relay.replaceRoster(roster) }

    override suspend fun deleteGroup() = blocking { relay.deleteGroup() }

    override suspend fun send(frame: ByteArray, key: String, ttlSeconds: Long) = blocking { relay.send(frame, key, ttlSeconds) }

    override suspend fun pull(sink: CloudSink): Boolean = blocking { inboxFor(sink).pull() }

    override suspend fun listen(sink: CloudSink): CloudEnd = coroutineScope {
        val opened = AtomicReference<AutoCloseable?>()
        // Nothing else ends a read that waits for the next frame.
        val closer = launch(Dispatchers.Default, CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                opened.getAndSet(CLOSED)?.close()
            }
        }
        try {
            blocking { inboxFor(sink).listen { if (!opened.compareAndSet(null, it)) it.close() } }
        } finally {
            closer.cancel()
        }
    }

    private fun inboxFor(sink: CloudSink): CloudInbox =
        inbox?.takeIf { it.first === sink }?.second ?: CloudInbox(relay, Bridge(sink)).also { inbox = sink to it }

    private suspend fun <T> blocking(work: () -> T): T = withContext(Dispatchers.IO) { work() }

    private class Bridge(private val sink: CloudSink) : CloudInboxStore {
        override fun position() = sink.position()

        override fun save(frames: List<ByteArray>, position: CloudPosition, isLost: Boolean) =
            runBlocking { sink.save(frames, position, isLost) }
    }

    private companion object {
        val CLOSED = AutoCloseable {}
    }
}
