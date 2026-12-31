package dev.wakemesh.channel.pairing

import dev.wakemesh.channel.PinnedTls
import dev.wakemesh.channel.TestNode
import dev.wakemesh.channel.TlsIdentity
import dev.wakemesh.channel.identity
import dev.wakemesh.channel.key
import dev.wakemesh.channel.newKeyStore
import dev.wakemesh.protocol.DeviceRole
import dev.wakemesh.protocol.VerifiedMembership
import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

private const val GROUP = "10000000-0000-4000-8000-000000000001"

class PairingListenerTest {
    private class Device(id: String, role: String, val tls: TlsIdentity) {
        val node = TestNode(id, role)
        val identity = NodeIdentity(id, tls.key, node.signKey, node.hpke.publicKey)
    }

    private companion object {
        val station = Device("20000000-0000-4000-8000-000000000002", "BEDROOM", newKeyStore().identity)
        val phone = Device("20000000-0000-4000-8000-000000000001", "PHONE", newKeyStore().identity)
        val loopback: InetAddress = InetAddress.getLoopbackAddress()
    }

    private val clock = AtomicLong(1_000)
    private val pairing = StationPairing(station.identity, "SM-X130", hasCode = true, clock::get)
    private val sessions = LinkedBlockingQueue<StationSession>()
    private val ends = CopyOnWriteArrayList<InvitationEnd>()
    private val ended = CompletableFuture<InvitationEnd>()
    @Volatile
    private var reason: PairingFailure? = null
    private val sockets = mutableListOf<Socket>()
    private val events = object : PairingListenerEvents {
        override fun onSession(session: StationSession) {
            sessions += session
        }

        override fun onEnd(end: InvitationEnd, failure: PairingFailure?) {
            ends += end
            reason = failure
            ended.complete(end)
        }
    }
    private val listener = PairingListener(loopback, station.tls, pairing, events)
    private val ticket = pairing.ticket("127.0.0.1", listener.port, nowUtcMs = 5)

    @AfterEach
    fun close() {
        listener.close()
        sockets.forEach { it.close() }
    }

    private fun plain() = Socket(loopback, listener.port).apply { soTimeout = 5_000 }.also(sockets::add)

    private fun begin(code: PairingTicket = ticket) =
        PhonePairing.start(PinnedTls(phone.tls, ticket.trust).connect(plain()), phone.identity, code)

    private fun session(): StationSession = checkNotNull(sessions.poll(10, TimeUnit.SECONDS)) { "no session" }

    /** The station hangs up without a word. */
    private fun Socket.isRefused(timeoutMs: Int): Boolean {
        soTimeout = timeoutMs
        return try {
            getInputStream().read() < 0
        } catch (_: java.net.SocketTimeoutException) {
            false
        } catch (_: IOException) {
            true
        }
    }

    private fun assertPortClosed() {
        assertThrows<ConnectException> { plain() }
    }

    @Test
    fun `a phone joins and the port closes`() {
        val onPhone = begin().apply { offer(GROUP, DeviceRole.BEDROOM, emptySet()) }
        val stored = CompletableFuture<VerifiedMembership>()
        val onStation = session()
        val confirming = thread { val _ = onStation.confirm { stored.complete(it) } }
        onPhone.awaitAccepted()
        val composition = GroupOwner(phone.identity, phone.node.signer)
            .found(GROUP, 2, station.identity.asMember(DeviceRole.BEDROOM))
        onPhone.finish(composition) {}
        confirming.join(10_000)
        assertEquals(composition.document, stored.get(1, TimeUnit.SECONDS).document)
        assertEquals(InvitationEnd.COMPLETED, ended.get(10, TimeUnit.SECONDS))
        assertPortClosed()
        assertEquals(1, ends.size)
    }

    /** The station may be slow to save, and its owner may close the screen meanwhile. */
    @Test
    fun `closing while the composition is being saved changes nothing`() {
        val onPhone = begin().apply { offer(GROUP, DeviceRole.BEDROOM, emptySet()) }
        val onStation = session()
        val isSaving = CountDownLatch(1)
        val mayFinish = CountDownLatch(1)
        val confirming = thread {
            val _ = onStation.confirm {
                isSaving.countDown()
                check(mayFinish.await(10, TimeUnit.SECONDS))
            }
        }
        onPhone.awaitAccepted()
        val composition = GroupOwner(phone.identity, phone.node.signer)
            .found(GROUP, 2, station.identity.asMember(DeviceRole.BEDROOM))
        val finished = CompletableFuture.runAsync { onPhone.finish(composition) {} }
        assertTrue(isSaving.await(10, TimeUnit.SECONDS))
        listener.close()
        assertTrue(ends.isEmpty())
        mayFinish.countDown()
        finished.get(10, TimeUnit.SECONDS)
        confirming.join(10_000)
        assertEquals(InvitationEnd.COMPLETED, ended.get(10, TimeUnit.SECONDS))
    }

    @Test
    fun `the port closes with the invitation`() {
        val silent = plain()
        clock.addAndGet(PairingInvitation.LIFETIME_MS)
        assertEquals(InvitationEnd.EXPIRED, ended.get(10, TimeUnit.SECONDS))
        assertPortClosed()
        assertTrue(silent.isRefused(5_000))
    }

    @Test
    fun `closing cancels the invitation and hangs up`() {
        val onPhone = begin().apply { offer(GROUP, DeviceRole.BEDROOM, emptySet()) }
        val onStation = session()
        listener.close()
        assertEquals(InvitationEnd.CANCELLED, ended.get(10, TimeUnit.SECONDS))
        assertPortClosed()
        assertEquals(PairingFailure.CONNECTION, assertThrows<PairingException> { onPhone.awaitAccepted() }.failure)
        assertEquals(PairingFailure.CLOSED, assertThrows<PairingException> { onStation.confirm {} }.failure)
        assertEquals(listOf(InvitationEnd.CANCELLED), ends)
        assertNull(reason, "the owner of the station has done it")
    }

    /** Before the owner of the station has answered. */
    @Test
    fun `a no of the phone ends the invitation at once`() {
        val onPhone = begin().apply { offer(GROUP, DeviceRole.BEDROOM, emptySet()) }
        val onStation = session()
        onPhone.decline()
        assertEquals(InvitationEnd.CANCELLED, ended.get(3, TimeUnit.SECONDS))
        assertEquals(PairingFailure.DECLINED, reason)
        assertEquals(PairingFailure.DECLINED, assertThrows<PairingException> { onStation.confirm {} }.failure)
        assertPortClosed()
    }

    @Test
    fun `a phone that leaves ends the invitation at once`() {
        val onPhone = begin().apply { offer(GROUP, DeviceRole.BEDROOM, emptySet()) }
        assertNotNull(session())
        onPhone.close()
        assertEquals(InvitationEnd.CANCELLED, ended.get(3, TimeUnit.SECONDS))
        assertEquals(PairingFailure.CONNECTION, reason)
    }

    @Test
    fun `an offer that the station does not understand is named as the reason`() {
        val onPhone = begin()
        assertThrows<PairingException> {
            onPhone.offer(GROUP, DeviceRole.PHONE, emptySet())
            onPhone.awaitAccepted()
        }
        assertEquals(InvitationEnd.CANCELLED, ended.get(5, TimeUnit.SECONDS))
        assertEquals(PairingFailure.INVALID, reason)
        assertNull(sessions.poll())
    }

    @Test
    fun `a session that expires is not a failure of the phone`() {
        begin().apply { offer(GROUP, DeviceRole.BEDROOM, emptySet()) }
        assertNotNull(session())
        clock.addAndGet(PairingInvitation.LIFETIME_MS)
        assertEquals(InvitationEnd.EXPIRED, ended.get(10, TimeUnit.SECONDS))
        assertNull(reason)
    }

    @Test
    fun `the second phone learns that the code was used`() {
        begin().apply { offer(GROUP, DeviceRole.BEDROOM, emptySet()) }
        assertNotNull(session())
        assertEquals(PairingFailure.ALREADY_USED, assertThrows<PairingException> { begin() }.failure)
        assertNull(sessions.poll())
    }

    @Test
    fun `one address does not take all places`() {
        val silent = List(PairingListener.MAX_VISITORS_PER_ADDRESS) { plain() }
        assertTrue(plain().isRefused(5_000))
        assertTrue(silent.none { it.isRefused(100) })
        // A place is free again as soon as one of them leaves.
        silent.forEach { it.close() }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (plain().isRefused(200)) check(System.nanoTime() < deadline) { "still refused" }
    }

    @Test
    fun `an address that fails again and again is ignored`() {
        val wrong = PairingTicket("127.0.0.1", 1, ticket.station, PairingTicket.newNonce(), 5)
        var refusals = 0
        while (runCatching { begin(wrong) }.exceptionOrNull() is PairingException) refusals++
        // The station counts a failure after it has hung up, so the last one may come late.
        val limit = PairingListener.MAX_FAILURES_PER_ADDRESS
        assertTrue(refusals in limit..limit + PairingListener.MAX_VISITORS_PER_ADDRESS, "$refusals")
        assertThrows<IOException> { begin() }
        assertEquals(InvitationStage.Open, pairing.stage)
    }

    @Test
    fun `it never listens in every network`() {
        assertThrows<IllegalArgumentException> {
            PairingListener(InetAddress.getByName("0.0.0.0"), station.tls, pairing, events)
        }
    }
}
