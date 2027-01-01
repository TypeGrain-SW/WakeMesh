package dev.wakemesh.channel.link

import com.google.protobuf.ByteString
import dev.wakemesh.channel.PeerTrust
import dev.wakemesh.channel.PinnedConnection
import dev.wakemesh.channel.PinnedTls
import dev.wakemesh.channel.SecureFrame
import dev.wakemesh.channel.TlsIdentity
import dev.wakemesh.channel.identity
import dev.wakemesh.channel.key
import dev.wakemesh.channel.newKeyStore
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

private val LOOPBACK: InetAddress = InetAddress.getLoopbackAddress()

class PeerLinksTest {
    private companion object {
        /** In the order of the IDs. */
        const val PHONE = "20000000-0000-4000-8000-000000000001"
        const val STATION = "20000000-0000-4000-8000-000000000002"
        val phoneTls = newKeyStore().identity
        val stationTls = newKeyStore().identity
        val strangerTls = newKeyStore().identity
    }

    private val nodes = mutableListOf<Node>()

    private inner class Node(
        val id: String,
        identity: TlsIdentity,
        timing: LinkTiming = LinkTiming(),
        /** Runs on the thread of the events. */
        private val onFrame: (ByteArray) -> Unit = {},
    ) : PeerLinkEvents {
        @Volatile
        var members: Map<String, ByteString> = mapOf(PHONE to phoneTls.key, STATION to stationTls.key)
        val seen = LinkedBlockingQueue<String>()
        val links = PeerLinks(identity, id, { members }, this, pauseMs = { 50 }, timing = timing).also { nodes += this }

        override fun onUp(peer: String) = seen.put("up")

        override fun onFrame(peer: String, frame: ByteArray) {
            onFrame(frame)
            seen.put(frame.decodeToString())
        }

        override fun onDown(peer: String) = seen.put("down")

        fun next(): String? = seen.poll(10, TimeUnit.SECONDS)

        fun listen(port: Int = 0) = InetSocketAddress(LOOPBACK, links.listen(LOOPBACK, port))
    }

    private fun phone(timing: LinkTiming = LinkTiming()) = Node(PHONE, phoneTls, timing)

    private fun station(timing: LinkTiming = LinkTiming(), onFrame: (ByteArray) -> Unit = {}) =
        Node(STATION, stationTls, timing, onFrame)

    /** A peer that does what it wants after a proper handshake. */
    private fun raw(identity: TlsIdentity, address: InetSocketAddress): PinnedConnection =
        PinnedTls(identity, PeerTrust { true }).connect(Socket(address.address, address.port).apply { soTimeout = 10_000 })

    private fun awaitTrue(condition: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!condition()) {
            check(System.nanoTime() < end) { "too late" }
            Thread.sleep(10)
        }
    }

    @AfterEach
    fun close() = nodes.forEach { it.links.close() }

    @Test
    fun `members exchange frames in both directions`() {
        val phone = phone()
        val station = station()
        phone.links.connect(STATION, station.listen())
        assertEquals("up", phone.next())
        assertEquals("up", station.next())

        assertTrue(phone.links.send(STATION, "plan".encodeToByteArray()))
        assertTrue(phone.links.send(STATION, "stop".encodeToByteArray()))
        assertTrue(station.links.send(PHONE, ByteArray(SecureFrame.MAX_BYTES) { 'a'.code.toByte() }))

        assertEquals("plan", station.next())
        assertEquals("stop", station.next())
        assertEquals(SecureFrame.MAX_BYTES, phone.next()?.length)
    }

    @Test
    fun `nothing is sent without a connection`() {
        assertFalse(phone().links.send(STATION, ByteArray(1)))
    }

    @Test
    fun `a guessed port does not replace the known one of the same host`() {
        val phone = phone()
        val station = station()
        phone.links.connectIfMoved(STATION, station.listen())
        assertEquals("up", phone.next())
        assertEquals(LOOPBACK, phone.links.addressOf(STATION))
        val closedPort = ServerSocket(0, 1, LOOPBACK).use { it.localPort }
        phone.links.connectIfMoved(STATION, InetSocketAddress(LOOPBACK, closedPort))
        phone.links.connectToHost(STATION, InetSocketAddress(LOOPBACK, closedPort))

        val everybody = station.members
        station.members = everybody - PHONE
        station.links.onMembersChanged()
        assertEquals("down", phone.next())
        assertNull(phone.links.addressOf(STATION))
        station.members = everybody
        assertEquals("up", phone.next())
    }

    @Test
    fun `a known port where nobody answers does not stand in the way`() {
        val phone = phone()
        val station = station()
        val closedPort = ServerSocket(0, 1, LOOPBACK).use { it.localPort }
        val address = station.listen()
        phone.links.connect(STATION, InetSocketAddress(LOOPBACK, closedPort))
        // Until the first attempt has failed, the known port is kept.
        awaitTrue {
            phone.links.connectToHost(STATION, address)
            phone.links.isConnected(STATION)
        }
    }

    @Test
    fun `a stranger gets no connection`() {
        val station = station()
        val address = station.listen()

        assertThrows<IOException> { raw(strangerTls, address).use { it.socket.inputStream.readFrame() } }

        assertNull(station.seen.poll(200, TimeUnit.MILLISECONDS))
    }

    @Test
    fun `a node does not connect to another device at the address of the peer`() {
        val impostor = Node(STATION, strangerTls)
        val phone = phone()
        phone.links.connect(STATION, impostor.listen())

        assertNull(phone.seen.poll(500, TimeUnit.MILLISECONDS))
        assertTrue(impostor.seen.isEmpty())
    }

    @Test
    fun `a member that breaks the framing is disconnected`() {
        val station = station()
        raw(phoneTls, station.listen()).use { peer ->
            assertEquals(0, peer.socket.inputStream.readFrame().size)
            assertEquals("up", station.next())
            peer.socket.outputStream.write(ByteBuffer.allocate(4).putInt(SecureFrame.MAX_BYTES + 1).array())
            assertEquals("down", station.next())
        }
    }

    @Test
    fun `a silent member is disconnected`() {
        val station = station(LinkTiming(keepAliveMs = 100, silenceMs = 500))
        raw(phoneTls, station.listen()).use {
            assertEquals("up", station.next())
            assertEquals("down", station.next())
        }
    }

    @Test
    fun `a quiet connection stays alive`() {
        val timing = LinkTiming(keepAliveMs = 100, silenceMs = 1_000)
        val phone = phone(timing)
        val station = station(timing)
        phone.links.connect(STATION, station.listen())
        assertEquals("up", phone.next())

        assertNull(phone.seen.poll(2_500, TimeUnit.MILLISECONDS))
        assertTrue(phone.links.isConnected(STATION))
    }

    @Test
    fun `one connection stays when both sides connect at once`() {
        repeat(10) {
            val phone = phone()
            val station = station()
            val phoneAddress = phone.listen()
            val stationAddress = station.listen()
            phone.links.connect(STATION, stationAddress)
            station.links.connect(PHONE, phoneAddress)
            awaitTrue { phone.links.isConnected(STATION) && station.links.isConnected(PHONE) }
            // Longer than a handshake: the crossing connections have been compared by then.
            Thread.sleep(300)
            phone.seen.clear()
            station.seen.clear()

            assertTrue(phone.links.send(STATION, "a".encodeToByteArray()))
            assertTrue(station.links.send(PHONE, "b".encodeToByteArray()))
            assertEquals("a", station.next())
            assertEquals("b", phone.next())
            assertTrue(phone.seen.isEmpty() && station.seen.isEmpty())
            phone.links.close()
            station.links.close()
        }
    }

    @Test
    fun `a member that lost the connection comes back although this side has not noticed`() {
        val phone = phone(LinkTiming(crossingMs = 0))
        val address = phone.listen()
        // The phone has the smaller ID, so its own connection is the preferred one.
        val first = station()
        phone.links.connect(STATION, first.listen())
        assertEquals("up", phone.next())
        phone.links.forget(STATION)
        Thread.sleep(20)

        raw(stationTls, address).use {
            assertEquals(0, it.socket.inputStream.readFrame().size)
            assertEquals("up", phone.next())
        }
    }

    @Test
    fun `a revoked member is disconnected and stays out`() {
        val phone = phone()
        val station = station()
        phone.links.connect(STATION, station.listen())
        station.links.connect(PHONE, phone.listen())
        // A connection that ends before the events know it is not reported at all.
        awaitTrue { "up" in phone.seen && phone.links.isConnected(STATION) && station.links.isConnected(PHONE) }

        phone.members = mapOf(PHONE to phoneTls.key)
        phone.links.onMembersChanged()

        assertFalse(phone.links.isConnected(STATION))
        awaitTrue { phone.seen.lastOrNull() == "down" }
        Thread.sleep(500)
        assertFalse(phone.links.isConnected(STATION))
        assertEquals("down", phone.seen.last())
    }

    @Test
    fun `the connection returns after a restart of the peer`() {
        val phone = phone()
        val station = station()
        val address = station.listen()
        phone.links.connect(STATION, address)
        assertEquals("up", phone.next())

        station.links.close()
        assertEquals("down", phone.next())
        val restarted = station()
        restarted.listen(address.port)

        assertEquals("up", phone.next())
        assertEquals("up", restarted.next())
    }

    @Test
    fun `a peer that comes too fast is slowed down and loses nothing`() {
        val gate = CountDownLatch(1)
        val phone = phone()
        val station = station { gate.await() }
        phone.links.connect(STATION, station.listen())
        assertEquals("up", phone.next())
        val frame = ByteArray(SecureFrame.MAX_BYTES) { 'a'.code.toByte() }

        var sent = 0
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        // The buffers of the system take some frames, then the queue is full.
        while (System.nanoTime() < end) if (phone.links.send(STATION, frame)) sent++ else Thread.sleep(5)
        assertFalse(phone.links.send(STATION, frame))
        gate.countDown()

        assertEquals("up", station.next())
        repeat(sent) { assertEquals(SecureFrame.MAX_BYTES, station.next()?.length) }
    }

    @Test
    fun `a member that comes again and again does not take a thread each time`() {
        val gate = CountDownLatch(1)
        val station = station { gate.await() }
        val address = station.listen()
        val peers = List(5) {
            runCatching {
                raw(phoneTls, address).also { peer ->
                    peer.socket.inputStream.readFrame()
                    peer.socket.outputStream.write(framed(byteArrayOf(7)))
                }
            }
        }
        // The first one waits in the event, the second one behind it.
        assertEquals(listOf(true, true, false, false, false), peers.map { it.isSuccess })
        gate.countDown()
        peers.forEach { it.getOrNull()?.close() }
        awaitTrue { station.seen.lastOrNull() == "down" }
    }

    @Test
    fun `a peer that does not greet does not hold the node`() {
        val phone = phone()
        ServerSocket(0, 5, LOOPBACK).use { server ->
            phone.links.connect(STATION, InetSocketAddress(LOOPBACK, server.localPort))
            val silent = PinnedTls(stationTls, PeerTrust { true }).accept(server.accept().apply { soTimeout = 5_000 })
            phone.links.forget(STATION)
            // Far below the time limit of the greeting.
            assertTrue(runCatching { silent.socket.inputStream.read() }.getOrDefault(-1) == -1)
            silent.close()
        }
        assertTrue(phone.seen.isEmpty())
    }

    @Test
    fun `no event comes after the end`() {
        val phone = phone()
        val station = station()
        phone.links.connect(STATION, station.listen())
        assertEquals("up", phone.next())

        phone.links.close()

        assertNull(phone.seen.poll(300, TimeUnit.MILLISECONDS))
        assertFalse(phone.links.isConnected(STATION))
        assertThrows<IOException> { phone.links.listen(LOOPBACK) }
    }

    @Test
    fun `frames have a length in front`() {
        assertArrayEquals(byteArrayOf(0, 0, 0, 2, 7, 8), framed(byteArrayOf(7, 8)))
        assertArrayEquals(byteArrayOf(7, 8), ByteArrayInputStream(framed(byteArrayOf(7, 8))).readFrame())
        assertThrows<IOException> { ByteArrayInputStream(byteArrayOf(-1, -1, -1, -1)).readFrame() }
        assertThrows<IOException> { ByteArrayInputStream(byteArrayOf(0, 0, 0, 2, 7)).readFrame() }
    }
}
