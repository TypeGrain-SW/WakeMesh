package dev.wakemesh.runtime.core

import dev.wakemesh.channel.identity
import dev.wakemesh.channel.newKeyStore
import dev.wakemesh.channel.pairing.GroupOwner
import dev.wakemesh.channel.pairing.NodeIdentity
import dev.wakemesh.domain.model.DeviceId
import dev.wakemesh.domain.model.OccurrenceId
import dev.wakemesh.protocol.DeviceRole
import dev.wakemesh.protocol.MemberRight
import dev.wakemesh.protocol.VerifiedMembership
import dev.wakemesh.runtime.pairing.testKeys
import dev.wakemesh.runtime.security.NodeKeys
import java.io.File
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import org.junit.jupiter.api.Assertions.assertEquals

internal const val PAIR_GROUP = "10000000-0000-4000-8000-000000000001"
internal const val THIRD = "c0000000-0000-4000-8000-000000000001"

/** A phone and a station with real storage formats, encryption and signatures. Only the network is a list. */
@OptIn(ExperimentalCoroutinesApi::class)
class DevicePair(val test: TestScope, directory: File) {
    // The generated IDs of both devices would be equal otherwise.
    val phone = CoreDevice(test, File(directory, "phone").apply { mkdirs() }, idPrefix = "a0000000")
    val station = CoreDevice(test, File(directory, "station").apply { mkdirs() }, idPrefix = "b0000000")
    var isUp = false
        private set

    /** Changes or loses (null) a frame on its way. */
    var onWay: (ByteArray) -> ByteArray? = { it }
    lateinit var composition: VerifiedMembership

    suspend fun start(rights: Set<MemberRight> = setOf(MemberRight.CONTROL_ACTIVE)) {
        phone.core.refresh()
        station.core.refresh()
        phone.transport = wire(phone, station)
        station.transport = wire(station, phone)
        composition = owner().found(PAIR_GROUP, 2, station.identityOf().asMember(DeviceRole.BEDROOM, rights))
        phone.core.changeGroup(composition, composition.nextTrust)
        station.core.changeGroup(composition, composition.nextTrust)
    }

    fun owner() = GroupOwner(phone.identityOf(), phone.keys.signer)

    private fun wire(from: CoreDevice, to: CoreDevice) = object : PeerTransport {
        override fun isConnected(peer: DeviceId) = isUp && peer == to.state.self

        override fun send(peer: DeviceId, frame: ByteArray) {
            val arriving = onWay(frame) ?: return
            test.backgroundScope.launch { if (isUp) to.core.onFrame(from.state.self, arriving) }
        }
    }

    suspend fun connect(stationFirst: Boolean = false, phoneSpeaks: Boolean = true) {
        isUp = true
        if (stationFirst) station.core.onLinkUp(phone.state.self)
        if (phoneSpeaks) phone.core.onLinkUp(station.state.self)
        if (!stationFirst) station.core.onLinkUp(phone.state.self)
        test.runCurrent()
    }

    fun disconnect() {
        isUp = false
    }

    /** As the transport does it once the silence is noticed. */
    suspend fun loseLink() {
        disconnect()
        phone.core.onLinkDown(station.state.self)
        station.core.onLinkDown(phone.state.self)
    }

    suspend fun saveForBoth(time: String = "07:00") {
        val both = daily(phone, time).copy(offsetsSec = mapOf(phone.state.self.value to 0, station.state.self.value to 0))
        assertEquals(EditResult.SAVED, phone.save(both))
        test.runCurrent()
    }

    suspend fun advanceBothTo(local: String) {
        phone.advanceTo(local)
        station.advanceTo(local)
        test.runCurrent()
    }

    fun ring(): OccurrenceId = phone.occurrence("2027-01-04")
}

internal fun CoreDevice.identityOf() = keys.identityOf(state.self.value)

internal fun NodeKeys.identityOf(id: String) = NodeIdentity(id, tlsPublicKey, signKey, hpke.publicKey)

internal fun strangerKeys() = testKeys(newKeyStore().identity)

@OptIn(ExperimentalCoroutinesApi::class)
internal suspend fun DevicePair.removeStation() {
    phone.core.removeMember(station.state.self.value)
    test.runCurrent()
}

internal suspend fun CoreDevice.isAlone() = state.household.members == setOf(state.self) && memory.saved().group == null

internal suspend fun DevicePair.startWithAlarm() {
    start()
    connect()
    saveForBoth()
}
