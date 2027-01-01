package dev.wakemesh.channel.pairing

import com.google.protobuf.ByteString
import dev.wakemesh.channel.EcdsaP256Verifier
import dev.wakemesh.channel.HpkeKeys
import dev.wakemesh.channel.PinnedConnection
import dev.wakemesh.channel.PinnedTls
import dev.wakemesh.channel.TestNode
import dev.wakemesh.channel.TlsIdentity
import dev.wakemesh.channel.identity
import dev.wakemesh.channel.key
import dev.wakemesh.channel.newKeyStore
import dev.wakemesh.protocol.DeviceRole
import dev.wakemesh.protocol.MemberRight
import dev.wakemesh.protocol.MembershipOrder
import dev.wakemesh.protocol.MembershipResult
import dev.wakemesh.protocol.VerifiedMembership
import dev.wakemesh.protocol.v1.PairingClaim
import dev.wakemesh.protocol.v1.PairingMessage
import dev.wakemesh.protocol.v1.PairingOffer
import dev.wakemesh.protocol.v1.PairingRefused
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.Callable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

private const val GROUP = "10000000-0000-4000-8000-000000000001"

/** Both sides over a real TLS connection. */
class PairingExchangeTest {
    /** A node with its own certificate. */
    private class Device(id: String, role: String, val tls: TlsIdentity) {
        val node = TestNode(id, role)
        val identity = NodeIdentity(id, tls.key, node.signKey, node.hpke.publicKey)
    }

    private companion object {
        val station = Device("20000000-0000-4000-8000-000000000002", "BEDROOM", newKeyStore().identity)
        val phone = Device("20000000-0000-4000-8000-000000000001", "PHONE", newKeyStore().identity)
        val thief = Device("20000000-0000-4000-8000-000000000009", "PHONE", newKeyStore().identity)
    }

    private val clock = AtomicLong(1_000)
    private val pairing = StationPairing(station.identity, "SM-X130", hasCode = true, clock::get)
    private val executor = Executors.newCachedThreadPool()
    private val listener = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    private val ticket = pairing.ticket("127.0.0.1", listener.localPort, nowUtcMs = 5)
    private val owner = GroupOwner(phone.identity, phone.node.signer)
    private val stored = CopyOnWriteArrayList<VerifiedMembership>()
    private val onPhoneStored = mutableListOf<VerifiedMembership>()

    @AfterEach
    fun close() {
        listener.close()
        executor.shutdownNow()
    }

    private fun serve(with: StationPairing = pairing): Future<StationSession> = executor.submit(
        Callable {
            val plain = listener.accept().apply { soTimeout = 5_000 }
            with.serve(PinnedTls(station.tls, anyPeerWhilePairing).accept(plain))
        },
    )

    private fun connect(from: Device = phone): PinnedConnection {
        val plain = Socket(listener.inetAddress, listener.localPort).apply { soTimeout = 5_000 }
        return PinnedTls(from.tls, ticket.trust).connect(plain)
    }

    private fun begin(from: Device = phone, code: PairingTicket? = ticket) = PhonePairing.start(connect(from), from.identity, code)

    private fun StationSession.confirmLater() = executor.submit(Callable { confirm(stored::add) })

    private fun <T> Future<T>.result(): T = get(10, TimeUnit.SECONDS)

    private fun failureOf(block: () -> Any?): PairingFailure {
        val thrown = runCatching(block).exceptionOrNull()
        val cause = if (thrown is ExecutionException) thrown.cause else thrown
        return assertInstanceOf(PairingException::class.java, cause).failure
    }

    private fun member(device: Device, role: DeviceRole = DeviceRole.BEDROOM, rights: Set<MemberRight> = emptySet()) =
        device.identity.asMember(role, rights)

    /** Reads the next message of the station like a peer that does not use our code. */
    private fun PinnedConnection.next(): PairingMessage {
        val input = DataInputStream(socket.inputStream)
        return PairingMessage.parseFrom(ByteArray(input.readInt()).also(input::readFully))
    }

    /** Hangs up after the refusal, like a real phone, and returns the reason. */
    private fun PinnedConnection.refusal(): String {
        while (true) {
            val message = next()
            if (message.bodyCase == PairingMessage.BodyCase.REFUSED) return message.refused.reason.also { close() }
        }
    }

    private fun PinnedConnection.awaitAccepted() {
        assertEquals(PairingMessage.BodyCase.STATION, next().bodyCase)
        assertEquals(PairingMessage.BodyCase.ACCEPTED, next().bodyCase)
    }

    /** The station waits for the peer to hang up: a connection closed too early loses the last message. */
    private fun PinnedConnection.assertStillOpen() {
        socket.soTimeout = 300
        assertThrows<SocketTimeoutException> { socket.inputStream.read() }
    }

    /** Both devices have shown the check. */
    private fun shown(rights: Set<MemberRight> = emptySet()): Pair<PhonePairing, StationSession> {
        val served = serve()
        val session = begin().apply { offer(GROUP, DeviceRole.BEDROOM, rights) }
        return session to served.result()
    }

    @Test
    fun `a station joins the group after both sides agree`() {
        val rights = setOf(MemberRight.CONTROL_ACTIVE)
        val (onPhone, onStation) = shown(rights)
        assertEquals(onPhone.check, onStation.check)
        assertEquals("SM-X130", onPhone.model)
        assertEquals(DeviceRole.BEDROOM, onStation.offer.role)
        assertEquals(rights, onStation.offer.rights)
        assertTrue(stored.isEmpty())

        val confirmed = onStation.confirmLater()
        onPhone.awaitAccepted()
        assertTrue(stored.isEmpty(), "nothing is saved before the phone agrees")
        val composition = owner.found(GROUP, 2, onPhone.station.asMember(DeviceRole.BEDROOM, rights))
        onPhone.finish(composition) {
            assertTrue(stored.isEmpty(), "the phone saves before it sends")
            onPhoneStored += it
        }
        assertEquals(listOf(composition), onPhoneStored)
        assertEquals(composition.document, confirmed.result().document)
        assertEquals(listOf(composition.message), stored.map { it.message })
        assertInstanceOf(InvitationStage.Closed::class.java, pairing.stage)
    }

    @Test
    fun `without a code both screens show the whole fingerprints`() {
        val manual = StationPairing(station.identity, "SM-X130", hasCode = false, clock::get)
        val served = serve(manual)
        val onPhone = begin(code = null).apply { offer(GROUP, DeviceRole.OFFICE, emptySet()) }
        val expected = PairingCheck.Fingerprints(KeyFingerprint.of(station.tls.key), KeyFingerprint.of(phone.tls.key))
        assertEquals(expected, onPhone.check)
        assertEquals(expected, served.result().check)
        assertEquals(8, expected.phone.groups.size)
    }

    @Test
    fun `a wrong or missing nonce does not consume the invitation`() {
        for (code in listOf(null, PairingTicket("127.0.0.1", 1, ticket.station, PairingTicket.newNonce(), 5))) {
            val served = serve()
            assertEquals(PairingFailure.WRONG_NONCE, failureOf { begin(thief, code) })
            assertEquals(PairingFailure.WRONG_NONCE, failureOf { served.result() })
        }
        assertEquals(InvitationStage.Open, pairing.stage)
        shown()
    }

    @Test
    fun `a stolen code locks out the owner, whose phone shows an error instead of a code`() {
        val first = serve()
        val stolen = begin(thief).apply { offer(GROUP, DeviceRole.BEDROOM, emptySet()) }
        val onStation = first.result()
        val second = serve()
        assertEquals(PairingFailure.ALREADY_USED, failureOf { begin() })
        assertEquals(PairingFailure.ALREADY_USED, failureOf { second.result() })
        // The station does show a code, the one of the thief.
        assertEquals(stolen.check, onStation.check)
        assertNotEquals(PairingCheck.of(station.tls.key, phone.tls.key, ticket.nonce), onStation.check)
        onStation.decline()
        assertEquals(PairingFailure.DECLINED, failureOf { stolen.awaitAccepted() })
        assertTrue(stored.isEmpty())
    }

    @Test
    fun `either owner screen can say no`() {
        val (onPhone, onStation) = shown()
        val confirmed = onStation.confirmLater()
        onPhone.awaitAccepted()
        onPhone.decline()
        assertEquals(PairingFailure.DECLINED, failureOf { confirmed.result() })
        assertEquals(InvitationStage.Closed(InvitationEnd.CANCELLED), pairing.stage)
        assertTrue(stored.isEmpty())
    }

    @Test
    fun `a no of the phone is heard although the station agrees at that moment`() {
        var onConfirming = {}
        val busy = StationPairing(station.identity, "SM-X130", hasCode = false, nowMs = { onConfirming(); clock.get() })
        val served = serve(busy)
        val onPhone = begin(code = null).apply { offer(GROUP, DeviceRole.BEDROOM, emptySet()) }
        val onStation = served.result()
        // The first look at the clock is after the tap of the owner and before the station answers.
        onConfirming = {
            onConfirming = {}
            // Returns when the station has read it and hung up.
            onPhone.decline()
        }

        assertEquals(PairingFailure.DECLINED, failureOf { onStation.confirm(stored::add) })
        assertEquals(PairingFailure.DECLINED, busy.failure)
        assertTrue(stored.isEmpty())
    }

    @Test
    fun `an expired or cancelled invitation is refused`() {
        clock.addAndGet(PairingInvitation.LIFETIME_MS)
        val served = serve()
        assertEquals(PairingFailure.CLOSED, failureOf { begin() })
        assertEquals(PairingFailure.CLOSED, failureOf { served.result() })
    }

    @Test
    fun `a confirmation that comes too late is refused`() {
        val (onPhone, onStation) = shown()
        clock.addAndGet(PairingInvitation.LIFETIME_MS)
        assertEquals(PairingFailure.CLOSED, failureOf { onStation.confirm(stored::add) })
        assertEquals(PairingFailure.CLOSED, failureOf { onPhone.awaitAccepted() })
        assertTrue(stored.isEmpty())
    }

    /** What a dishonest phone could sign after the owner of the station saw something else. */
    @Test
    fun `the station accepts only what its screen has shown`() {
        val other = Device("20000000-0000-4000-8000-000000000003", "OFFICE", phone.tls)
        val signer = phone.node.signer
        val foreignOwner = GroupOwner(phone.identity.copy(tlsKey = thief.tls.key), signer)
        val compositions = listOf(
            "role" to owner.found(GROUP, 2, member(station, DeviceRole.OFFICE)),
            "rights" to owner.found(GROUP, 2, member(station, rights = setOf(MemberRight.CONTROL_ACTIVE))),
            "another station" to owner.found(GROUP, 2, thief.identity.copy(deviceId = other.identity.deviceId).asMember(DeviceRole.BEDROOM)),
            "another key" to owner.found(GROUP, 2, station.identity.copy(hpkeKey = HpkeKeys.generate().publicKey).asMember(DeviceRole.BEDROOM)),
            "another group" to owner.found("10000000-0000-4000-8000-000000000002", 2, member(station)),
            "another owner" to GroupOwner(thief.identity, thief.node.signer).found(GROUP, 2, member(station)),
            "another connection" to foreignOwner.found(GROUP, 2, member(station)),
        )
        for ((name, composition) in compositions) {
            val invitation = StationPairing(station.identity, "", hasCode = true, clock::get)
            val nonce = invitation.ticket("127.0.0.1", 1, 5).nonce
            val served = serve(invitation)
            val connection = connect()
            val output = DataOutputStream(connection.socket.outputStream)
            fun send(message: PairingMessage.Builder) = message.build().toByteArray().let {
                output.writeInt(it.size)
                output.write(it)
            }
            send(PairingMessage.newBuilder().setClaim(PairingClaim.newBuilder().setVersion(1).setNonce(nonce)))
            send(
                PairingMessage.newBuilder().setOffer(
                    PairingOffer.newBuilder().setGroupId(GROUP).setOwnerId(phone.identity.deviceId)
                        .setSignKey(phone.identity.signKey).setRole("BEDROOM"),
                ),
            )
            val confirmed = served.result().confirmLater()
            connection.awaitAccepted()
            send(PairingMessage.newBuilder().setMembership(composition.message))
            assertEquals(PairingFailure.INVALID.name, connection.refusal(), name)
            assertEquals(PairingFailure.INVALID, failureOf { confirmed.result() }, name)
            assertTrue(stored.isEmpty(), name)
        }
    }

    @Test
    fun `an offer that the screen cannot show is refused`() {
        val good = PairingOffer.newBuilder().setGroupId(GROUP).setOwnerId(phone.identity.deviceId)
            .setSignKey(phone.identity.signKey).setRole("BEDROOM").build()
        val offers = listOf(
            good.toBuilder().setRole("PHONE"),
            good.toBuilder().setRole("KITCHEN"),
            good.toBuilder().addRights("EVERYTHING"),
            good.toBuilder().addRights("CONTROL_ACTIVE").addRights("CONTROL_ACTIVE"),
            good.toBuilder().setGroupId("group"),
            good.toBuilder().setOwnerId(station.identity.deviceId),
            good.toBuilder().setSignKey(ByteString.copyFromUtf8("key")),
        )
        for (offer in offers) {
            val invitation = StationPairing(station.identity, "", hasCode = true, clock::get)
            val nonce = invitation.ticket("127.0.0.1", 1, 5).nonce
            val served = serve(invitation)
            connect().use { connection ->
                val output = DataOutputStream(connection.socket.outputStream)
                val claim = PairingClaim.newBuilder().setVersion(1).setNonce(nonce)
                for (message in listOf(PairingMessage.newBuilder().setClaim(claim), PairingMessage.newBuilder().setOffer(offer))) {
                    val bytes = message.build().toByteArray()
                    output.writeInt(bytes.size)
                    output.write(bytes)
                }
                assertEquals(PairingFailure.INVALID.name, connection.refusal())
                assertEquals(PairingFailure.INVALID, failureOf { served.result() })
            }
        }
    }

    @Test
    fun `rubbish ends the connection and leaves the invitation open`() {
        val claimOfTheFuture = PairingMessage.newBuilder().setClaim(PairingClaim.newBuilder().setVersion(2).setNonce(ticket.nonce)).build()
        val messages = listOf(
            byteArrayOf(-1, -1, -1, -1) to PairingFailure.INVALID,
            byteArrayOf(0, 0, 0, 0) to PairingFailure.INVALID,
            byteArrayOf(0, 1, 0, 0) to PairingFailure.INVALID,
            byteArrayOf(0, 0, 0, 2, 7, 7) to PairingFailure.INVALID,
            byteArrayOf(0, 0, 0, claimOfTheFuture.serializedSize.toByte()) + claimOfTheFuture.toByteArray() to PairingFailure.UNSUPPORTED_VERSION,
        )
        for ((bytes, failure) in messages) {
            val served = serve()
            connect(thief).use {
                it.socket.outputStream.write(bytes)
                assertEquals(failure.name, it.refusal())
                assertEquals(failure, failureOf { served.result() })
            }
        }
        val served = serve()
        connect(thief).socket.close()
        assertEquals(PairingFailure.CONNECTION, failureOf { served.result() })
        assertEquals(InvitationStage.Open, pairing.stage)
    }

    @Test
    fun `the station does not hang up before the phone has read the result`() {
        val served = serve()
        connect().use { connection ->
            val output = DataOutputStream(connection.socket.outputStream)
            fun send(message: PairingMessage.Builder) = message.build().toByteArray().let {
                output.writeInt(it.size)
                output.write(it)
            }
            send(PairingMessage.newBuilder().setClaim(PairingClaim.newBuilder().setVersion(1).setNonce(ticket.nonce)))
            send(
                PairingMessage.newBuilder().setOffer(
                    PairingOffer.newBuilder().setGroupId(GROUP).setOwnerId(phone.identity.deviceId)
                        .setSignKey(phone.identity.signKey).setRole("BEDROOM"),
                ),
            )
            val confirmed = served.result().confirmLater()
            connection.awaitAccepted()
            send(PairingMessage.newBuilder().setMembership(owner.found(GROUP, 2, member(station)).message))
            assertEquals(PairingMessage.BodyCase.DONE, connection.next().bodyCase)
            connection.assertStillOpen()
            // A silent phone does not hold the station for long.
            confirmed.get(5, TimeUnit.SECONDS)
        }
        assertEquals(1, stored.size)
    }

    @Test
    fun `the station does not hang up before the peer has read the refusal`() {
        val served = serve()
        connect(thief).use {
            it.socket.outputStream.write(byteArrayOf(0, 0, 0, 0))
            assertEquals(PairingFailure.INVALID.name, it.next().refused.reason)
            it.assertStillOpen()
            assertEquals(PairingFailure.INVALID, failureOf { served.result() })
        }
    }

    @Test
    fun `a composition before the owner has agreed is refused`() {
        val served = serve()
        connect().use { connection ->
            val output = DataOutputStream(connection.socket.outputStream)
            val claim = PairingClaim.newBuilder().setVersion(1).setNonce(ticket.nonce)
            val offer = PairingOffer.newBuilder().setGroupId(GROUP).setOwnerId(phone.identity.deviceId)
                .setSignKey(phone.identity.signKey).setRole("BEDROOM")
            val messages = listOf(
                PairingMessage.newBuilder().setClaim(claim),
                PairingMessage.newBuilder().setOffer(offer),
                PairingMessage.newBuilder().setMembership(owner.found(GROUP, 2, member(station)).message),
            )
            for (message in messages) {
                val bytes = message.build().toByteArray()
                output.writeInt(bytes.size)
                output.write(bytes)
            }
            assertEquals(PairingFailure.INVALID.name, connection.refusal())
            assertEquals(PairingFailure.INVALID, failureOf { served.result().confirm(stored::add) })
        }
        assertTrue(stored.isEmpty())
    }

    /** Otherwise both sides would wait for each other. */
    @Test
    fun `whoever hears a refusal hangs up at once`() {
        val served = serve()
        connect(thief).use {
            val refusal = PairingMessage.newBuilder().setRefused(PairingRefused.newBuilder().setReason("DECLINED")).build().toByteArray()
            DataOutputStream(it.socket.outputStream).run {
                writeInt(refusal.size)
                write(refusal)
            }
            assertEquals(PairingFailure.DECLINED, failureOf { served.result() })
            it.socket.soTimeout = 500
            // The end of the stream or a reset connection, but no silence and no second refusal.
            val read = runCatching { it.socket.inputStream.read() }
            assertTrue(read.getOrDefault(-1) == -1 && read.exceptionOrNull() !is SocketTimeoutException, "$read")
        }
    }

    @Test
    fun `a station that cannot save tells the phone`() {
        val (onPhone, onStation) = shown()
        var whileSaving: InvitationStage? = null
        val confirmed = executor.submit(
            Callable {
                onStation.confirm {
                    whileSaving = pairing.stage
                    pairing.cancel()
                    error("disk full")
                }
            },
        )
        onPhone.awaitAccepted()
        val composition = owner.found(GROUP, 2, member(station))
        assertEquals(PairingFailure.STORAGE_ERROR, failureOf { onPhone.finish(composition) {} })
        assertEquals(PairingFailure.STORAGE_ERROR, failureOf { confirmed.result() })
        assertFalse(whileSaving is InvitationStage.Closed, "not complete before it is saved")
        assertEquals(InvitationStage.Closed(InvitationEnd.CANCELLED), pairing.stage)
    }

    @Test
    fun `the phone sends only the composition it has offered`() {
        val (onPhone, _) = shown()
        assertThrows<IllegalArgumentException> { onPhone.finish(owner.found(GROUP, 2, member(station, DeviceRole.OFFICE))) {} }
    }

    @Test
    fun `a phone that cannot save sends nothing`() {
        val (onPhone, onStation) = shown()
        val confirmed = onStation.confirmLater()
        onPhone.awaitAccepted()
        val composition = owner.found(GROUP, 2, member(station))
        assertEquals(PairingFailure.STORAGE_ERROR, failureOf { onPhone.finish(composition) { error("disk full") } })
        assertEquals(PairingFailure.STORAGE_ERROR, failureOf { confirmed.result() })
        assertTrue(stored.isEmpty())
    }

    @Test
    fun `a second tap on the station does not disturb the first`() {
        val (onPhone, onStation) = shown()
        val confirmed = onStation.confirmLater()
        onPhone.awaitAccepted()
        assertEquals(PairingFailure.ALREADY_USED, failureOf { onStation.confirm(stored::add) })
        onPhone.finish(owner.found(GROUP, 2, member(station))) {}
        confirmed.result()
        assertEquals(1, stored.size)
    }

    @Test
    fun `closing the screen of the station ends a session that has begun`() {
        val (onPhone, onStation) = shown()
        val confirmed = onStation.confirmLater()
        onPhone.awaitAccepted()
        pairing.cancel()
        assertEquals(PairingFailure.CONNECTION, failureOf { confirmed.result() })
        assertEquals(PairingFailure.CONNECTION, failureOf { onPhone.finish(owner.found(GROUP, 2, member(station))) {} })
        assertEquals(InvitationStage.Closed(InvitationEnd.CANCELLED), pairing.stage)
        assertTrue(stored.isEmpty())
    }

    @Test
    fun `a running confirmation tells the phone that the time is over`() {
        val (onPhone, onStation) = shown()
        val confirmed = onStation.confirmLater()
        onPhone.awaitAccepted()
        clock.addAndGet(PairingInvitation.LIFETIME_MS)
        pairing.cancel()
        assertEquals(PairingFailure.CLOSED, failureOf { onPhone.finish(owner.found(GROUP, 2, member(station))) {} })
        assertEquals(PairingFailure.CLOSED, failureOf { confirmed.result() })
        assertEquals(InvitationStage.Closed(InvitationEnd.EXPIRED), pairing.stage)
    }

    @Test
    fun `an expired session without an answer is disconnected`() {
        val (onPhone, _) = shown()
        clock.addAndGet(PairingInvitation.LIFETIME_MS)
        pairing.cancel()
        assertEquals(PairingFailure.CONNECTION, failureOf { onPhone.awaitAccepted() })
    }

    @Test
    fun `an identity that does not belong to the connection is refused`() {
        val served = serve()
        connect().use { assertThrows<IllegalArgumentException> { PhonePairing.start(it, thief.identity, ticket) } }
        assertEquals(PairingFailure.CONNECTION, failureOf { served.result() })
        val other = serve(StationPairing(thief.identity, "", hasCode = true, clock::get))
        connect().use { assertInstanceOf(IllegalArgumentException::class.java, runCatching { other.result() }.exceptionOrNull()?.cause) }
    }

    /** Every byte restarts the timeout of the socket, so only the limit for the whole message helps. */
    @Test
    fun `a peer that sends byte after byte does not hold the station`() {
        val slow = StationPairing(station.identity, "", hasCode = true, clock::get, stepTimeoutMs = 200)
        val isSlow = AtomicBoolean()
        val isConnected = CountDownLatch(1)
        val served = executor.submit(
            Callable {
                val plain = listener.accept().apply { soTimeout = 5_000 }
                val connection = PinnedTls(station.tls, anyPeerWhilePairing).accept(plain)
                isConnected.countDown()
                val start = System.nanoTime()
                val failure = failureOf { slow.serve(connection) }
                failure to TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
            },
        )
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { proxy ->
            val near = Socket(proxy.inetAddress, proxy.localPort).apply { soTimeout = 5_000 }
            val inside = proxy.accept()
            val far = Socket(listener.inetAddress, listener.localPort)
            executor.execute { val _ = runCatching { far.inputStream.copyTo(inside.outputStream) } }
            executor.execute {
                val _ = runCatching {
                    while (true) {
                        val byte = inside.inputStream.read()
                        if (byte < 0) break
                        if (isSlow.get()) Thread.sleep(100)
                        far.outputStream.write(byte)
                    }
                }
            }
            val connection = PinnedTls(phone.tls, ticket.trust).connect(near)
            assertTrue(isConnected.await(10, TimeUnit.SECONDS))
            isSlow.set(true)
            DataOutputStream(connection.socket.outputStream).writeInt(100)
            val (failure, tookMs) = served.result()
            assertEquals(PairingFailure.TIMEOUT, failure)
            assertTrue(tookMs < 2_000, "$tookMs ms")
            listOf(near, inside, far).forEach { it.close() }
        }
        assertEquals(InvitationStage.Open, slow.stage)
    }

    @Test
    fun `a second station and a replaced one get a larger epoch`() {
        val first = owner.found(GROUP, 2, member(station))
        val office = Device("20000000-0000-4000-8000-000000000003", "OFFICE", newKeyStore().identity)
        val second = owner.add(first, member(office, DeviceRole.OFFICE), mayReplace = false)
        assertEquals(3, second.document.epoch)
        assertEquals(3, second.document.membersCount)
        val reset = station.identity.copy(signKey = TestNode("", "").signKey, tlsKey = thief.tls.key).asMember(DeviceRole.BEDROOM)
        val existing = assertThrows<MemberExistsException> { owner.add(second, reset, mayReplace = false) }.existing
        assertEquals(member(station), existing)
        val third = owner.add(second, reset, mayReplace = true)
        assertEquals(4, third.document.epoch)
        assertEquals(1, third.document.membersList.count { it.deviceId == station.identity.deviceId })
        assertThrows<CompositionException> { owner.add(first, office.identity.copy(signKey = station.identity.signKey).asMember(DeviceRole.OFFICE), mayReplace = false) }
    }

    @Test
    fun `a removed station is not in the next composition, and the owner may stay alone`() {
        val first = owner.found(GROUP, 2, member(station))
        val alone = owner.remove(first, station.identity.deviceId)
        assertEquals(3, alone.document.epoch)
        assertEquals(listOf(phone.identity.deviceId), alone.document.membersList.map { it.deviceId })
        assertEquals(MembershipOrder.NEWER, alone.orderAfter(first))
        assertThrows<IllegalArgumentException> { owner.remove(alone, station.identity.deviceId) }
        assertThrows<IllegalArgumentException> { owner.remove(first, phone.identity.deviceId) }
        assertEquals(4, owner.add(alone, member(station), mayReplace = false).document.epoch)
    }

    @Test
    fun `the address at the relay stays in the next compositions until the owner takes it away`() {
        val route = "3f0c7a52-90de-4b1c-8a6f-5d2e71b9c048"
        val office = Device("20000000-0000-4000-8000-000000000003", "OFFICE", newKeyStore().identity)
        val first = owner.found(GROUP, 2, member(station))
        assertEquals("", first.document.cloudRoute)
        val on = owner.useCloud(first, route)
        assertEquals(3, on.document.epoch)
        assertEquals(first.document.membersList, on.document.membersList)
        val added = owner.add(on, office.identity.asMember(DeviceRole.OFFICE), mayReplace = false)
        val removed = owner.remove(added, station.identity.deviceId)
        val renewed = owner.replaceSignKey(removed, TestNode("", "").signKey)
        assertEquals(List(4) { route }, listOf(on, added, removed, renewed).map { it.document.cloudRoute })
        assertEquals("", owner.useCloud(removed, null).document.cloudRoute)
        assertThrows<IllegalArgumentException> { owner.useCloud(on, route) }
        assertThrows<CompositionException> { owner.useCloud(first, GROUP) }
    }

    @Test
    fun `a new signing key of the owner is announced with the previous one`() {
        val first = owner.found(GROUP, 2, member(station))
        val next = TestNode("", "")
        val announced = owner.replaceSignKey(first, next.signKey)
        assertEquals(3, announced.document.epoch)
        assertEquals(first.document.membersList.drop(1), announced.document.membersList.drop(1))
        // What a station does with it: the trust comes from the composition before.
        assertTrue(VerifiedMembership.verify(announced.message, first.nextTrust, EcdsaP256Verifier) is MembershipResult.Verified)
        assertEquals(next.signKey, announced.nextTrust.ownerSignKey)

        val renewed = GroupOwner(phone.identity.copy(signKey = next.signKey), next.signer)
        val later = renewed.remove(announced, station.identity.deviceId)
        assertTrue(VerifiedMembership.verify(later.message, announced.nextTrust, EcdsaP256Verifier) is MembershipResult.Verified)
        // A station that has missed the announcement refuses it, and nobody can go on with the old key.
        assertTrue(VerifiedMembership.verify(later.message, first.nextTrust, EcdsaP256Verifier) is MembershipResult.Rejected)
        val outdated = owner.remove(announced, station.identity.deviceId)
        assertTrue(VerifiedMembership.verify(outdated.message, announced.nextTrust, EcdsaP256Verifier) is MembershipResult.Rejected)

        assertThrows<IllegalArgumentException> { owner.replaceSignKey(first, phone.identity.signKey) }
        assertThrows<CompositionException> { owner.replaceSignKey(first, station.identity.signKey) }
    }
}
