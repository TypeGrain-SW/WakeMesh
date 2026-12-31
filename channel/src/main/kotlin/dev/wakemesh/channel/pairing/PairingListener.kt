package dev.wakemesh.channel.pairing

import dev.wakemesh.channel.PinnedTls
import dev.wakemesh.channel.TlsIdentity
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import kotlin.concurrent.thread

/** Called on the threads of the listener, one at a time. Do not block. */
interface PairingListenerEvents {
    /** At most once: a peer took the invitation and waits for the owner. */
    fun onSession(session: StationSession)

    /**
     * Once and last, after everything is closed.
     *
     * @param failure of the peer that took the invitation, when that is what ended it
     */
    fun onEnd(end: InvitationEnd, failure: PairingFailure?)
}

/**
 * The only place where a station accepts unknown devices. It lives as long as the invitation of [pairing]:
 * the port is closed when the invitation ends, and closing the listener cancels the invitation.
 *
 * After a peer took the invitation the port stays open, so that an owner whose QR code was used by somebody
 * else sees the reason on the phone.
 *
 * @param address of this station in the local network. Never the wildcard address: it would also listen in
 * networks that the owner does not think of.
 * @throws IOException when the port cannot be opened
 */
class PairingListener(
    address: InetAddress,
    identity: TlsIdentity,
    private val pairing: StationPairing,
    private val events: PairingListenerEvents,
) : Closeable {
    private class Visitor(val socket: Socket) {
        val address: InetAddress = socket.inetAddress
    }

    private val tls = PinnedTls(identity, anyPeerWhilePairing)
    private val server: ServerSocket
    private val visitors = mutableSetOf<Visitor>()
    private val failures = mutableMapOf<InetAddress, Int>()
    private var isClosed = false

    private val delivery = Any()
    private var hasToldEnd = false

    init {
        require(!address.isAnyLocalAddress) { "not an address of one network" }
        server = ServerSocket(0, MAX_VISITORS, address).apply { soTimeout = POLL_MS }
    }

    val port: Int = server.localPort

    init {
        start("wakemesh-pairing", ::listen)
    }

    /** Has no effect on a composition that is being saved. Does not wait for the peers. */
    override fun close() {
        val open = synchronized(this) {
            if (isClosed) return
            isClosed = true
            visitors.toList().also { visitors.clear() }
        }
        server.closeQuietly()
        pairing.cancel()
        open.forEach { it.socket.closeQuietly() }
    }

    private fun listen() {
        while (pairing.stage !is InvitationStage.Closed) {
            val socket = try {
                server.accept()
            } catch (_: SocketTimeoutException) {
                continue
            } catch (_: IOException) {
                // Closed here, or the network is gone. The owner starts again with a new code.
                break
            }
            val visitor = Visitor(socket)
            if (admit(visitor)) start("wakemesh-pairing-peer") { serve(visitor) } else socket.closeQuietly()
        }
        close()
        // While a composition is being saved the pairing has not ended yet.
        while (true) {
            val stage = pairing.stage
            if (stage is InvitationStage.Closed) return tell(isEnd = true) { events.onEnd(stage.end, pairing.failure) }
            Thread.sleep(SAVING_POLL_MS)
        }
    }

    /**
     * A handshake costs a signature in the key store, so few run at the same time, and one address neither
     * takes all the places nor tries again and again.
     */
    @Synchronized
    private fun admit(visitor: Visitor): Boolean {
        val isWelcome = !isClosed && visitors.size < MAX_VISITORS &&
            visitors.count { it.address == visitor.address } < MAX_VISITORS_PER_ADDRESS &&
            failures.getOrDefault(visitor.address, 0) < MAX_FAILURES_PER_ADDRESS
        if (isWelcome) visitors += visitor
        return isWelcome
    }

    private fun serve(visitor: Visitor) {
        val session = try {
            pairing.serve(tls.accept(visitor.socket))
        } catch (@Suppress("TooGenericExceptionCaught") _: Exception) {
            // Whatever a stranger sends must not end the process. The peer has been told, the owner sees nothing.
            null
        }
        val isLeft = synchronized(this) {
            if (session == null && mayCount(visitor.address)) failures.merge(visitor.address, 1, Int::plus)
            visitors.remove(visitor)
        }
        when {
            session == null -> visitor.socket.closeQuietly()
            // Closed in the meantime, and the invitation with it.
            isLeft -> tell { events.onSession(session) }
        }
    }

    private fun mayCount(address: InetAddress) = address in failures || failures.size < MAX_KNOWN_ADDRESSES

    /** Nothing is told after the end. */
    private fun tell(isEnd: Boolean = false, event: () -> Unit) = synchronized(delivery) {
        if (!hasToldEnd) {
            hasToldEnd = isEnd
            event()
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

    internal companion object {
        const val MAX_VISITORS = 6
        const val MAX_VISITORS_PER_ADDRESS = 2
        const val MAX_FAILURES_PER_ADDRESS = 10

        /** Only a memory limit. */
        const val MAX_KNOWN_ADDRESSES = 256
        const val POLL_MS = 500
        const val SAVING_POLL_MS = 50L
    }
}
