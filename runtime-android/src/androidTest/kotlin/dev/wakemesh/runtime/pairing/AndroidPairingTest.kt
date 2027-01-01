package dev.wakemesh.runtime.pairing

import android.Manifest
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.wakemesh.protocol.DeviceRole
import dev.wakemesh.runtime.core.NodeGroup
import dev.wakemesh.runtime.lan.StoredPeerAddresses
import dev.wakemesh.runtime.security.NodeKeyStore
import dev.wakemesh.runtime.storage.GroupRecord
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNotNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Two nodes on one device with their own Keystore keys. The connection goes to the address of the device in the
 * local network, but the system keeps it inside: this does not prove the way between two devices.
 */
@RunWith(AndroidJUnit4::class)
class AndroidPairingTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private inner class Node(name: String) {
        val keys = NodeKeyStore(File(context.noBackupFilesDir, "pairing-test-$name"), "wakemesh.test.pairing.$name") { true }

        @Volatile
        var node = NodeGroup(UUID.randomUUID().toString(), 1, null)
        val host = AndroidPairingHost(
            context = context,
            readGroup = { node },
            writeGroup = { membership, trust ->
                node = NodeGroup(node.deviceId, membership.document.epoch, GroupRecord.of(membership, trust))
            },
            addresses = StoredPeerAddresses(context),
            openKeys = { keys },
        )
        val manager = PairingManager(host, scope)

        suspend inline fun <reified S : PairingState> await(): S =
            withTimeout(20_000) { manager.state.first { it is S || it is PairingState.Failed } } as? S
                ?: throw AssertionError("${manager.state.value}")
    }

    private val station = Node("station")
    private val phone = Node("phone")

    @Before
    fun allow() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN) {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.ACCESS_LOCAL_NETWORK)
        }
        // A device without Wi-Fi and Ethernet cannot run these tests.
        assumeNotNull(station.host.localAddress())
    }

    @After
    fun clean() {
        listOf(station, phone).forEach {
            it.manager.cancel()
            it.keys.delete()
        }
        scope.cancel()
    }

    /** Buttons are pressed on the main thread, where network work would throw. */
    private suspend fun press(action: () -> Unit) = withContext(Dispatchers.Main) { action() }

    private suspend fun compare() {
        press { station.manager.invite(withCode = true) }
        val invitation = station.await<PairingState.Inviting>()
        press { phone.manager.join(checkNotNull(invitation.code), DeviceRole.BEDROOM, emptySet()) }
        assertEquals(phone.await<PairingState.Comparing>().check, station.await<PairingState.Comparing>().check)
    }

    @Test
    fun twoNodesPairWithKeystoreKeys() = runBlocking {
        assertTrue(station.host.mayUseNetwork)
        compare()
        press { station.manager.confirm() }
        press { phone.manager.confirm() }
        phone.await<PairingState.Done>()
        station.await<PairingState.Done>()
        assertNotNull(phone.node.group)
        assertEquals(phone.node.group?.verified()?.document, station.node.group?.verified()?.document)
        assertEquals(2, station.node.epoch)
    }

    @Test
    fun noAndLeavingWorkOnTheMainThread() = runBlocking {
        compare()
        press { station.manager.decline() }
        assertEquals(PairingProblem.DECLINED, withTimeout(20_000) { phone.manager.state.first { it is PairingState.Failed } as PairingState.Failed }.problem)
        compare()
        press { phone.manager.confirm() }
        press { phone.manager.cancel() }
        press { station.manager.cancel() }
        assertEquals(PairingState.Idle, station.manager.state.value)
        assertNull(phone.node.group)
        assertNull(station.node.group)
    }
}
