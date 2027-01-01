package dev.wakemesh.runtime.lan

import com.google.protobuf.ByteString
import dev.wakemesh.channel.link.LinkTiming
import dev.wakemesh.channel.link.PeerLinkEvents
import dev.wakemesh.channel.link.PeerLinks
import dev.wakemesh.domain.model.DeviceId
import dev.wakemesh.protocol.VerifiedMembership
import dev.wakemesh.runtime.core.ConnectResult
import dev.wakemesh.runtime.core.NodeGroup
import dev.wakemesh.runtime.core.PeerTransport
import dev.wakemesh.runtime.pairing.deviceAddress
import dev.wakemesh.runtime.security.NodeKeys
import dev.wakemesh.runtime.storage.StorageException
import java.io.Closeable
import java.io.IOException
import java.net.BindException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.GeneralSecurityException
import java.security.ProviderException
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking

/** Receives what comes over the connections, in order. */
interface LanEvents {
    suspend fun onLinkUp(peer: DeviceId)

    /** May come twice, or after a new connection has replaced the old one: ask [PeerTransport.isConnected]. */
    suspend fun onLinkDown(peer: DeviceId)

    suspend fun onFrame(peer: DeviceId, frame: ByteArray)
}

/** Connections to the other members in the local network. Follows the group and the network in [run]. */
class LanTransport(
    private val system: LanSystem,
    private val keys: () -> NodeKeys,
    private val events: LanEvents,
    private val addresses: PeerAddresses,
    private val log: (String) -> Unit = {},
    private val timing: LinkTiming = LinkTiming(),
    private val retryMs: Long = RETRY_MS,
) : PeerTransport {
    @Volatile
    private var session: Session? = null

    override fun isConnected(peer: DeviceId): Boolean = session?.links?.isConnected(peer.value) == true

    override fun send(peer: DeviceId, frame: ByteArray) {
        // Without a connection the message stays in the queue and is sent again.
        val _ = session?.links?.send(peer.value, frame)
    }

    override fun addressOf(device: DeviceId): String? = session?.addressOf(device.value)?.hostAddress

    override fun connectTo(peer: DeviceId, address: String): ConnectResult {
        val target = deviceAddress(address) ?: return ConnectResult.FAILED
        return session?.connectTo(peer.value, target) ?: ConnectResult.FAILED
    }

    /** Works until it is cancelled. Blocks its thread for the key store and the sockets. */
    suspend fun run(groups: Flow<NodeGroup?>) {
        while (true) {
            followAll(groups)
            delay(retryMs)
        }
    }

    /** Returns after an unexpected refusal of the system. The alarms of this process do not depend on it. */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun followAll(groups: Flow<NodeGroup?>) {
        // Repeats what has failed. It does not wake the CPU.
        val ticks = flow {
            while (true) {
                emit(Unit)
                delay(retryMs)
            }
        }
        try {
            combine(groups.distinctUntilChanged(), system.network.distinctUntilChanged(), ticks) { node, network, _ -> node to network }
                .collect { (node, network) -> follow(node, network) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: RuntimeException) {
            log("The local network failed: ${e.javaClass.name}")
        } finally {
            end()
        }
    }

    private suspend fun follow(node: NodeGroup?, network: LanNetwork?) {
        val composition = node?.group?.verified()
        val farewells = node?.farewells.orEmpty()
            .mapNotNull { (id, last) -> last.verified()?.tlsKeys()?.get(id)?.let { id to it } }.toMap()
        if (composition == null || !composition.hasPeersFor(node.deviceId) && farewells.isEmpty()) {
            // A station that was removed has just answered over the connection that ends here.
            if (session != null) {
                delay(LAST_WORDS_MS)
                addresses.keepOnly(emptySet())
            }
            return end()
        }
        val current = session?.takeIf { it.selfId == node.deviceId && it.groupId == composition.document.groupId }
            ?: begin(node.deviceId, composition) ?: return
        current.update(farewells + composition.tlsKeys(), network)
    }

    private fun VerifiedMembership.hasPeersFor(selfId: String) =
        document.membersList.any { it.deviceId == selfId } && document.membersCount > 1

    private fun begin(selfId: String, composition: VerifiedMembership): Session? {
        end()
        val own = try {
            keys()
        } catch (e: StorageException) {
            return refuse(e)
        } catch (e: GeneralSecurityException) {
            return refuse(e)
        } catch (e: ProviderException) {
            return refuse(e)
        }
        return Session(selfId, composition, own).also { session = it }
    }

    private fun refuse(cause: Exception): Session? {
        log("No connections: the keys cannot be used (${cause.javaClass.simpleName})")
        return null
    }

    private fun end() {
        session?.close()
        session = null
    }

    /** One group and one identity of this node. */
    private inner class Session(val selfId: String, composition: VerifiedMembership, own: NodeKeys) : Closeable {
        val groupId: String = composition.document.groupId

        @Volatile
        private var members = composition.tlsKeys()

        @Volatile
        private var network: LanNetwork? = null
        private var announcement: Closeable? = null
        private var search: Closeable? = null

        /** Set by the system on any thread, done again at the next tick. */
        @Volatile
        private var isAnnounceNeeded = false

        @Volatile
        private var isSearchNeeded = false

        private val bridge = Bridge(::remember)

        val links = PeerLinks(
            identity = own.tls,
            selfId = selfId,
            members = { members },
            events = bridge,
            pauseMs = ::pauseMs,
            prepare = { socket, _ -> (network ?: throw IOException("no local network")).bind(socket) },
            timing = timing,
        )

        /** @param keys of the members, and of removed devices that still have to learn it */
        fun update(keys: Map<String, ByteString>, next: LanNetwork?) {
            val hasNewMembers = keys != members
            if (hasNewMembers) {
                members = keys
                links.onMembersChanged()
            }
            val hasMoved = next != network
            if (hasMoved || isAnnounceNeeded) move(next)
            if (hasMoved || hasNewMembers) callKnown()
            if (hasMoved || hasNewMembers || isSearchNeeded) search()
        }

        private fun move(next: LanNetwork?) {
            announcement?.close()
            announcement = null
            isAnnounceNeeded = false
            links.stopListening()
            network = next
            if (next == null) return
            try {
                announcement = system.announce(next, lanName(groupId, selfId), listen(next)) { isAnnounceNeeded = true }
            } catch (e: IOException) {
                // This node still connects to the others.
                isAnnounceNeeded = true
                log("Not listening: ${e.javaClass.simpleName}")
            }
        }

        private fun listen(place: LanNetwork): Int = try {
            links.listen(place.address, lanPort(groupId, selfId))
        } catch (_: BindException) {
            // Somebody else has it. The others then find this node only by its announcement.
            log("The usual port is taken")
            links.listen(place.address)
        }

        /** Does not wait for the discovery: some networks block it. What it finds later replaces this address. */
        private fun callKnown() {
            val names = (members.keys - selfId).associateBy { lanName(groupId, it) }
            addresses.keepOnly(names.keys)
            if (network == null) return
            names.filterValues { !links.isConnected(it) }.forEach { (name, peer) ->
                addresses.find(name)?.let { links.connect(peer, InetSocketAddress(it, lanPort(groupId, peer))) }
            }
        }

        fun addressOf(device: String): InetAddress? =
            if (device == selfId) network?.address else addresses.find(lanName(groupId, device))

        /** Without a network the address waits in [addresses] for the next one. */
        fun connectTo(peer: String, address: InetAddress): ConnectResult {
            if (peer == selfId || peer !in members) return ConnectResult.FAILED
            // It has called in the meantime, and its own address is the right one.
            if (links.isConnected(peer)) return ConnectResult.STARTED
            addresses.save(lanName(groupId, peer), address)
            if (network == null) {
                return when (system.access) {
                    LanAccess.DENIED -> ConnectResult.NO_PERMISSION
                    LanAccess.NO_NETWORK -> ConnectResult.NO_NETWORK
                    // Allowed a moment ago: the network is on its way here.
                    LanAccess.READY -> ConnectResult.STARTED
                }
            }
            links.connectToHost(peer, InetSocketAddress(address, lanPort(groupId, peer)))
            return ConnectResult.STARTED
        }

        /** The peer has found this node, perhaps from a new address. */
        private fun remember(peer: String) {
            val address = links.addressOf(peer) ?: return
            links.connectIfMoved(peer, InetSocketAddress(address, lanPort(groupId, peer)))
            val name = lanName(groupId, peer)
            if (addresses.find(name) != address) addresses.save(name, address)
        }

        private fun search() {
            search?.close()
            isSearchNeeded = false
            val place = network
            val peers = (members.keys - selfId).associateBy { lanName(groupId, it) }
            search = place?.let {
                system.discover(
                    network = it,
                    names = peers.keys,
                    onFound = { name, address -> peers[name]?.let { peer -> links.connect(peer, address) } },
                    onFailed = { isSearchNeeded = true },
                )
            }
        }

        override fun close() {
            search?.close()
            announcement?.close()
            val connected = members.keys.filter(links::isConnected)
            links.close()
            // The links say nothing about their own end.
            connected.forEach(bridge::onDown)
        }
    }

    private fun VerifiedMembership.tlsKeys(): Map<String, ByteString> =
        document.membersList.associate { it.deviceId to it.tlsKey }

    /** Waits for the core, so a peer cannot send faster than this node works. */
    private inner class Bridge(private val remember: (String) -> Unit) : PeerLinkEvents {
        override fun onUp(peer: String) {
            pass { remember(peer) }
            pass { events.onLinkUp(DeviceId(peer)) }
        }

        override fun onFrame(peer: String, frame: ByteArray) = pass { events.onFrame(DeviceId(peer), frame) }

        override fun onDown(peer: String) = pass { events.onLinkDown(DeviceId(peer)) }

        /** A failure of one message must not end the thread that all connections share. */
        @Suppress("TooGenericExceptionCaught")
        private fun pass(event: suspend () -> Unit) = try {
            runBlocking { event() }
        } catch (e: Exception) {
            log("Message failed: ${e.javaClass.name}")
        }
    }

    private companion object {
        const val RETRY_MS = 60_000L
        const val LAST_WORDS_MS = 3_000L
        const val FIRST_PAUSE_MS = 500L
        const val LONGEST_PAUSE_MS = 60_000L
        const val DOUBLINGS = 7

        /** 0.5 s to 60 s, up to a fifth longer so that the nodes do not try in step. */
        fun pauseMs(failures: Int): Long {
            val pause = (FIRST_PAUSE_MS shl failures.coerceAtMost(DOUBLINGS)).coerceAtMost(LONGEST_PAUSE_MS)
            return pause + Random.nextLong(pause / 5)
        }
    }
}
