package dev.wakemesh.runtime.cloud

import dev.wakemesh.domain.model.Input
import dev.wakemesh.domain.model.Phase
import dev.wakemesh.domain.model.ReconcileReason
import dev.wakemesh.domain.model.TimeSample
import dev.wakemesh.domain.publicapi.PublicAction
import dev.wakemesh.runtime.core.CloudUse
import dev.wakemesh.runtime.core.CoreDevice
import dev.wakemesh.runtime.core.DevicePair
import dev.wakemesh.runtime.core.GroupResult
import dev.wakemesh.runtime.core.Mailboxes
import dev.wakemesh.runtime.core.PlatformFacts
import dev.wakemesh.runtime.core.PrivateUi
import dev.wakemesh.runtime.core.removeStation
import dev.wakemesh.runtime.core.saved
import dev.wakemesh.runtime.receiver.WakeSource
import dev.wakemesh.runtime.security.OWN_UID
import dev.wakemesh.runtime.storage.StorageException
import java.io.File
import java.net.URI
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir

/** Two real nodes that can meet at the relay. Real encryption, signatures and storage formats; the network is simulated. */
@OptIn(ExperimentalCoroutinesApi::class)
private class CloudPair(val test: TestScope, directory: File) {
    val pair = DevicePair(test, directory)
    val relay = FakeRelay()
    val phone = pair.phone
    val station = pair.station
    val stores = mapOf(phone to MemoryCloudStore(), station to MemoryCloudStore())
    private val ways = mapOf(phone to MutableStateFlow<Any?>("wifi"), station to MutableStateFlow<Any?>("wifi"))

    /** For the connections to the relay only. The core has its own hook. */
    var isKeyStoreBroken = false
    private val works = HashMap<CoreDevice, Job>()

    /** Both are at home, and the cloud is on. */
    suspend fun start() {
        pair.start()
        listOf(phone, station).forEach(::connectToCloud)
        pair.connect()
        phone.core.useCloud(true)
        settle()
    }

    fun connectToCloud(device: CoreDevice) {
        works.remove(device)?.cancel()
        val transport = CloudTransport(
            server = CloudServer(URI("https://relay.invalid"), ENROLL_KEY.takeIf { device === phone }),
            network = ways.getValue(device),
            store = { stores.getValue(device) },
            keys = { if (isKeyStoreBroken) throw StorageException("key store") else device.keys },
            events = object : CloudEvents {
                override suspend fun onFrame(frame: ByteArray) = device.core.onMail(frame)

                override suspend fun onLoss() = device.core.onMailboxLoss()
            },
            now = { TimeSample(device.clock.utcMs, test.currentTime, "boot") },
            log = { device.logs += it },
            connect = relay::link,
        )
        device.mailboxes = transport
        works[device] = test.backgroundScope.launch { transport.run(device.core.group) }
    }

    /** The home network is over, the internet stays. */
    suspend fun leaveHome() {
        pair.loseLink()
        settle()
    }

    fun setWay(device: CoreDevice, way: Any?) {
        ways.getValue(device).value = way
        test.runCurrent()
    }

    /** Long enough for the pauses after a few failures. */
    fun settle(ms: Long = 2_000) {
        test.advanceTimeBy(ms)
        test.runCurrent()
    }

    suspend fun restart(device: CoreDevice) {
        works.remove(device)?.cancel()
        device.killProcess()
        device.mailboxes = Mailboxes.None
        device.startProcess()
        connectToCloud(device)
        device.core.refresh()
        settle()
    }

    suspend fun press(device: CoreDevice, action: PublicAction) {
        val token = checkNotNull(device.public.station.ringing).token
        device.hub.openPublic(OWN_UID) {}.act(OWN_UID, token, action)
        settle()
    }

    fun id(device: CoreDevice) = device.state.self.value

    suspend fun route() = composition().document.cloudRoute

    /** The one that the composition names. The key store may still have the previous one too. */
    suspend fun ownerKey() = composition().nextTrust.ownerSignKey

    private suspend fun composition() = checkNotNull(phone.memory.saved().group?.verified())

    fun assertSamePlans(count: Int) {
        assertEquals(count, station.state.alarms.size)
        assertEquals(phone.state.alarms.mapValues { it.value.spec?.copy(privateLabel = null) }, station.state.alarms.mapValues { it.value.spec })
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class CloudTransportTest {
    @TempDir
    lateinit var directory: File

    private fun inCloud(block: suspend TestScope.(CloudPair) -> Unit) = runTest { block(CloudPair(this, directory).also { it.start() }) }

    @Test
    fun `without the home network the plan, the ring and the Stop go through the relay`() = inCloud {
        assertEquals(1, it.relay.created)
        it.leaveHome()
        it.pair.saveForBoth()
        it.settle()
        it.assertSamePlans(1)
        assertTrue(it.phone.outbox.rows.isEmpty(), "the station has answered")

        it.pair.advanceBothTo("2027-01-04T07:00")
        assertTrue(it.phone.playing.isNotEmpty() && it.station.playing.isNotEmpty())
        it.press(it.station, PublicAction.STOP)
        assertTrue(it.phone.playing.isEmpty() && it.station.playing.isEmpty())
        assertEquals(Phase.DISMISSED, it.phone.phase(it.pair.ring()))
    }

    @Test
    fun `at home nothing goes through the relay`() = inCloud {
        val before = it.relay.sent
        it.pair.saveForBoth()
        it.settle()
        it.assertSamePlans(1)
        assertEquals(before, it.relay.sent)
    }

    @Test
    fun `a plan waits in the mailbox for a station that is away`() = inCloud {
        it.leaveHome()
        it.setWay(it.station, null)
        it.pair.saveForBoth()
        it.settle()
        assertEquals(0, it.station.state.alarms.size)
        assertTrue(it.relay.box(it.id(it.station)).mails.isNotEmpty())
        it.setWay(it.station, "mobile")
        it.settle()
        it.assertSamePlans(1)
    }

    @Test
    fun `a plan that the relay did not get before the end of the process is sent again`() = inCloud {
        it.leaveHome()
        it.relay.unreachable += it.id(it.phone)
        it.pair.saveForBoth()
        it.settle()
        assertEquals(0, it.station.state.alarms.size)
        it.relay.unreachable.clear()
        it.restart(it.phone)
        it.assertSamePlans(1)
        assertEquals(1, it.relay.created, "the phone remembers the group at the relay")
    }

    @Test
    fun `a frame is sent once more with the same key when the answer was lost`() = inCloud {
        it.leaveHome()
        it.setWay(it.station, null)
        val before = it.relay.sent
        it.relay.losesAnswer = true
        it.pair.saveForBoth()
        it.settle(5_000)
        assertEquals(false, it.relay.losesAnswer)
        val attempts = it.relay.attempts.drop(before)
        assertEquals(attempts.size - 1, attempts.toSet().size)
        assertEquals(attempts.toSet().size, it.relay.sent - before)
        it.setWay(it.station, "wifi")
        it.settle()
        it.assertSamePlans(1)
    }

    @Test
    fun `what a full disk did not take comes again`() = inCloud {
        it.leaveHome()
        it.station.diskFull = true
        val position = it.stores.getValue(it.station).record
        it.pair.saveForBoth()
        it.settle()
        assertEquals(position, it.stores.getValue(it.station).record)
        it.station.diskFull = false
        it.settle(60_000)
        it.assertSamePlans(1)
    }

    @Test
    fun `a Stop behind a plan silences the ring although the disk is full`() = inCloud {
        it.pair.saveForBoth()
        it.leaveHome()
        it.pair.advanceBothTo("2027-01-04T07:00")
        it.setWay(it.station, null)
        it.station.diskFull = true
        it.pair.saveForBoth()
        it.press(it.phone, PublicAction.STOP)
        assertTrue(it.station.playing.isNotEmpty())
        it.setWay(it.station, "mobile")
        it.settle()
        assertTrue(it.station.playing.isEmpty())
    }

    @Test
    fun `a later Stop silences the ring soon, also after a long time with a full disk`() = inCloud {
        it.pair.saveForBoth()
        it.leaveHome()
        it.pair.advanceBothTo("2027-01-04T07:00")
        it.station.diskFull = true
        it.pair.saveForBoth()
        it.settle(1_800_000)
        assertTrue(it.station.playing.isNotEmpty())
        it.press(it.phone, PublicAction.STOP)
        it.settle(30_000)
        assertTrue(it.station.playing.isEmpty())
    }

    @Test
    fun `the queue is looked at often also when only its position cannot be saved`() = inCloud {
        it.pair.saveForBoth()
        it.leaveHome()
        it.pair.advanceBothTo("2027-01-04T07:00")
        it.station.diskFull = true
        it.stores.getValue(it.station).isBroken = true
        it.relay.put(it.id(it.station), byteArrayOf(1, 2, 3))
        it.settle(1_800_000)
        it.press(it.phone, PublicAction.STOP)
        it.settle(30_000)
        assertTrue(it.station.playing.isEmpty())
    }

    @Test
    fun `a signature that is always refused is tried less and less often`() = inCloud {
        it.leaveHome()
        it.relay.unreachable += it.id(it.phone)
        it.phone.core.replaceSignKey()
        it.phone.signKeys.refusesToSign = true
        it.restart(it.phone)
        it.phone.logs.clear()
        it.settle(3_600_000)
        assertTrue(it.phone.logs.count { line -> line.startsWith("Not sent") } in 1..12)
    }

    @Test
    fun `the relay is used soon after the key store answers again`() = inCloud {
        it.leaveHome()
        it.isKeyStoreBroken = true
        it.setWay(it.phone, null)
        it.setWay(it.phone, "mobile")
        it.pair.saveForBoth()
        it.settle(1_800_000)
        assertEquals(0, it.station.state.alarms.size)
        it.isKeyStoreBroken = false
        it.settle(30_000)
        it.assertSamePlans(1)
    }

    @Test
    fun `a key change that could not be signed is sent later`() = inCloud {
        it.leaveHome()
        it.relay.unreachable += it.id(it.phone)
        it.phone.core.replaceSignKey()
        it.phone.signKeys.refusesToSign = true
        it.restart(it.phone)
        it.phone.signKeys.refusesToSign = false
        it.relay.unreachable.clear()
        it.settle(100_000)
        assertEquals(it.phone.state.household.membershipEpoch, it.station.state.household.membershipEpoch)
    }

    @Test
    fun `a message waits until the key store answers`() = inCloud {
        it.leaveHome()
        it.station.onKeys = { throw StorageException("key store") }
        it.restart(it.station)
        val position = it.stores.getValue(it.station).record
        it.pair.saveForBoth()
        it.settle()
        assertEquals(position, it.stores.getValue(it.station).record)
        it.station.onKeys = {}
        it.settle(60_000)
        it.assertSamePlans(1)
    }

    @Test
    fun `a saved message goes out when the key store answers after the start`() = inCloud {
        it.leaveHome()
        it.relay.unreachable += it.id(it.phone)
        it.pair.saveForBoth()
        it.settle()
        it.relay.unreachable.clear()
        it.phone.onKeys = { throw StorageException("key store") }
        it.restart(it.phone)
        it.settle(70_000)
        assertEquals(0, it.station.state.alarms.size)
        it.phone.onKeys = {}
        it.settle(32_000)
        it.assertSamePlans(1)
    }

    @Test
    fun `after a message that cannot be handled both compare everything`() = inCloud {
        it.leaveHome()
        it.station.onKeys = { throw StorageException("key store") }
        it.restart(it.station)
        it.station.onKeys = {
            it.station.onKeys = {}
            error("unexpected")
        }
        it.pair.saveForBoth()
        it.settle(5_000)
        assertTrue("Cannot handle mail: IllegalStateException" in it.station.logs)
        it.assertSamePlans(1)
    }

    @Test
    fun `a connection that was steady is opened again soon, however often it has ended`() = inCloud {
        it.leaveHome()
        repeat(12) { _ ->
            it.settle(400_000)
            it.relay.breakConnections()
        }
        it.settle()
        it.pair.saveForBoth()
        it.settle(100)
        it.assertSamePlans(1)
    }

    @Test
    fun `a new message ends the pause after failures`() = inCloud {
        it.leaveHome()
        it.relay.unreachable += it.id(it.phone)
        it.pair.saveForBoth()
        it.settle(3_600_000)
        it.relay.unreachable.clear()
        assertEquals(0, it.station.state.alarms.size)
        it.pair.saveForBoth()
        it.settle()
        it.assertSamePlans(2)
    }

    @Test
    fun `bytes that are no frame do not block the mailbox`() = inCloud {
        it.leaveHome()
        it.relay.put(it.id(it.station), byteArrayOf(1, 2, 3))
        it.pair.saveForBoth()
        it.settle()
        it.assertSamePlans(1)
    }

    @Test
    fun `after a loss both compare everything`() = inCloud {
        it.leaveHome()
        it.setWay(it.station, null)
        it.pair.saveForBoth()
        it.settle()
        it.relay.lose(it.id(it.station))
        it.setWay(it.station, "wifi")
        it.settle(5_000)
        it.assertSamePlans(1)
    }

    @Test
    fun `the phone learns through the relay that the station may not ring, also after a loss`() = inCloud {
        it.pair.saveForBoth()
        it.leaveHome()
        it.station.facts = PlatformFacts(audible = false)
        it.station.core.refreshIfOpen()
        it.settle()
        assertEquals(setOf(it.id(it.station)), it.phone.notReady.rows)

        it.setWay(it.phone, null)
        it.station.facts = PlatformFacts()
        it.station.core.refreshIfOpen()
        it.settle()
        it.relay.lose(it.id(it.phone))
        it.setWay(it.phone, "wifi")
        it.settle(5_000)
        assertEquals(emptySet<String>(), it.phone.notReady.rows)
    }

    @Test
    fun `a station that is away learns the new key of the owner through the relay`() = inCloud {
        it.leaveHome()
        it.setWay(it.station, null)
        it.phone.core.replaceSignKey()
        it.pair.saveForBoth()
        it.settle()
        it.setWay(it.station, "mobile")
        it.settle(5_000)
        assertEquals(it.phone.state.household.membershipEpoch, it.station.state.household.membershipEpoch)
        assertTrue(it.phone.memory.saved().keyChanges.isEmpty())
        it.assertSamePlans(1)
    }

    @Test
    fun `the relay learns a new key of the owner from the old one, and only then the old one goes`() = inCloud {
        it.relay.unreachable += it.id(it.phone)
        it.phone.core.replaceSignKey()
        it.settle()
        assertEquals(2, it.phone.signKeys.count)
        assertThrows<IllegalArgumentException> { it.phone.core.replaceSignKey() }

        it.relay.unreachable.clear()
        it.settle(400_000)
        assertEquals(1, it.relay.replaced)
        assertEquals(it.ownerKey(), it.relay.group.members[it.id(it.phone)])
        it.phone.core.submit(Input.Reconcile(ReconcileReason.PERIODIC), WakeSource.SYSTEM)
        assertEquals(1, it.phone.signKeys.count)

        it.leaveHome()
        it.pair.saveForBoth()
        it.settle()
        it.assertSamePlans(1)
    }

    @Test
    fun `the change of the key is finished also when the answer of the relay was lost`() = inCloud {
        it.relay.losesAnswer = true
        it.phone.core.replaceSignKey()
        it.settle(60_000)
        val record = checkNotNull(it.stores.getValue(it.phone).record)
        assertEquals(it.ownerKey(), record.ownerKey)
        assertEquals(it.phone.state.household.membershipEpoch, record.rosterEpoch)
    }

    @Test
    fun `a group that the relay has forgotten is started again`() = inCloud {
        it.leaveHome()
        it.relay.groups.clear()
        it.relay.wake()
        it.settle(100_000)
        assertEquals(2, it.relay.created)
        it.pair.saveForBoth()
        it.settle(100_000)
        it.assertSamePlans(1)
    }

    @Test
    fun `nothing goes to the mailbox of a removed station`() = inCloud {
        it.leaveHome()
        it.pair.removeStation()
        it.settle()
        val before = it.relay.sent
        it.pair.advanceBothTo("2027-01-04T08:00")
        it.settle(100_000)
        assertEquals(before, it.relay.sent)
    }

    @Test
    fun `without the cloud nothing goes there, and a new start has a new address`() = inCloud {
        val route = it.route()
        it.phone.core.useCloud(false)
        it.settle()
        assertEquals("", it.route())
        val before = it.relay.sent
        it.leaveHome()
        it.pair.saveForBoth()
        it.settle()
        assertEquals(before, it.relay.sent)
        assertEquals(0, it.station.state.alarms.size)

        it.phone.core.useCloud(true)
        it.settle()
        assertNotEquals(route, it.route())
        assertEquals(2, it.relay.created)
    }

    @Test
    fun `the group at the relay is deleted when the cloud is turned off`() = inCloud {
        it.phone.core.useCloud(false)
        it.settle()
        assertTrue(it.relay.groups.isEmpty())
        assertNull(it.stores.getValue(it.phone).record?.ownerKey)
        it.settle(3_600_000)
        assertEquals(listOf(1, 1), listOf(it.relay.created, it.relay.deleted))
    }

    @Test
    fun `the group is deleted later when there is no way to the relay, also after a restart`() = inCloud {
        it.setWay(it.phone, null)
        it.phone.core.useCloud(false)
        it.restart(it.phone)
        assertEquals(1, it.relay.groups.size)
        it.setWay(it.phone, "wifi")
        it.settle()
        assertTrue(it.relay.groups.isEmpty())
    }

    @Test
    fun `the deletion is over also when its answer was lost`() = inCloud {
        it.relay.losesAnswer = true
        it.phone.core.useCloud(false)
        it.settle(10_000)
        assertEquals(1, it.relay.deleted)
        assertNull(it.stores.getValue(it.phone).record?.ownerKey)
    }

    @Test
    fun `turned off and on without a way, only the new group stays at the relay`() = inCloud {
        it.setWay(it.phone, null)
        it.phone.core.useCloud(false)
        it.phone.core.useCloud(true)
        it.setWay(it.phone, "wifi")
        it.settle()
        assertEquals(setOf(it.route()), it.relay.groups.keys)
    }

    @Test
    fun `a group whose start was not confirmed is deleted, too`() = inCloud {
        it.phone.core.useCloud(false)
        it.settle()
        it.relay.losesAnswer = true
        it.phone.core.useCloud(true)
        // Before the next attempt.
        it.settle(100)
        assertEquals(1, it.relay.groups.size)
        it.phone.core.useCloud(false)
        it.settle()
        assertTrue(it.relay.groups.isEmpty())
    }

    @Test
    fun `the key that the relay knows stays until the group is deleted`() = inCloud {
        it.relay.unreachable += it.id(it.phone)
        it.phone.core.replaceSignKey()
        it.phone.core.useCloud(false)
        it.settle()
        it.phone.core.submit(Input.Reconcile(ReconcileReason.PERIODIC), WakeSource.SYSTEM)
        assertEquals(2, it.phone.signKeys.count)

        it.relay.unreachable.clear()
        it.settle(400_000)
        assertTrue(it.relay.groups.isEmpty())
        it.phone.core.submit(Input.Reconcile(ReconcileReason.PERIODIC), WakeSource.SYSTEM)
        assertEquals(1, it.phone.signKeys.count)
    }

    @Test
    fun `a relay that refuses the deletion is asked again, but does not hold up a new group`() = inCloud {
        val route = it.route()
        val group = it.relay.group
        // As if the relay knew another owner.
        it.relay.groups[route] = FakeRelay.Group(group.epoch, it.id(it.station), group.members, group.boxes)
        it.phone.core.useCloud(false)
        it.settle(100_000)
        assertEquals(route, it.stores.getValue(it.phone).record?.route)
        it.phone.core.useCloud(true)
        it.settle()
        assertTrue(it.route() in it.relay.groups)
    }

    @Test
    fun `a group whose key is gone does not block the next keys`() = inCloud {
        it.setWay(it.phone, null)
        // A build without a relay keeps no key for it.
        it.phone.mailboxes = Mailboxes.None
        it.phone.core.useCloud(false)
        it.phone.core.replaceSignKey()
        it.settle()
        assertEquals(1, it.phone.signKeys.count)

        it.connectToCloud(it.phone)
        it.setWay(it.phone, "wifi")
        it.settle()
        assertNull(it.stores.getValue(it.phone).record?.ownerKey)
        it.phone.core.replaceSignKey()
    }

    @Test
    fun `no key goes before the disk has told which one the relay knows`() = inCloud {
        it.relay.unreachable += it.id(it.phone)
        it.phone.core.replaceSignKey()
        it.phone.core.useCloud(false)
        it.settle()
        it.stores.getValue(it.phone).isBroken = true
        it.restart(it.phone)
        it.phone.core.submit(Input.Reconcile(ReconcileReason.PERIODIC), WakeSource.SYSTEM)
        assertEquals(2, it.phone.signKeys.count)
    }

    @Test
    fun `the key is not replaced until the relay has confirmed the new group`() = inCloud {
        it.phone.core.useCloud(false)
        it.settle()
        it.relay.unreachable += it.id(it.phone)
        it.phone.core.useCloud(true)
        it.settle()
        assertThrows<IllegalArgumentException> { it.phone.core.replaceSignKey() }
    }

    @Test
    fun `the group is deleted also when the answer about the new key was lost`() = inCloud {
        it.relay.losesAnswer = true
        it.phone.core.replaceSignKey()
        it.settle(100)
        assertEquals(1, it.relay.replaced)
        it.phone.core.useCloud(false)
        it.settle()
        assertTrue(it.relay.groups.isEmpty())
    }

    @Test
    fun `a group that was started with the last key learns the new one`() = inCloud {
        it.phone.core.useCloud(false)
        it.settle()
        it.leaveHome()
        it.relay.losesAnswer = true
        it.phone.core.useCloud(true)
        it.settle(100)
        it.setWay(it.phone, null)
        it.phone.mailboxes = Mailboxes.None
        it.phone.core.replaceSignKey()

        it.connectToCloud(it.phone)
        it.setWay(it.phone, "wifi")
        it.settle()
        assertEquals(it.ownerKey(), it.relay.group.members[it.id(it.phone)])
    }

    @Test
    fun `the key can be replaced without the cloud and without a way to the internet`() = runTest {
        val cloud = CloudPair(this, directory)
        cloud.setWay(cloud.phone, null)
        cloud.pair.start()
        cloud.connectToCloud(cloud.phone)
        cloud.pair.connect()
        cloud.settle()
        val before = cloud.ownerKey()
        cloud.phone.core.replaceSignKey()
        assertNotEquals(before, cloud.ownerKey())
    }

    @Test
    fun `the cloud needs a fresh confirmation on the phone, and both screens show it`() = inCloud {
        val viewer = PrivateUi(it.phone)
        assertEquals(GroupResult.REFUSED, viewer.useCloud(false))
        val station = PrivateUi(it.station, manages = true)
        assertEquals(GroupResult.FAILED, station.useCloud(false))
        val owner = PrivateUi(it.phone, manages = true)
        it.settle()
        assertEquals(listOf(CloudUse.ON, CloudUse.ON), listOf(owner.views.last().cloud, station.views.last().cloud))

        assertEquals(GroupResult.DONE, owner.useCloud(false))
        assertEquals(GroupResult.FAILED, owner.useCloud(false))
        it.settle()
        assertEquals(listOf(CloudUse.OFF, CloudUse.OFF), listOf(owner.views.last().cloud, station.views.last().cloud))
    }

    @Test
    fun `a build without a relay can only turn it off`() = inCloud {
        it.phone.mailboxes = Mailboxes.None
        it.phone.core.refresh()
        assertEquals(CloudUse.ON, it.phone.core.view.value?.cloud)
        it.phone.core.useCloud(false)
        assertEquals("", it.route())
        assertEquals(CloudUse.UNAVAILABLE, it.phone.core.view.value?.cloud)
        assertThrows<IllegalArgumentException> { it.phone.core.useCloud(true) }
    }

    @Test
    fun `only the owner can turn it on, and only when there is a relay`() = runTest {
        val cloud = CloudPair(this, directory)
        cloud.pair.start()
        assertThrows<IllegalArgumentException> { cloud.phone.core.useCloud(true) }
        cloud.connectToCloud(cloud.station)
        assertThrows<IllegalArgumentException> { cloud.station.core.useCloud(true) }
        assertNull(cloud.stores.getValue(cloud.phone).record)
    }

    @Test
    fun `the last contact is the time of the message, not of its arrival`() = inCloud {
        it.leaveHome()
        it.pair.saveForBoth()
        it.settle()
        it.setWay(it.phone, null)
        it.pair.advanceBothTo("2027-01-04T07:00")
        it.press(it.station, PublicAction.STOP)
        it.phone.advanceTo("2027-01-04T07:05")
        it.setWay(it.phone, "wifi")
        it.settle()
        val contact = checkNotNull(it.phone.core.view.value).peers.getValue(it.id(it.station))
        assertEquals(it.station.clock.utcMs, contact.lastUtcMs)
    }
}
