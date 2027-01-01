package dev.wakemesh.runtime.lan

import dev.wakemesh.channel.identity
import dev.wakemesh.channel.newKeyStore
import dev.wakemesh.channel.pairing.GroupOwner
import dev.wakemesh.channel.pairing.NodeIdentity
import dev.wakemesh.domain.model.DeviceId
import dev.wakemesh.protocol.DeviceRole
import dev.wakemesh.protocol.VerifiedMembership
import dev.wakemesh.runtime.core.ConnectResult
import dev.wakemesh.runtime.core.NodeGroup
import dev.wakemesh.runtime.pairing.testKeys
import dev.wakemesh.runtime.security.NodeKeys
import dev.wakemesh.runtime.storage.GroupRecord
import dev.wakemesh.runtime.storage.StorageException
import java.io.Closeable
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** New in every run: the ports follow from it, and another run on this computer must not take them. */
private val GROUP = UUID.randomUUID().toString()

/** Real sockets and TLS on the test computer. Only the discovery is a list. */
class LanTransportTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private data class Loopback(val id: Int) : LanNetwork {
        override val address: InetAddress get() = InetAddress.getByAddress(byteArrayOf(127, 0, 0, id.toByte()))

        override fun bind(socket: Socket) = socket.bind(InetSocketAddress(address, 0))
    }

    /** Announcements that everybody in the network sees. */
    private class Air {
        val services = LinkedHashMap<String, InetSocketAddress>()

        /** Refusals of the system that are still to come. */
        val refusals = AtomicInteger()
        val crashes = AtomicInteger()

        /** A network that blocks the discovery. */
        @Volatile
        var isBlocked = false
        private val searches = CopyOnWriteArrayList<Pair<Set<String>, (String, InetSocketAddress) -> Unit>>()

        /** What the system answers while there is no network yet. */
        @Volatile
        var access = LanAccess.NO_NETWORK

        inner class System(override val network: MutableStateFlow<LanNetwork?>) : LanSystem {
            override val access get() = this@Air.access

            override fun announce(network: LanNetwork, name: String, port: Int, onFailed: () -> Unit): Closeable {
                check(crashes.getAndDecrement() <= 0) { "a bug in the system" }
                if (refusals.getAndDecrement() > 0) return Closeable {}.also { onFailed() }
                val address = InetSocketAddress(network.address, port)
                synchronized(services) { services[name] = address }
                if (!isBlocked) searches.forEach { (names, onFound) -> if (name in names) onFound(name, address) }
                return Closeable { synchronized(services) { services.remove(name, address) } }
            }

            override fun discover(
                network: LanNetwork,
                names: Set<String>,
                onFound: (String, InetSocketAddress) -> Unit,
                onFailed: () -> Unit,
            ): Closeable {
                if (refusals.getAndDecrement() > 0) return Closeable {}.also { onFailed() }
                val search = names to onFound
                searches += search
                if (!isBlocked) synchronized(services) { services.filterKeys { it in names } }.forEach { (name, address) -> onFound(name, address) }
                return Closeable { searches -= search }
            }
        }
    }

    private val air = Air()

    private class Addresses : PeerAddresses {
        val known = ConcurrentHashMap<String, InetAddress>()

        override fun find(name: String) = known[name]

        override fun save(name: String, address: InetAddress) {
            known[name] = address
        }

        override fun keepOnly(names: Set<String>) {
            known.keys.retainAll(names)
        }
    }

    private inner class Node(number: Int, private val own: NodeKeys = testKeys(newKeyStore().identity), place: Int = 1) : LanEvents {
        val id = "%08d-0000-4000-8000-000000000000".format(number)
        val identity = NodeIdentity(id, own.tlsPublicKey, own.signKey, own.hpke.publicKey)
        val network = MutableStateFlow<LanNetwork?>(Loopback(place))
        val group = MutableStateFlow<NodeGroup?>(null)
        val ups = CopyOnWriteArrayList<String>()
        val downs = CopyOnWriteArrayList<String>()
        val frames = CopyOnWriteArrayList<Pair<String, ByteArray>>()
        val logs = CopyOnWriteArrayList<String>()
        var failures = 0
        var hasKeys = true
        val owner = GroupOwner(identity, own.signer)
        val addresses = Addresses()
        val transport = LanTransport(
            air.System(network), { if (hasKeys) own else throw StorageException("lost") }, this, addresses, logs::add, retryMs = 100,
        )
        val job = scope.launch { transport.run(group) }

        override suspend fun onLinkUp(peer: DeviceId) {
            ups += peer.value
        }

        override suspend fun onLinkDown(peer: DeviceId) {
            downs += peer.value
        }

        override suspend fun onFrame(peer: DeviceId, frame: ByteArray) {
            if (failures-- > 0) error("a bug in the core")
            frames += peer.value to frame
        }

        fun join(composition: VerifiedMembership, farewells: Map<String, GroupRecord> = emptyMap()) {
            group.value = NodeGroup(id, composition.document.epoch, GroupRecord.of(composition, composition.nextTrust), farewells)
        }

        infix fun isConnectedTo(other: Node) = transport.isConnected(DeviceId(other.id))
    }

    @AfterEach
    fun stop() = scope.cancel()

    private fun await(what: String, timeoutMs: Long = 15_000, condition: () -> Boolean) {
        val end = System.nanoTime() + timeoutMs * 1_000_000
        while (!condition()) {
            assertTrue(System.nanoTime() < end, "no $what in $timeoutMs ms")
            Thread.sleep(10)
        }
    }

    /** Again and again, as the delivery does: a frame is lost when the connections of both sides cross. */
    private fun sendUntil(from: Node, to: Node, frame: ByteArray, condition: () -> Boolean) = await("frame") {
        from.transport.send(DeviceId(to.id), frame)
        Thread.sleep(50)
        condition()
    }

    private val phone = Node(1)
    private val station = Node(2)

    private fun pair(): VerifiedMembership {
        val composition = phone.owner.found(GROUP, 2, station.identity.asMember(DeviceRole.BEDROOM))
        phone.join(composition)
        station.join(composition)
        await("connection") { phone isConnectedTo station && station isConnectedTo phone }
        return composition
    }

    /** The reports come after the connection itself, and crossing connections give two of them. */
    private fun settledUps(): Int {
        var last = 0
        await("quiet") {
            Thread.sleep(300)
            val before = last
            last = phone.ups.size
            last > 0 && last == before
        }
        return last
    }

    @Test
    fun `members find each other and exchange frames`() {
        pair()
        sendUntil(phone, station, byteArrayOf(1, 2)) { station.frames.isNotEmpty() }
        sendUntil(station, phone, byteArrayOf(3)) { phone.frames.isNotEmpty() }
        assertEquals(phone.id, station.frames.first().first)
        assertArrayEquals(byteArrayOf(1, 2), station.frames.first().second)
        assertTrue(station.ups.isNotEmpty() && phone.ups.isNotEmpty())
    }

    @Test
    fun `the end of a connection is reported, also when this node leaves the group`() {
        pair()
        phone.group.value = NodeGroup(phone.id, 3, null)
        await("end") { station.id in phone.downs && phone.id in station.downs }
        assertFalse(phone isConnectedTo station)
    }

    @Test
    fun `a node that is alone neither listens nor announces itself`() {
        phone.group.value = NodeGroup(phone.id, 1, null)
        Thread.sleep(300)
        assertTrue(air.services.isEmpty())
        phone.transport.send(DeviceId(station.id), byteArrayOf(1))
        assertFalse(phone isConnectedTo station)
    }

    @Test
    fun `the name in the network does not show the device or the group`() {
        pair()
        assertEquals(setOf(lanName(GROUP, phone.id), lanName(GROUP, station.id)), air.services.keys)
        air.services.keys.forEach { assertTrue(it.matches(Regex("[0-9a-f]{16}"))) }
        assertFalse(lanName(GROUP, phone.id) == lanName(UUID.randomUUID().toString(), phone.id))
    }

    @Test
    fun `without a network the node is not announced, and it connects again in the next one`() {
        pair()
        val ups = phone.ups.size
        station.network.value = null
        await("silence") { lanName(GROUP, station.id) !in air.services }
        station.job.cancel()
        await("end") { !(phone isConnectedTo station) }

        val restarted = scope.launch { station.transport.run(station.group) }
        station.network.value = Loopback(2)
        await("new connection") { phone isConnectedTo station && station isConnectedTo phone && phone.ups.size > ups }
        restarted.cancel()
    }

    @Test
    fun `a node that changes the network is found at its new address`() {
        pair()
        val name = lanName(GROUP, station.id)
        val before = air.services.getValue(name)
        station.network.value = Loopback(2)
        await("new announcement") { air.services[name].let { it != null && it != before } }

        // Only the phone starts again, so it needs the new address.
        phone.job.cancel()
        await("end") { !(station isConnectedTo phone) }
        phone.ups.clear()
        val restarted = scope.launch { phone.transport.run(phone.group) }
        await("new connection") { phone.ups.isNotEmpty() && station isConnectedTo phone }
        restarted.cancel()
    }

    @Test
    fun `where the discovery is blocked, one known address is enough and both sides remember the other`() {
        air.isBlocked = true
        val owner = Node(11)
        val office = Node(12)
        val (ownerName, officeName) = lanName(GROUP, owner.id) to lanName(GROUP, office.id)
        val loopback = InetAddress.getLoopbackAddress()
        // As the pairing does it.
        owner.addresses.save(officeName, loopback)
        val composition = owner.owner.found(GROUP, 2, office.identity.asMember(DeviceRole.OFFICE))
        owner.join(composition)
        office.join(composition)
        await("connection") { owner isConnectedTo office && office isConnectedTo owner }
        await("address") { office.addresses.find(ownerName) == loopback }

        // Now the station alone finds the phone: the phone has forgotten where it was.
        owner.job.cancel()
        await("end") { !(office isConnectedTo owner) }
        owner.addresses.known.clear()
        val restarted = scope.launch { owner.transport.run(owner.group) }
        await("new connection") { owner isConnectedTo office && office isConnectedTo owner }
        await("address again") { owner.addresses.find(officeName) == loopback }

        // A node that has left remembers nobody.
        office.group.value = NodeGroup(office.id, 3, null)
        await("nothing known") { office.addresses.known.isEmpty() }
        restarted.cancel()
    }

    @Test
    fun `where the discovery is blocked, a device that moves tells its new address by its call`() {
        air.isBlocked = true
        val owner = Node(13)
        // There from the beginning: a loopback connection from the old address would survive the move.
        val office = Node(14, place = 2)
        val officeName = lanName(GROUP, office.id)
        owner.addresses.save(officeName, Loopback(1).address)
        office.addresses.save(lanName(GROUP, owner.id), Loopback(1).address)
        val composition = owner.owner.found(GROUP, 2, office.identity.asMember(DeviceRole.OFFICE))
        owner.join(composition)
        office.join(composition)

        await("connection") { owner isConnectedTo office && office isConnectedTo owner }
        await("new address") { owner.addresses.find(officeName) == Loopback(2).address }
    }

    @Test
    fun `an address from the owner connects at once and is used again later`() {
        air.isBlocked = true
        val owner = Node(15)
        val office = Node(16)
        val officeId = DeviceId(office.id)
        assertEquals(ConnectResult.FAILED, owner.transport.connectTo(officeId, "127.0.0.1"))
        val composition = owner.owner.found(GROUP, 2, office.identity.asMember(DeviceRole.OFFICE))
        owner.join(composition)
        office.join(composition)
        await("address of this node") { owner.transport.addressOf(DeviceId(owner.id)) == "127.0.0.1" }
        assertEquals(null, owner.transport.addressOf(officeId))

        listOf("", "localhost", "127.0.0", "example.com").forEach { assertEquals(ConnectResult.FAILED, owner.transport.connectTo(officeId, it)) }
        assertEquals(ConnectResult.FAILED, owner.transport.connectTo(DeviceId(owner.id), "127.0.0.1"))
        assertEquals(ConnectResult.FAILED, owner.transport.connectTo(DeviceId(phone.id), "127.0.0.1"))
        assertEquals(ConnectResult.STARTED, owner.transport.connectTo(officeId, "127.0.0.1"))
        await("connection") { owner isConnectedTo office && office isConnectedTo owner }
        assertEquals("127.0.0.1", owner.transport.addressOf(officeId))

        // The dialog was still open when the connection came. What works is not replaced.
        assertEquals(ConnectResult.STARTED, owner.transport.connectTo(officeId, "127.0.0.9"))
        assertEquals("127.0.0.1", owner.transport.addressOf(officeId))
    }

    @Test
    fun `an address entered without a network is used in the next one`() {
        air.isBlocked = true
        val owner = Node(17)
        val office = Node(18)
        val officeId = DeviceId(office.id)
        val composition = owner.owner.found(GROUP, 2, office.identity.asMember(DeviceRole.OFFICE))
        owner.network.value = null
        owner.join(composition)
        await("session") { owner.transport.connectTo(officeId, "127.0.0.1") == ConnectResult.NO_NETWORK }
        air.access = LanAccess.DENIED
        assertEquals(ConnectResult.NO_PERMISSION, owner.transport.connectTo(officeId, "127.0.0.1"))
        air.access = LanAccess.READY
        assertEquals(ConnectResult.STARTED, owner.transport.connectTo(officeId, "127.0.0.1"))
        assertEquals("127.0.0.1", owner.transport.addressOf(officeId))
        assertEquals(Loopback(1).address, owner.addresses.find(lanName(GROUP, office.id)))

        office.join(composition)
        owner.network.value = Loopback(1)
        await("connection") { owner isConnectedTo office && office isConnectedTo owner }
    }

    @Test
    fun `a node whose usual port is taken still listens`() {
        ServerSocket(lanPort(GROUP, station.id), 1, InetAddress.getLoopbackAddress()).use {
            pair()
            assertTrue(station.logs.any { "port" in it })
            assertTrue(air.services.getValue(lanName(GROUP, station.id)).port != it.localPort)
        }
    }

    @Test
    fun `the usual port is the same for everybody and not one of the system`() {
        val ports = (1..200).map { lanPort(GROUP, "device-$it") }
        assertEquals(ports, (1..200).map { lanPort(GROUP, "device-$it") })
        assertTrue(ports.all { it in 20_000..29_999 } && ports.toSet().size > 150)
    }

    @Test
    fun `what the system refuses is tried again`() {
        air.refusals.set(4)
        pair()
        assertEquals(2, air.services.size)
    }

    @Test
    fun `an unexpected error of the system does not end the transport`() {
        air.crashes.set(2)
        pair()
        assertTrue((phone.logs + station.logs).any { "local network failed" in it })
    }

    @Test
    fun `the node listens on IPv4 as soon as there is one`() {
        fun ip(text: String) = InetAddress.getByName(text)
        val old = ip("2001:db8::1")
        val new = ip("2001:db8::2")
        val v4 = ip("192.0.2.1")
        assertEquals(old, listeningAddress(null, listOf(old)))
        assertEquals(old, listeningAddress(old, listOf(new, old)))
        assertEquals(v4, listeningAddress(old, listOf(old, v4)))
        assertEquals(v4, listeningAddress(v4, listOf(new, v4)))
        assertEquals(new, listeningAddress(v4, listOf(new)))
        assertEquals(null, listeningAddress(v4, emptyList()))
    }

    @Test
    fun `a new member is found, and a removed one loses its connection`() {
        val pair = pair()
        val office = Node(3)
        val three = phone.owner.add(pair, office.identity.asMember(DeviceRole.OFFICE), mayReplace = false)
        listOf(office, station, phone).forEach { it.join(three) }
        await("all connections") { phone isConnectedTo office && station isConnectedTo office && phone isConnectedTo station }

        val without = phone.owner.found(GROUP, 4, office.identity.asMember(DeviceRole.OFFICE))
        phone.join(without)
        office.join(without)
        await("end") { !(phone isConnectedTo station) && !(office isConnectedTo station) }
        assertTrue(phone isConnectedTo office)
        Thread.sleep(1_500)
        assertFalse(station isConnectedTo phone || station isConnectedTo office)
    }

    @Test
    fun `a removed station stays reachable until it has confirmed, and its last answer still arrives`() {
        val pair = pair()
        val ups = settledUps()
        val alone = phone.owner.remove(pair, station.id)
        phone.join(alone, mapOf(station.id to GroupRecord.of(pair, pair.nextTrust)))
        Thread.sleep(500)
        assertTrue(phone isConnectedTo station)
        assertEquals(ups, phone.ups.size)

        // Also after a restart of the phone, which has no other member.
        phone.job.cancel()
        await("end") { !(station isConnectedTo phone) }
        val restarted = scope.launch { phone.transport.run(phone.group) }
        await("new connection") { phone isConnectedTo station && station isConnectedTo phone }
        Thread.sleep(300)
        phone.frames.clear()
        station.group.value = NodeGroup(station.id, 3, null)
        // The core still stops the sound and clears its queue before it answers.
        Thread.sleep(300)
        station.transport.send(DeviceId(phone.id), byteArrayOf(7))
        await("last answer") { phone.frames.isNotEmpty() }

        phone.join(alone)
        await("end") { !(phone isConnectedTo station) && air.services.isEmpty() }
        restarted.cancel()
    }

    @Test
    fun `without keys there is no connection and no crash`() {
        station.hasKeys = false
        val composition = phone.owner.found(GROUP, 2, station.identity.asMember(DeviceRole.BEDROOM))
        station.join(composition)
        await("report") { station.logs.any { "keys" in it } }
        assertTrue(station.job.isActive && air.services.isEmpty())
    }

    @Test
    fun `an error in the core does not end the connection`() {
        pair()
        station.failures = 1
        sendUntil(phone, station, byteArrayOf(1)) { station.logs.isNotEmpty() }
        sendUntil(phone, station, byteArrayOf(2)) { station.frames.isNotEmpty() }
        assertTrue(station isConnectedTo phone)
    }
}
