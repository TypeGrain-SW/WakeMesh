package dev.wakemesh.runtime.lan

import dev.wakemesh.channel.identity
import dev.wakemesh.channel.newKeyStore
import dev.wakemesh.channel.pairing.GroupOwner
import dev.wakemesh.channel.pairing.NodeIdentity
import dev.wakemesh.domain.model.DeviceId
import dev.wakemesh.protocol.DeviceRole
import dev.wakemesh.protocol.VerifiedMembership
import dev.wakemesh.runtime.core.NodeGroup
import dev.wakemesh.runtime.pairing.testKeys
import dev.wakemesh.runtime.security.NodeKeys
import dev.wakemesh.runtime.storage.GroupRecord
import dev.wakemesh.runtime.storage.StorageException
import java.io.Closeable
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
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

private const val GROUP = "10000000-0000-4000-8000-000000000001"

/** Real sockets and TLS on the test computer. Only the discovery is a list. */
class LanTransportTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private data class Loopback(val id: Int) : LanNetwork {
        override val address: InetAddress get() = InetAddress.getLoopbackAddress()

        override fun bind(socket: Socket) = Unit
    }

    /** Announcements that everybody in the network sees. */
    private class Air {
        val services = LinkedHashMap<String, InetSocketAddress>()
        private val searches = CopyOnWriteArrayList<Pair<Set<String>, (String, InetSocketAddress) -> Unit>>()

        inner class System(override val network: MutableStateFlow<LanNetwork?>) : LanSystem {
            override fun announce(network: LanNetwork, name: String, port: Int): Closeable {
                val address = InetSocketAddress(network.address, port)
                synchronized(services) { services[name] = address }
                searches.forEach { (names, onFound) -> if (name in names) onFound(name, address) }
                return Closeable { synchronized(services) { services.remove(name, address) } }
            }

            override fun discover(network: LanNetwork, names: Set<String>, onFound: (String, InetSocketAddress) -> Unit): Closeable {
                val search = names to onFound
                searches += search
                synchronized(services) { services.filterKeys { it in names } }.forEach { (name, address) -> onFound(name, address) }
                return Closeable { searches -= search }
            }
        }
    }

    private val air = Air()

    private inner class Node(number: Int, private val own: NodeKeys = testKeys(newKeyStore().identity)) : LanEvents {
        val id = "%08d-0000-4000-8000-000000000000".format(number)
        val identity = NodeIdentity(id, own.tlsPublicKey, own.signKey, own.hpke.publicKey)
        val network = MutableStateFlow<LanNetwork?>(Loopback(1))
        val group = MutableStateFlow<NodeGroup?>(null)
        val ups = CopyOnWriteArrayList<String>()
        val frames = CopyOnWriteArrayList<Pair<String, ByteArray>>()
        val logs = CopyOnWriteArrayList<String>()
        var failures = 0
        var hasKeys = true
        val owner = GroupOwner(identity, own.signer)
        val transport = LanTransport(air.System(network), { if (hasKeys) own else throw StorageException("lost") }, this, logs::add)
        val job = scope.launch { transport.run(group) }

        override suspend fun onLinkUp(peer: DeviceId) {
            ups += peer.value
        }

        override suspend fun onFrame(peer: DeviceId, frame: ByteArray) {
            if (failures-- > 0) error("a bug in the core")
            frames += peer.value to frame
        }

        fun join(composition: VerifiedMembership) {
            group.value = NodeGroup(id, composition.document.epoch, GroupRecord.of(composition, composition.nextTrust))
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
        assertFalse(lanName(GROUP, phone.id) == lanName(GROUP.replace('1', '2'), phone.id))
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
