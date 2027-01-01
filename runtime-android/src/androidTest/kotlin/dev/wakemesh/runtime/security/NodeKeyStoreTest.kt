package dev.wakemesh.runtime.security

import android.content.Context
import android.os.SystemClock
import android.os.UserManager
import android.security.keystore.KeyInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.protobuf.ByteString
import dev.wakemesh.channel.EcdsaP256Verifier
import dev.wakemesh.channel.FrameOpener
import dev.wakemesh.channel.FrameSealer
import dev.wakemesh.channel.HpkeKeys
import dev.wakemesh.channel.OpenResult
import dev.wakemesh.channel.PeerTrust
import dev.wakemesh.channel.PinnedTls
import dev.wakemesh.channel.SealResult
import dev.wakemesh.channel.pairing.NodeIdentity
import dev.wakemesh.channel.pairing.PairingException
import dev.wakemesh.channel.pairing.PairingFailure
import dev.wakemesh.channel.pairing.PhonePairing
import dev.wakemesh.channel.pairing.StationPairing
import dev.wakemesh.channel.pairing.anyPeerWhilePairing
import dev.wakemesh.protocol.DeviceRole
import dev.wakemesh.protocol.EncodeResult
import dev.wakemesh.protocol.EnvelopeHeader
import dev.wakemesh.protocol.MembershipResult
import dev.wakemesh.protocol.MembershipTrust
import dev.wakemesh.protocol.Payload
import dev.wakemesh.protocol.VerifiedMembership
import dev.wakemesh.protocol.WireCodec
import dev.wakemesh.protocol.encodeMembershipDocument
import dev.wakemesh.protocol.membershipSigningInput
import dev.wakemesh.protocol.v1.AlarmDelete
import dev.wakemesh.protocol.v1.Member
import dev.wakemesh.protocol.v1.Membership
import dev.wakemesh.protocol.v1.MembershipDocument
import dev.wakemesh.runtime.storage.StorageException
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyFactory
import java.security.KeyStore
import java.security.Signature
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

private const val GROUP = "10000000-0000-4000-8000-000000000001"
private const val PHONE = "20000000-0000-4000-8000-000000000001"
private const val STATION = "20000000-0000-4000-8000-000000000002"
private const val NOW = 1_800_000_000_000L

/** Real Android Keystore. Uses its own aliases and directories, never the identity of the installed app. */
@RunWith(AndroidJUnit4::class)
class NodeKeyStoreTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val directory = File(context.cacheDir, "node-keys-test")
    private val phoneStore = store("phone")
    private val stationStore = store("station")

    private fun store(name: String, isUnlocked: Boolean = true) =
        NodeKeyStore(File(directory, name), "wakemesh.test.$name") { isUnlocked }

    @Before
    @After
    fun clean() {
        phoneStore.delete()
        stationStore.delete()
        directory.deleteRecursively()
    }

    private fun NodeKeyStore.ready() = (load() as NodeKeysState.Ready).keys

    private fun member(id: String, role: String, keys: NodeKeys): Member = Member.newBuilder()
        .setDeviceId(id).setRole(role)
        .setTlsKey(keys.tlsPublicKey).setSignKey(keys.signKey).setHpkeKey(keys.hpke.publicKey)
        .build()

    private fun composition(phone: NodeKeys, station: NodeKeys): VerifiedMembership {
        val document = MembershipDocument.newBuilder().setGroupId(GROUP).setEpoch(1).setOwnerId(PHONE)
            .addMembers(member(PHONE, "PHONE", phone)).addMembers(member(STATION, "BEDROOM", station)).build()
        val bytes = ByteString.copyFrom((encodeMembershipDocument(document) as EncodeResult.Encoded).bytes)
        val signature = ByteString.copyFrom(phone.signer.sign(membershipSigningInput(bytes)))
        val message = Membership.newBuilder().setDocument(bytes).setSignature(signature).build()
        val trust = MembershipTrust(GROUP, PHONE, phone.signKey)
        return (VerifiedMembership.verify(message, trust, EcdsaP256Verifier) as MembershipResult.Verified).membership
    }

    @Test
    fun aFrameTravelsBetweenTwoStoredIdentities() {
        val phone = phoneStore.create()
        stationStore.create()
        // A new instance is what the next process start sees.
        val station = store("station").ready()
        val members = composition(phone, station)
        val payload = Payload.AlarmDelete(
            AlarmDelete.newBuilder().setAlarmId("30000000-0000-4000-8000-000000000001").setRevision(3).build(),
        )
        val header = EnvelopeHeader(GROUP, PHONE, STATION, "40000000-0000-4000-8000-000000000001", 1, NOW, NOW + 60_000)
        val sealed = FrameSealer(PHONE, phone.signer, WireCodec()).seal(header, payload, members) as SealResult.Sealed
        val opened = FrameOpener(STATION, station.hpke, WireCodec()).open(sealed.frame, members, NOW)
        assertEquals(payload, (opened as OpenResult.Accepted).message.payload)
    }

    @Test
    fun theIdentitySurvivesARestartAndIsReplacedOnlyOnRequest() {
        assertEquals(NodeKeysState.Missing, stationStore.load())
        val created = stationStore.create()
        val loaded = store("station").ready()
        assertEquals(created.signKey, loaded.signKey)
        assertEquals(created.tlsPublicKey, loaded.tlsPublicKey)
        assertEquals(created.hpke.publicKey, loaded.hpke.publicKey)

        assertTrue(runCatching { stationStore.create() }.exceptionOrNull() is IllegalStateException)
        assertEquals(created.signKey, stationStore.ready().signKey)
        stationStore.delete()
        val replaced = stationStore.create()
        assertNotEquals(created.signKey, replaced.signKey)
        assertNotEquals(created.hpke.publicKey, replaced.hpke.publicKey)
        stationStore.delete()
        assertEquals(NodeKeysState.Missing, stationStore.load())
    }

    @Test
    fun beforeTheFirstUnlockTheIdentityIsNeitherLostNorReplaced() {
        val created = stationStore.create()
        val locked = store("station", isUnlocked = false)
        assertEquals(NodeKeysState.Locked, locked.load())
        assertTrue(runCatching { locked.create() }.exceptionOrNull() is StorageException)
        assertTrue(runCatching { locked.delete() }.exceptionOrNull() is StorageException)
        assertEquals(created.signKey, stationStore.ready().signKey)
    }

    /** The only test here that also works before the first unlock. */
    @Test
    fun theDeviceStateIsAskedForReal() {
        val isUnlocked = context.getSystemService(UserManager::class.java).isUserUnlocked
        assertEquals(if (isUnlocked) NodeKeysState.Missing else NodeKeysState.Locked, NodeKeyStore(context).load())
    }

    @Test
    fun keysOfAnotherIdentityOrALostKeystoreAreNotAccepted() {
        stationStore.create()
        phoneStore.create()
        File(directory, "phone/hpke").copyTo(File(directory, "station/hpke"), overwrite = true)
        assertTrue(stationStore.load() is NodeKeysState.Unusable)
        assertTrue(runCatching { stationStore.create() }.exceptionOrNull() is IllegalStateException)

        stationStore.delete()
        stationStore.create()
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry("wakemesh.test.station.sign")
        assertTrue(stationStore.load() is NodeKeysState.Unusable)
    }

    private fun NodeKeys.signs(): Boolean {
        val message = byteArrayOf(1, 2, 3)
        return EcdsaP256Verifier.verify(signKey, message, ByteString.copyFrom(signer.sign(message)))
    }

    @Test
    fun theSigningKeyIsReplacedInSteps() {
        val created = phoneStore.create()
        val added = phoneStore.addSignKey(created.signKey)
        assertNotEquals(created.signKey, added.signKey)
        assertTrue(added.signs())

        // After a restart both are here until the old one is not needed any more.
        val both = store("phone").ready()
        assertEquals(created.tlsPublicKey, both.tlsPublicKey)
        assertEquals(created.hpke.publicKey, both.hpke.publicKey)
        listOf(created.signKey, added.signKey).forEach {
            val keys = checkNotNull(both.signingWith(it))
            assertEquals(it, keys.signKey)
            assertTrue(keys.signs())
        }

        phoneStore.keepSignKey(added.signKey)
        val renewed = store("phone").ready()
        assertEquals(added.signKey, renewed.signKey)
        assertEquals(created.hpke.publicKey, renewed.hpke.publicKey)
        assertNull(renewed.signingWith(created.signKey))

        // The previous version of the file opens without the old key too.
        assertTrue(File(directory, "phone/hpke").delete())
        assertEquals(created.hpke.publicKey, store("phone").ready().hpke.publicKey)

        // And once more, back into the first place.
        val third = phoneStore.addSignKey(added.signKey)
        phoneStore.keepSignKey(third.signKey)
        assertEquals(third.signKey, store("phone").ready().signKey)
        phoneStore.delete()
        assertEquals(NodeKeysState.Missing, phoneStore.load())
    }

    @Test
    fun anAttemptToReplaceTheSigningKeyMayBeRepeatedOrGivenUp() {
        val created = phoneStore.create()
        val first = phoneStore.addSignKey(created.signKey)
        val second = phoneStore.addSignKey(created.signKey)
        val keys = store("phone").ready()
        assertNull(keys.signingWith(first.signKey))
        assertTrue(checkNotNull(keys.signingWith(second.signKey)).signs())
        assertTrue(checkNotNull(keys.signingWith(created.signKey)).signs())

        assertTrue(runCatching { phoneStore.addSignKey(first.signKey) }.exceptionOrNull() is StorageException)
        assertTrue(runCatching { phoneStore.keepSignKey(first.signKey) }.exceptionOrNull() is StorageException)
        phoneStore.keepSignKey(created.signKey)
        assertEquals(created.signKey, store("phone").ready().signKey)
    }

    @Test
    fun keysOfAnotherIdentityAreNotAcceptedAfterAReplacementEither() {
        listOf(phoneStore, stationStore).forEach { it.addSignKey(it.create().signKey) }
        File(directory, "phone/hpke").copyTo(File(directory, "station/hpke"), overwrite = true)
        assertTrue(stationStore.load() is NodeKeysState.Unusable)
    }

    @Test
    fun privateKeysStayInTheKeystoreAndNeedNobody() {
        val keys = stationStore.create()
        assertNull(keys.tls.privateKey.encoded)
        val info = KeyFactory.getInstance("EC", "AndroidKeyStore").getKeySpec(keys.tls.privateKey, KeyInfo::class.java)
        assertFalse(info.isUserAuthenticationRequired)
        // Neither key is readable in the file.
        val header = 12
        val stored = File(directory, "station/hpke").readBytes().let { it.copyOfRange(header, it.size) }
        // The same reader understands a key that is not encrypted, so its refusal means something.
        val open = keys.hpke.wrapped(PlainWrapper, ByteArray(0))
        assertEquals(keys.hpke.publicKey, HpkeKeys.unwrap(open, PlainWrapper, ByteArray(0)).publicKey)
        assertThrowsSecurity { HpkeKeys.unwrap(stored, PlainWrapper, ByteArray(0)) }
    }

    @Test
    fun twoStoredIdentitiesConnectWithTls() {
        val phone = phoneStore.create()
        val station = stationStore.create()
        val executor = Executors.newSingleThreadExecutor()
        try {
            ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { listener ->
                fun plain() = Socket(listener.inetAddress, listener.localPort).apply { soTimeout = 5_000 }
                fun accept(trusted: ByteString) = executor.submit(
                    Callable {
                        val tls = PinnedTls(station.tls, PeerTrust { it == trusted })
                        tls.accept(listener.accept().apply { soTimeout = 5_000 }).run {
                            socket.use { it.outputStream.write(7) }
                            tlsKey
                        }
                    },
                )
                val client = PinnedTls(phone.tls, PeerTrust { it == station.tlsPublicKey })

                val served = accept(phone.tlsPublicKey)
                client.connect(plain()).socket.use {
                    assertEquals("TLSv1.3", it.session.protocol)
                    assertEquals(7, it.inputStream.read())
                }
                assertEquals(phone.tlsPublicKey, served.get(10, TimeUnit.SECONDS))

                val refused = accept(station.tlsPublicKey)
                val read = runCatching { client.connect(plain()).socket.use { it.inputStream.read() } }
                assertNotEquals(7, read.getOrNull())
                val failure = runCatching { refused.get(10, TimeUnit.SECONDS) }.exceptionOrNull()
                assertTrue("$failure", failure?.cause is IOException)

                val another = accept(phone.tlsPublicKey)
                val wrongStation = PinnedTls(phone.tls, PeerTrust { it == phone.tlsPublicKey })
                assertTrue(runCatching { wrongStation.connect(plain()) }.exceptionOrNull() is IOException)
                assertTrue(runCatching { another.get(10, TimeUnit.SECONDS) }.isFailure)
            }
        } finally {
            executor.shutdownNow()
        }
    }

    /** Android forbids any network work on the main thread, also a polite end of TLS. */
    @Test
    fun aScreenMayCancelThePairingOnTheMainThread() {
        val phone = phoneStore.create()
        val station = stationStore.create()
        fun NodeKeys.identity(id: String) = NodeIdentity(id, tlsPublicKey, signKey, hpke.publicKey)
        val pairing = StationPairing(station.identity(STATION), "tablet", hasCode = true, SystemClock::elapsedRealtime)
        val executor = Executors.newSingleThreadExecutor()
        try {
            ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { listener ->
                val ticket = pairing.ticket("127.0.0.1", listener.localPort, System.currentTimeMillis())
                val served = executor.submit(
                    Callable { pairing.serve(PinnedTls(station.tls, anyPeerWhilePairing).accept(listener.accept())) },
                )
                val client = PinnedTls(phone.tls, ticket.trust).connect(Socket(listener.inetAddress, listener.localPort))
                PhonePairing.start(client, phone.identity(PHONE), ticket).use { onPhone ->
                    onPhone.offer(GROUP, DeviceRole.BEDROOM, emptySet())
                    assertEquals(onPhone.check, served.get(10, TimeUnit.SECONDS).check)
                    var failure: Throwable? = null
                    InstrumentationRegistry.getInstrumentation().runOnMainSync {
                        failure = runCatching { pairing.cancel() }.exceptionOrNull()
                    }
                    assertNull("$failure", failure)
                    val seen = runCatching { onPhone.awaitAccepted() }.exceptionOrNull()
                    assertEquals(PairingFailure.CONNECTION, (seen as? PairingException)?.failure)
                }
            }
        } finally {
            executor.shutdownNow()
        }
    }

    /** Conscrypt signs the hash of the TLS handshake in this way. */
    @Test
    fun theTlsKeySignsAReadyHash() {
        val keys = stationStore.create()
        val hash = ByteArray(32) { it.toByte() }
        val signature = Signature.getInstance("NONEwithECDSA").run { initSign(keys.tls.privateKey); update(hash); sign() }
        val valid = Signature.getInstance("NONEwithECDSA").run {
            initVerify(keys.tls.certificate.publicKey)
            update(hash)
            verify(signature)
        }
        assertTrue(valid)
        assertArrayEquals(keys.tlsPublicKey.toByteArray(), keys.tls.certificate.publicKey.encoded)
    }

    private object PlainWrapper : dev.wakemesh.channel.KeyWrapper {
        override fun wrap(plaintext: ByteArray, associatedData: ByteArray) = plaintext
        override fun unwrap(wrapped: ByteArray, associatedData: ByteArray) = wrapped
    }

    private fun assertThrowsSecurity(block: () -> Unit) {
        assertTrue(runCatching(block).exceptionOrNull() is java.security.GeneralSecurityException)
    }
}
