package dev.wakemesh.channel.link

import com.google.protobuf.ByteString
import dev.wakemesh.channel.PeerTrust
import dev.wakemesh.channel.PinnedTls
import dev.wakemesh.channel.SecureFrame
import dev.wakemesh.channel.TlsIdentity
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.concurrent.withLock

/**
 * Called on one thread, one at a time and in order. Must not throw. A slow answer slows the peers down, and
 * changes that are over by then are left out.
 */
interface PeerLinkEvents {
    /** Also when a new connection replaces the old one. What was sent before may be lost. */
    fun onUp(peer: String)

    /** Only between [onUp] and [onDown]. [frame] came from [peer] itself, but its content is not checked yet. */
    fun onFrame(peer: String, frame: ByteArray)

    fun onDown(peer: String)
}

/**
 * @property keepAliveMs pause in the traffic after which an empty frame is sent
 * @property silenceMs a peer that sends or takes nothing for so long is gone
 * @property greetingMs limit for the answer to a new connection
 * @property crossingMs two nodes that connect to each other at the same moment are done after this time. Longer
 * than the connection, the handshake and the greeting together
 */
class LinkTiming(
    val keepAliveMs: Int = 15_000,
    val silenceMs: Int = 45_000,
    val greetingMs: Int = 10_000,
    val crossingMs: Int = 30_000,
)

/**
 * Permanent connections to the other members of the group, at most one for each. A peer is known only by the
 * TLS key that it proves (ADR-004); the device ID follows from it.
 *
 * Both sides may connect. When they do it at the same moment, the connection made by the smaller device ID stays.
 *
 * @param members current TLS keys by device ID. Asked on many threads and under a lock, so it must be quick and
 * must not call this object. After a change call [onMembersChanged].
 * @param pauseMs before the next attempt to connect, by the number of failures in a row
 * @param prepare called with every new socket and its target before it connects, for example to choose the network.
 * It may throw an [IOException]
 */
class PeerLinks(
    private val identity: TlsIdentity,
    private val selfId: String,
    private val members: () -> Map<String, ByteString>,
    private val events: PeerLinkEvents,
    private val pauseMs: (failures: Int) -> Long,
    private val prepare: (Socket, InetAddress) -> Unit = { _, _ -> },
    private val timing: LinkTiming = LinkTiming(),
) : Closeable {
    /** An address where a peer may be found. */
    private class Endpoint(val peer: String, var address: InetSocketAddress) {
        /** The address is new or has been seen again, so the pause is over. */
        var isFresh = true

        /** The last attempt at this address has failed. */
        var hasFailed = false

        /** The attempt that is running and the key that it expects. Null while there is none. */
        var attempt: Pair<Socket, ByteString>? = null
    }

    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val links = HashMap<String, PeerLink>()

    /** Threads that read, also for a link that was replaced and still waits for the events. */
    private val readers = HashMap<String, Int>()

    /** Peers with a change that [events] will be told about. */
    private val changedPeers = HashSet<String>()

    /** What [events] know. Only for their thread. */
    private val told = HashMap<String, PeerLink>()
    private val endpoints = HashMap<String, Endpoint>()

    /** Accepted sockets before the end of the handshake. */
    private val visitors = HashSet<Socket>()
    private var server: ServerSocket? = null
    private var isClosed = false

    private val delivery = Executors.newSingleThreadExecutor { Thread(it, "wakemesh-link-events").apply { isDaemon = true } }
    private val acceptor = PinnedTls(identity, PeerTrust { peerOf(it) != null })

    /**
     * Accepts members on [address]. Replaces the earlier address and keeps the connections.
     *
     * @param address of this node in the local network. Never the wildcard address: it would also listen in
     * networks that the owner does not think of.
     * @param port 0 for any free one
     * @return the port
     * @throws IOException when the port cannot be opened. The node does not listen then.
     */
    fun listen(address: InetAddress, port: Int = 0): Int {
        require(!address.isAnyLocalAddress) { "not an address of one network" }
        stopListening()
        val opened = ServerSocket(port, MAX_VISITORS, address)
        lock.withLock {
            if (isClosed || server != null) {
                opened.close()
                throw IOException("closed or already listening")
            }
            server = opened
        }
        start("wakemesh-links") { accept(opened) }
        return opened.localPort
    }

    fun stopListening() = lock.withLock {
        server?.closeQuietly()
        server = null
    }

    /**
     * Keeps a connection to [peer] at [address] from now on. Call it again when the peer is seen again: the next
     * attempt then starts at once. Has no effect for a device that is not a member.
     */
    fun connect(peer: String, address: InetSocketAddress): Unit = lock.withLock {
        if (isClosed || peer == selfId || peer !in members()) return
        val known = endpoints[peer]
        if (known == null) {
            val endpoint = Endpoint(peer, address)
            endpoints[peer] = endpoint
            start("wakemesh-link-dial") { keepConnected(endpoint) }
        } else {
            if (known.address != address) known.hasFailed = false
            known.address = address
            known.isFresh = true
            changed.signalAll()
        }
    }

    /** As [connect], but leaves an address of the same host alone: its port may be newer. */
    fun connectIfMoved(peer: String, address: InetSocketAddress): Unit = lock.withLock {
        if (endpoints[peer]?.address?.address != address.address) connect(peer, address)
    }

    /** As [connect], but at the known port of the same host while nothing speaks against it: it may be newer. */
    fun connectToHost(peer: String, address: InetSocketAddress): Unit = lock.withLock {
        val known = endpoints[peer]?.takeIf { it.address.address == address.address && !it.hasFailed }
        connect(peer, known?.address ?: address)
    }

    /** No more attempts to connect. A connection that exists stays. */
    fun forget(peer: String) = lock.withLock {
        endpoints.remove(peer)?.attempt?.first?.closeQuietly()
        changed.signalAll()
    }

    fun isConnected(peer: String): Boolean = lock.withLock { peer in links }

    /** Where a connected [peer] is. */
    fun addressOf(peer: String): InetAddress? = lock.withLock { links[peer] }?.address

    /** Does not wait. True does not mean that [peer] gets the frame. */
    fun send(peer: String, frame: ByteArray): Boolean {
        require(frame.size in 1..SecureFrame.MAX_BYTES) { "frame of ${frame.size} bytes" }
        return lock.withLock { links[peer] }?.send(frame) == true
    }

    /** Ends at once the connections of devices that left the group or have another key now. */
    fun onMembersChanged() = lock.withLock {
        val now = members()
        links.values.filter { now[it.peer] != it.tlsKey }.forEach(::remove)
        endpoints.values.filter { it.attempt?.second != now[it.peer] }.forEach { it.attempt?.first?.closeQuietly() }
        endpoints.keys.retainAll(now.keys)
        changed.signalAll()
    }

    /** Does not wait for the peers. No event comes after the one that may be running. */
    override fun close(): Unit = lock.withLock {
        if (isClosed) return
        isClosed = true
        stopListening()
        endpoints.values.forEach { it.attempt?.first?.closeQuietly() }
        endpoints.clear()
        visitors.forEach { it.closeQuietly() }
        links.values.forEach(PeerLink::abort)
        links.clear()
        changed.signalAll()
        delivery.shutdown()
    }

    private fun peerOf(tlsKey: ByteString): String? =
        members().entries.firstOrNull { it.value == tlsKey && it.key != selfId }?.key

    private fun accept(server: ServerSocket) {
        while (!server.isClosed) {
            val socket = try {
                server.accept()
            } catch (_: IOException) {
                // Closed, or the system has no more file descriptors.
                if (!server.isClosed) Thread.sleep(ACCEPT_PAUSE_MS)
                continue
            }
            if (admit(socket)) start("wakemesh-link") { serve(socket) } else socket.closeQuietly()
        }
    }

    /** A handshake costs a signature in the key store, and a stranger must not take all the places. */
    private fun admit(socket: Socket): Boolean = lock.withLock {
        val isWelcome = !isClosed && visitors.size < MAX_VISITORS &&
            visitors.count { it.inetAddress == socket.inetAddress } < MAX_VISITORS_PER_ADDRESS
        if (isWelcome) visitors += socket
        isWelcome
    }

    private fun serve(socket: Socket) {
        val connection = try {
            socket.tcpNoDelay = true
            acceptor.accept(socket)
        } catch (_: IOException) {
            // A stranger, or the network is gone.
            socket.closeQuietly()
            null
        } finally {
            lock.withLock { visitors -= socket }
        } ?: return
        val link = peerOf(connection.tlsKey)?.let { PeerLink(it, connection, isDialed = false, timing) }
        if (link == null) return connection.close()
        // First in the queue, so before any frame.
        link.greet()
        if (add(link)) run(link) else link.close()
    }

    private fun keepConnected(endpoint: Endpoint) {
        var failures = 0
        while (true) {
            val address = lock.withLock {
                while (endpoint.isWanted() && endpoint.peer in links) {
                    failures = 0
                    changed.await()
                }
                if (!endpoint.isWanted()) return
                endpoint.isFresh = false
                endpoint.address
            }
            val isDone = dial(endpoint, address)
            if (isDone) failures = 0
            val isSeenAgain = lock.withLock {
                // The address may have changed during the attempt.
                if (endpoint.address == address) endpoint.hasFailed = !isDone && endpoint.peer !in links
                var left = TimeUnit.MILLISECONDS.toNanos(pauseMs(failures))
                while (endpoint.isWanted() && !endpoint.isFresh && left > 0) left = changed.awaitNanos(left)
                endpoint.isFresh
            }
            if (isSeenAgain) failures = 0 else failures++
        }
    }

    private fun Endpoint.isWanted() = endpoints[peer] === this

    /** Returns when the connection has ended. False when there was none. */
    private fun dial(endpoint: Endpoint, address: InetSocketAddress): Boolean {
        val socket = Socket()
        val link = try {
            open(endpoint, address, socket)
        } catch (_: IOException) {
            // Not there, or another device.
            null
        } finally {
            lock.withLock { endpoint.attempt = null }
        }
        if (link == null) socket.closeQuietly() else run(link)
        return link != null
    }

    /** Null when the link is not needed any more. */
    private fun open(endpoint: Endpoint, address: InetSocketAddress, socket: Socket): PeerLink? {
        val key = lock.withLock {
            // Closing the socket from now on ends every step below.
            members()[endpoint.peer]?.takeIf { endpoint.isWanted() }?.also { endpoint.attempt = socket to it }
        } ?: return null
        prepare(socket, address.address)
        socket.tcpNoDelay = true
        socket.connect(address, CONNECT_TIMEOUT_MS)
        val connection = PinnedTls(identity, PeerTrust { it == key }).connect(socket)
        val link = PeerLink(endpoint.peer, connection, isDialed = true, timing)
        try {
            link.awaitGreeting()
        } catch (e: IOException) {
            link.close()
            throw e
        }
        val isAdded = lock.withLock {
            // From now on forget() leaves it alone.
            endpoint.attempt = null
            endpoint.isWanted() && add(link)
        }
        if (isAdded) return link
        link.close()
        return null
    }

    /** Reads until the link ends. */
    private fun run(link: PeerLink) {
        start("wakemesh-link-write") {
            try {
                link.write()
            } catch (_: IOException) {
                // The reader ends too and reports it.
                link.abort()
            }
        }
        try {
            link.read { frame -> deliver(link, frame) }
        } catch (_: IOException) {
            // The peer is gone, breaks the rules, or the link was closed here.
        } finally {
            lock.withLock {
                readers.computeIfPresent(link.peer) { _, count -> (count - 1).takeIf { it > 0 } }
                if (links[link.peer] === link) remove(link)
            }
            link.close()
        }
    }

    /** Call [run] after true. */
    private fun add(link: PeerLink): Boolean = lock.withLock {
        if (isClosed || members()[link.peer] != link.tlsKey) return false
        val old = links[link.peer]
        if (old != null && !link.replaces(old)) return false
        // A member that comes again and again must not take a thread each time.
        if (readers.getOrDefault(link.peer, 0) >= MAX_READERS) return false
        readers.merge(link.peer, 1, Int::plus)
        links[link.peer] = link
        old?.abort()
        changed.signalAll()
        tell(link.peer)
        true
    }

    /**
     * Both sides decide alike when their connections cross. Later a peer connects only when it has lost the old
     * connection, although this side may not know it yet.
     */
    private fun PeerLink.replaces(old: PeerLink): Boolean =
        isPreferred || !old.isPreferred || (!isDialed && old.ageMs > timing.crossingMs)

    private val PeerLink.isPreferred: Boolean get() = isDialed == (selfId < peer)

    /** Call it under the lock. */
    private fun remove(link: PeerLink) {
        links.remove(link.peer)
        link.abort()
        changed.signalAll()
        tell(link.peer)
    }

    /** Waits, so that a peer cannot fill the memory. */
    private fun deliver(link: PeerLink, frame: ByteArray) {
        val event = try {
            delivery.submit {
                val isCurrent = lock.withLock { links[link.peer] === link && members()[link.peer] == link.tlsKey }
                if (isCurrent) events.onFrame(link.peer, frame)
            }
        } catch (_: RejectedExecutionException) {
            throw IOException("closed")
        }
        event.get()
    }

    /** Call it under the lock. However often a peer comes and goes, only one event for it waits. */
    private fun tell(peer: String) {
        if (isClosed || !changedPeers.add(peer)) return
        delivery.execute {
            val link = lock.withLock {
                changedPeers -= peer
                if (isClosed) return@execute
                links[peer]
            }
            val before = if (link == null) told.remove(peer) else told.put(peer, link)
            when {
                link === before -> Unit
                link == null -> events.onDown(peer)
                else -> events.onUp(peer)
            }
        }
    }

    private fun start(name: String, block: () -> Unit) {
        val _ = thread(name = name, isDaemon = true, block = block)
    }

    private fun Closeable.closeQuietly() {
        try {
            close()
        } catch (_: IOException) {
            // Nothing more can be done with it.
        }
    }

    private companion object {
        const val MAX_VISITORS = 8
        const val MAX_VISITORS_PER_ADDRESS = 3
        const val MAX_READERS = 2
        const val CONNECT_TIMEOUT_MS = 5_000
        const val ACCEPT_PAUSE_MS = 1_000L
    }
}
