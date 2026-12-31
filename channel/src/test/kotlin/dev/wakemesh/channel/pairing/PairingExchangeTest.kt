package dev.wakemesh.channel.pairing

import com.google.protobuf.ByteString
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
import dev.wakemesh.protocol.VerifiedMembership
import dev.wakemesh.protocol.v1.PairingClaim
import dev.wakemesh.protocol.v1.PairingMessage
import dev.wakemesh.protocol.v1.PairingOffer
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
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
    private val nonce = PairingTicket.newNonce()
    private val pairing = StationPairing(station.identity, "SM-X130", nonce, clock::get)
    private val executor = Executors.newCachedThreadPool()
    private val listener = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    private val ticket = PairingTicket("127.0.0.1", listener.localPort, KeyFingerprint.of(station.tls.key), nonce, 5)
    private val owner = GroupOwner(phone.identity, phone.node.signer)
    private val stored = mutableListOf<VerifiedMembership>()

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
        onPhone.finish(composition)
        assertEquals(composition.document, confirmed.result().document)
        assertEquals(listOf(composition.message), stored.map { it.message })
        assertInstanceOf(InvitationStage.Closed::class.java, pairing.stage)
    }

    @Test
    fun `without a code both screens show the whole fingerprints`() {
        val manual = StationPairing(station.identity, "SM-X130", nonce = null, clock::get)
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
    fun `a stolen code locks out the owner, but the screens differ`() {
        val first = serve()
        val stolen = begin(thief).apply { offer(GROUP, DeviceRole.BEDROOM, emptySet()) }
        val onStation = first.result()
        val second = serve()
        assertEquals(PairingFailure.ALREADY_USED, failureOf { begin() })
        assertEquals(PairingFailure.ALREADY_USED, failureOf { second.result() })
        // The thief has its own code. The phone of the owner never shows this one.
        assertEquals(stolen.check, onStation.check)
        assertNotEquals(PairingCheck.of(station.tls.key, phone.tls.key, nonce), onStation.check)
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
            val invitation = StationPairing(station.identity, "", nonce, clock::get)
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
            send(PairingMessage.newBuilder().setMembership(composition.message))
            assertEquals(PairingFailure.INVALID, failureOf { confirmed.result() }, name)
            assertTrue(stored.isEmpty(), name)
            connection.socket.close()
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
            val served = serve(StationPairing(station.identity, "", nonce, clock::get))
            connect().socket.use { socket ->
                val output = DataOutputStream(socket.outputStream)
                val claim = PairingClaim.newBuilder().setVersion(1).setNonce(nonce)
                for (message in listOf(PairingMessage.newBuilder().setClaim(claim), PairingMessage.newBuilder().setOffer(offer))) {
                    val bytes = message.build().toByteArray()
                    output.writeInt(bytes.size)
                    output.write(bytes)
                }
                assertEquals(PairingFailure.INVALID, failureOf { served.result() })
            }
        }
    }

    @Test
    fun `rubbish ends the connection and leaves the invitation open`() {
        val claimOfTheFuture = PairingMessage.newBuilder().setClaim(PairingClaim.newBuilder().setVersion(2).setNonce(nonce)).build()
        val messages = listOf(
            byteArrayOf(-1, -1, -1, -1) to PairingFailure.INVALID,
            byteArrayOf(0, 0, 0, 0) to PairingFailure.INVALID,
            byteArrayOf(0, 1, 0, 0) to PairingFailure.INVALID,
            byteArrayOf(0, 0, 0, 2, 7, 7) to PairingFailure.INVALID,
            byteArrayOf(0, 0, 0, claimOfTheFuture.serializedSize.toByte()) + claimOfTheFuture.toByteArray() to PairingFailure.UNSUPPORTED_VERSION,
        )
        for ((bytes, failure) in messages) {
            val served = serve()
            connect(thief).socket.use {
                it.outputStream.write(bytes)
                assertEquals(failure, failureOf { served.result() })
            }
        }
        val served = serve()
        connect(thief).socket.close()
        assertEquals(PairingFailure.CONNECTION, failureOf { served.result() })
        assertEquals(InvitationStage.Open, pairing.stage)
    }

    @Test
    fun `a station that cannot save tells the phone`() {
        val (onPhone, onStation) = shown()
        val confirmed = executor.submit(Callable { onStation.confirm { error("disk full") } })
        onPhone.awaitAccepted()
        val composition = owner.found(GROUP, 2, member(station))
        assertEquals(PairingFailure.STORAGE_ERROR, failureOf { onPhone.finish(composition) })
        assertEquals(PairingFailure.STORAGE_ERROR, failureOf { confirmed.result() })
    }

    @Test
    fun `the phone sends only the composition it has offered`() {
        val (onPhone, _) = shown()
        assertThrows<IllegalArgumentException> { onPhone.finish(owner.found(GROUP, 2, member(station, DeviceRole.OFFICE))) }
    }

    @Test
    fun `a second station and a replaced one get a larger epoch`() {
        val first = owner.found(GROUP, 2, member(station))
        val office = Device("20000000-0000-4000-8000-000000000003", "OFFICE", newKeyStore().identity)
        val second = owner.add(first, member(office, DeviceRole.OFFICE))
        assertEquals(3, second.document.epoch)
        assertEquals(3, second.document.membersCount)
        val reset = station.identity.copy(signKey = TestNode("", "").signKey, tlsKey = thief.tls.key).asMember(DeviceRole.BEDROOM)
        val third = owner.add(second, reset)
        assertEquals(4, third.document.epoch)
        assertEquals(1, third.document.membersList.count { it.deviceId == station.identity.deviceId })
        assertThrows<CompositionException> { owner.add(first, office.identity.copy(signKey = station.identity.signKey).asMember(DeviceRole.OFFICE)) }
    }
}
