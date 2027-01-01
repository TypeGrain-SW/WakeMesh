package dev.wakemesh.runtime.core

import dev.wakemesh.channel.pairing.GroupOwner
import dev.wakemesh.domain.model.DeviceId
import dev.wakemesh.domain.model.Phase
import dev.wakemesh.domain.publicapi.PublicAction
import dev.wakemesh.domain.publicapi.PublicActionResult
import dev.wakemesh.protocol.DeviceRole
import dev.wakemesh.protocol.MemberRight
import dev.wakemesh.runtime.security.OWN_UID
import java.io.File
import java.time.LocalDateTime
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * Phone, bedroom and office with real storage formats, encryption and signatures (RFC 4). Only the network is simulated:
 * it loses whole connections, but never a single frame, so this says nothing about retries.
 */
@OptIn(ExperimentalCoroutinesApi::class)
private class Home(val test: TestScope, private val directory: File) {
    private fun device(name: String, prefix: String) = CoreDevice(test, File(directory, name).apply { mkdirs() }, idPrefix = prefix)

    val phone = device("phone", "a0000000")
    val bedroom = device("bedroom", "b0000000")
    val office = device("office", "c0000000")
    val all = listOf(phone, bedroom, office)

    /** How many times each frame arrives: two channels can deliver the same one. */
    var copies = 1

    /** Devices that reach the others now. */
    private val online = mutableSetOf<CoreDevice>()
    private var now = LocalDateTime.parse("2027-01-04T06:00")

    suspend fun start() {
        all.forEach { it.core.refresh() }
        all.forEach { it.transport = wire(it) }
        val owner = GroupOwner(phone.identityOf(), phone.keys.signer)
        val rights = setOf(MemberRight.CONTROL_ACTIVE)
        val first = owner.found(PAIR_GROUP, 2, bedroom.identityOf().asMember(DeviceRole.BEDROOM, rights))
        val composition = owner.add(first, office.identityOf().asMember(DeviceRole.OFFICE, rights), mayReplace = false)
        all.forEach { it.core.changeGroup(composition, composition.nextTrust) }
        all.forEach { connect(it) }
    }

    private fun wire(from: CoreDevice) = object : PeerTransport {
        private fun find(peer: DeviceId) = online.find { it !== from && from in online && it.state.self == peer }

        override fun isConnected(peer: DeviceId) = find(peer) != null

        override fun send(peer: DeviceId, frame: ByteArray) {
            test.backgroundScope.launch {
                repeat(copies) { find(peer)?.core?.onFrame(from.state.self, frame) }
            }
        }
    }

    suspend fun connect(device: CoreDevice) {
        val others = online - device
        online += device
        others.forEach {
            it.core.onLinkUp(device.state.self)
            device.core.onLinkUp(it.state.self)
        }
        test.runCurrent()
    }

    suspend fun disconnect(device: CoreDevice) {
        online -= device
        (all - device).forEach {
            it.core.onLinkDown(device.state.self)
            device.core.onLinkDown(it.state.self)
        }
    }

    suspend fun save(phoneSec: Int = 0, bedroomSec: Int = 0, officeSec: Int) {
        val offsets = all.map { it.state.self.value }.zip(listOf(phoneSec, bedroomSec, officeSec)).toMap()
        assertEquals(EditResult.SAVED, phone.save(daily(phone).copy(offsetsSec = offsets)))
        test.runCurrent()
    }

    /** Time passes everywhere at once: a minute at a time, so that the messages arrive between the rings. */
    suspend fun advanceTo(time: String) {
        val end = LocalDateTime.parse(time)
        while (now < end) {
            now = now.plusMinutes(1)
            all.forEach { it.advanceTo(now.toString()) }
            test.runCurrent()
        }
    }

    suspend fun press(device: CoreDevice, action: PublicAction): PublicActionResult {
        val token = checkNotNull(device.public.station.ringing).token
        return device.hub.openPublic(OWN_UID) {}.act(OWN_UID, token, action).also { test.runCurrent() }
    }

    fun ringing() = all.filter { it.playing.isNotEmpty() }

    fun phases() = all.map { it.phase(phone.occurrence("2027-01-04")) }
}

@OptIn(ExperimentalCoroutinesApi::class)
class ThreeDevicesTest {
    @TempDir
    lateinit var directory: File

    private fun atHome(block: suspend TestScope.(Home) -> Unit) = runTest { block(Home(this, directory).also { it.start() }) }

    @Test
    fun `mirror rings everywhere, and a Stop on one station ends it on all`() = atHome {
        it.save(officeSec = 0)
        it.advanceTo("2027-01-04T07:00")
        assertEquals(it.all, it.ringing())

        it.press(it.office, PublicAction.STOP)
        assertEquals(emptyList<CoreDevice>(), it.ringing())
        assertEquals(List(3) { Phase.DISMISSED }, it.phases())
        assertTrue(it.all.none { device -> device.public.otherStationMayRing })

        it.advanceTo("2027-01-05T07:00")
        assertEquals(it.all, it.ringing(), "a Stop is for one date")
    }

    @Test
    fun `a Stop before the backup time keeps the backup silent, also without the phone`() = atHome {
        it.save(officeSec = 300)
        it.disconnect(it.phone)
        it.advanceTo("2027-01-04T07:00")
        assertEquals(listOf(it.phone, it.bedroom), it.ringing())

        assertEquals(PublicActionResult.APPLIED_PARTIAL_DELIVERY, it.press(it.bedroom, PublicAction.STOP))
        it.advanceTo("2027-01-04T07:06")
        assertTrue(it.office.soundSources.isEmpty(), "the backup has not rung even for a moment")
        assertEquals(listOf(it.phone), it.ringing(), "the phone has not heard about the Stop")
        assertTrue(it.bedroom.public.otherStationMayRing)

        it.connect(it.phone)
        assertEquals(emptyList<CoreDevice>(), it.ringing())
        assertFalse(it.bedroom.public.otherStationMayRing)
    }

    @Test
    fun `the next day rings at its time when the phone stays away after a Stop`() = atHome {
        it.save(officeSec = 300)
        it.disconnect(it.phone)
        it.advanceTo("2027-01-04T07:00")
        it.press(it.bedroom, PublicAction.STOP)

        it.advanceTo("2027-01-05T07:04")
        assertTrue(it.office.soundSources.isEmpty())
        assertTrue(it.bedroom in it.ringing())
        it.advanceTo("2027-01-05T07:05")
        assertTrue(it.office in it.ringing())
    }

    @Test
    fun `a backup joins the ring that nobody stops`() = atHome {
        it.save(officeSec = 300)
        it.advanceTo("2027-01-04T07:04")
        assertEquals(listOf(it.phone, it.bedroom), it.ringing())
        it.advanceTo("2027-01-04T07:05")
        assertEquals(it.all, it.ringing())
    }

    /** T04: the risk of an extra ring is shown, and the result is the same everywhere when the link is back. */
    @Test
    fun `a backup without a link rings after a Stop, and the link silences it`() = atHome {
        it.save(officeSec = 300)
        it.disconnect(it.office)
        it.advanceTo("2027-01-04T07:04")
        assertEquals(listOf(it.phone, it.bedroom), it.ringing())
        it.press(it.bedroom, PublicAction.STOP)
        it.advanceTo("2027-01-04T07:05")
        assertEquals(listOf(it.office), it.ringing(), "it could not know")
        assertTrue(it.bedroom.public.otherStationMayRing)

        it.connect(it.office)
        assertEquals(emptyList<CoreDevice>(), it.ringing())
        assertEquals(List(3) { Phase.DISMISSED }, it.phases())
        assertFalse(it.bedroom.public.otherStationMayRing)
    }

    /** T03: a snooze of 10 minutes at 07:01, the ring at 07:11, the backup at 07:16, also when every frame comes twice. */
    @Test
    fun `a snooze moves the ring and its backup together`() = atHome {
        it.copies = 2
        it.save(officeSec = 300)
        it.advanceTo("2027-01-04T07:01")
        it.press(it.bedroom, PublicAction.SNOOZE)
        assertEquals(emptyList<CoreDevice>(), it.ringing())

        it.advanceTo("2027-01-04T07:10")
        assertEquals(emptyList<CoreDevice>(), it.ringing())
        it.advanceTo("2027-01-04T07:11")
        assertEquals(listOf(it.phone, it.bedroom), it.ringing())
        it.advanceTo("2027-01-04T07:15")
        assertTrue(it.office.soundSources.isEmpty(), "the old backup time has passed in silence")
        it.advanceTo("2027-01-04T07:16")
        assertEquals(it.all, it.ringing())
    }

    /** The end of the example in RFC 4. */
    @Test
    fun `a Stop of the repeated ring cancels the moved backup`() = atHome {
        it.save(officeSec = 300)
        it.advanceTo("2027-01-04T07:01")
        it.press(it.bedroom, PublicAction.SNOOZE)
        it.advanceTo("2027-01-04T07:11")
        it.press(it.bedroom, PublicAction.STOP)
        assertEquals(List(3) { Phase.DISMISSED }, it.phases())

        it.advanceTo("2027-01-04T07:17")
        assertTrue(it.office.soundSources.isEmpty())
        assertEquals(emptyList<CoreDevice>(), it.ringing())
    }
}
