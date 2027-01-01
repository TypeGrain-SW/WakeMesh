package dev.wakemesh.runtime.lan

import android.Manifest
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.wakemesh.channel.pairing.GroupOwner
import dev.wakemesh.channel.pairing.NodeIdentity
import dev.wakemesh.domain.model.DeviceId
import dev.wakemesh.protocol.DeviceRole
import dev.wakemesh.protocol.VerifiedMembership
import dev.wakemesh.runtime.core.NodeGroup
import dev.wakemesh.runtime.pairing.mayUseLocalNetwork
import dev.wakemesh.runtime.security.NodeKeyStore
import dev.wakemesh.runtime.storage.GroupRecord
import java.io.File
import java.net.InetAddress
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNotNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Two nodes on one device with Keystore keys and the discovery of the system. The connection stays inside the
 * device, so this does not prove the way between two devices.
 */
@RunWith(AndroidJUnit4::class)
class AndroidLanTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private inner class Node(name: String) : LanEvents {
        val store = NodeKeyStore(File(context.noBackupFilesDir, "lan-test-$name"), "wakemesh.test.lan.$name") { true }
        val keys = store.run { delete(); create() }
        val id = UUID.randomUUID().toString()
        val identity = NodeIdentity(id, keys.tlsPublicKey, keys.signKey, keys.hpke.publicKey)
        val group = MutableStateFlow<NodeGroup?>(null)
        val frames = CopyOnWriteArrayList<ByteArray>()
        val transport = LanTransport(AndroidLanSystem(context) {}, { keys }, this, NoAddresses)

        override suspend fun onLinkUp(peer: DeviceId) = Unit

        override suspend fun onLinkDown(peer: DeviceId) = Unit

        override suspend fun onFrame(peer: DeviceId, frame: ByteArray) {
            frames += frame
        }

        fun join(composition: VerifiedMembership) {
            group.value = NodeGroup(id, composition.document.epoch, GroupRecord.of(composition, composition.nextTrust))
        }

        infix fun isConnectedTo(other: Node) = transport.isConnected(DeviceId(other.id))
    }

    /** This test is about the discovery. */
    private object NoAddresses : PeerAddresses {
        override fun find(name: String): InetAddress? = null

        override fun save(name: String, address: InetAddress) = Unit

        override fun keepOnly(names: Set<String>) = Unit
    }

    private lateinit var phone: Node
    private lateinit var station: Node
    private lateinit var other: Node

    @Before
    fun open(): Unit = runBlocking {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN) {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.ACCESS_LOCAL_NETWORK)
        }
        assertTrue(context.mayUseLocalNetwork)
        phone = Node("phone")
        station = Node("station")
        other = Node("other")
        // A device without Wi-Fi and Ethernet cannot run these tests.
        assumeNotNull(withTimeoutOrNull(5_000) { AndroidLanSystem(context) {}.network.filterNotNull().firstOrNull() })
        listOf(phone, station).forEach { scope.launch { it.transport.run(it.group) } }
    }

    @After
    fun clean() {
        scope.cancel()
        listOf(phone, station, other).forEach { it.store.delete() }
    }

    private fun await(what: String, timeoutMs: Long, condition: () -> Boolean): Long {
        val start = System.nanoTime()
        while (!condition()) {
            assertTrue("no $what in $timeoutMs ms", System.nanoTime() - start < timeoutMs * 1_000_000)
            Thread.sleep(10)
        }
        return (System.nanoTime() - start) / 1_000_000
    }

    /** Threads inside a connection, on both sides and for either direction. */
    private fun openLinks() = Thread.getAllStackTraces().values.count { stack ->
        stack.any { it.className.endsWith(".PeerLink") && it.methodName in setOf("read", "write") }
    }

    @Test
    fun membersFindEachOtherAndARemovedOneIsCutOff() {
        val owner = GroupOwner(phone.identity, phone.keys.signer)
        val group = UUID.randomUUID().toString()
        val pair = owner.found(group, 2, station.identity.asMember(DeviceRole.BEDROOM))
        phone.join(pair)
        station.join(pair)
        await("connection", 30_000) { phone isConnectedTo station && station isConnectedTo phone }
        await("frame", 5_000) {
            // Again, as the delivery does: a frame is lost when the connections of both sides cross.
            phone.transport.send(DeviceId(station.id), byteArrayOf(1, 2))
            Thread.sleep(100)
            station.frames.isNotEmpty()
        }
        assertEquals(listOf<Byte>(1, 2), station.frames.first().toList())

        // The check below sees the readers and the writers.
        assertTrue(openLinks() > 0)
        // Another station takes the place. The phone must not wait for the silence limit of 45 s.
        phone.join(owner.found(group, 3, other.identity.asMember(DeviceRole.BEDROOM)))
        await("end at the phone", 2_000) { !(phone isConnectedTo station) }
        await("end at the station", 5_000) { !(station isConnectedTo phone) }
        // Closing the socket has ended the blocked read of TLS too. Only the attempts to connect go on.
        await("end of the threads", 10_000) { openLinks() == 0 }
    }
}
