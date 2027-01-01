package dev.wakemesh.runtime.core

import dev.wakemesh.delivery.DeliveryPolicy
import dev.wakemesh.domain.model.AlarmSpec
import dev.wakemesh.domain.model.AlarmTarget
import dev.wakemesh.domain.model.Input
import dev.wakemesh.domain.model.Authority
import dev.wakemesh.domain.model.MessageId
import dev.wakemesh.domain.model.Origin
import dev.wakemesh.domain.model.Phase
import dev.wakemesh.domain.model.PresenceRule
import dev.wakemesh.protocol.DeviceRole
import dev.wakemesh.runtime.receiver.WakeSource
import dev.wakemesh.runtime.security.Role
import dev.wakemesh.runtime.storage.ZONE
import dev.wakemesh.runtime.storage.at
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/** Between two attempts: 60 s and up to a fifth more. */
private const val LONGEST_PAUSE_MS = 80_000L

/** The owner says to be away: the devices that were chosen for it stay silent, and nobody else. */
@OptIn(ExperimentalCoroutinesApi::class)
class PresenceTest {
    @TempDir
    lateinit var directory: File

    /** An alarm at 07:00 on both devices. The station is silent while the owner is away. */
    private fun onPair(block: suspend TestScope.(DevicePair) -> Unit) = runTest {
        val pair = DevicePair(this, directory)
        pair.start()
        pair.connect()
        val ids = listOf(pair.phone, pair.station).map { it.state.self.value }
        assertEquals(EditResult.SAVED, pair.phone.save(daily(pair.phone).copy(offsetsSec = ids.associateWith { 0 }, homeOnly = setOf(ids.last()))))
        runCurrent()
        block(pair)
    }

    private suspend fun TestScope.away(device: CoreDevice, returnDate: String?): EditResult =
        device.save(AlarmEdit.Away(returnDate?.let(LocalDate::parse))).also { runCurrent() }

    private fun TestScope.view(device: CoreDevice): PrivateView = PrivateUi(device).also { runCurrent() }.views.last()

    /** How the phone sees the station in the only alarm. */
    private fun TestScope.stationOf(pair: DevicePair): TargetView =
        view(pair.phone).alarms.single().targets.single { it.deviceId == pair.station.state.self.value }

    @Test
    fun `away silences only the chosen device, and the day of the return rings everywhere`() = onPair {
        assertEquals(EditResult.SAVED, away(it.phone, "2027-01-05"))
        assertEquals(TargetView(it.station.state.self.value, ArmedStatus.ARMED, AlarmRisk.NONE, isSilent = true), stationOf(it))
        assertEquals(at("2027-01-05T00:00"), view(it.phone).awayUntilUtcMs)
        assertEquals(at("2027-01-05T00:00"), view(it.station).awayUntilUtcMs)

        it.advanceBothTo("2027-01-04T07:00")
        assertEquals(Phase.RINGING, it.phone.phase(it.ring()))
        assertEquals(Phase.SUPPRESSED, it.station.phase(it.ring()))
        assertTrue(it.station.playing.isEmpty())

        it.advanceBothTo("2027-01-05T07:00")
        assertEquals(setOf(it.station.occurrence("2027-01-05")), it.station.playing)
        assertNull(view(it.phone).awayUntilUtcMs)
    }

    @Test
    fun `an early return rings again`() = onPair {
        away(it.phone, "2027-01-10")
        assertEquals(EditResult.SAVED, away(it.phone, null))
        assertFalse(stationOf(it).isSilent)
        assertEquals(AlarmRisk.NONE, stationOf(it).risk)
        assertNull(view(it.station).awayUntilUtcMs)

        it.advanceBothTo("2027-01-04T07:00")
        assertEquals(setOf(it.ring()), it.station.playing)
    }

    @Test
    fun `a station that does not know the change yet is a risk until it is connected`() = onPair {
        it.disconnect()
        away(it.phone, "2027-01-10")
        assertEquals(AlarmRisk.MAY_RING_EXTRA, stationOf(it).risk)
        it.connect()
        assertEquals(AlarmRisk.NONE, stationOf(it).risk)

        it.disconnect()
        away(it.phone, null)
        assertEquals(AlarmRisk.MAY_NOT_RING, stationOf(it).risk)
        it.connect()
        assertEquals(AlarmRisk.NONE, stationOf(it).risk)
        it.advanceBothTo("2027-01-04T07:00")
        assertEquals(setOf(it.ring()), it.station.playing)
    }

    @Test
    fun `a station that has not got the silence of the alarm is not shown as safe`() = onPair {
        away(it.phone, "2027-01-10")
        val ids = listOf(it.phone, it.station).map { device -> device.state.self.value }
        fun edit(base: Long, homeOnly: Set<String>) =
            daily(it.phone, alarmId = it.phone.onlyAlarm().alarmId.value, base = base).copy(offsetsSec = ids.associateWith { 0 }, homeOnly = homeOnly)
        assertEquals(EditResult.SAVED, it.phone.save(edit(1, emptySet())))
        runCurrent()
        assertFalse(stationOf(it).isSilent)

        it.disconnect()
        assertEquals(EditResult.SAVED, it.phone.save(edit(2, setOf(ids.last()))))
        runCurrent()
        assertTrue(stationOf(it).isSilent)
        assertTrue(stationOf(it).risk in setOf(AlarmRisk.UNKNOWN, AlarmRisk.MAY_RING_EXTRA))
        it.connect()
        assertEquals(AlarmRisk.NONE, stationOf(it).risk)
    }

    @Test
    fun `after a restart nobody knows whether the station has been told`() = onPair {
        it.disconnect()
        away(it.phone, "2027-01-10")
        it.phone.restartProcess()
        it.phone.core.refresh()
        assertEquals(AlarmRisk.UNKNOWN, stationOf(it).risk)
        assertTrue(stationOf(it).isSilent)
        it.connect()
        assertEquals(AlarmRisk.NONE, stationOf(it).risk)
    }

    @Test
    fun `a station with a wrong clock gets the change once its clock is right`() = onPair {
        val right = it.station.clock.utcMs
        it.station.clock.utcMs = right + 2 * DeliveryPolicy.STATUS_TTL_MS
        away(it.phone, "2027-01-10")
        assertEquals(AlarmRisk.MAY_RING_EXTRA, stationOf(it).risk)

        it.station.clock.utcMs = right
        advanceTimeBy(DeliveryPolicy.STATUS_TTL_MS + 1)
        runCurrent()
        assertEquals(AlarmRisk.NONE, stationOf(it).risk)
    }

    @Test
    fun `an answer that never comes does not end the attempts while the connection holds`() = onPair {
        it.onWay = { null }
        away(it.phone, "2027-01-10")
        it.phone.clock.advanceTo(it.phone.clock.utcMs + DeliveryPolicy.STATUS_TTL_MS + 1)
        advanceTimeBy(LONGEST_PAUSE_MS)
        it.onWay = { frame -> frame }
        it.station.clock.advanceTo(it.phone.clock.utcMs)
        advanceTimeBy(LONGEST_PAUSE_MS)
        runCurrent()
        assertEquals(AlarmRisk.NONE, stationOf(it).risk)
        assertEquals(at("2027-01-10T00:00"), view(it.station).awayUntilUtcMs)
    }

    @Test
    fun `a message that expires between two attempts is replaced`() = onPair {
        it.advanceBothTo("2027-01-04T06:30")
        it.onWay = { null }
        away(it.phone, "2027-01-10")
        it.advanceBothTo("2027-01-04T06:36")
        it.onWay = { frame -> frame }
        // No attempt is due, only the check of the whole node runs.
        it.phone.core.reconcilePeriodically()
        runCurrent()
        assertEquals(AlarmRisk.NONE, stationOf(it).risk)
    }

    @Test
    fun `a station that is paired again has to be told again`() = onPair {
        away(it.phone, "2027-01-10")
        val station = it.station.state.self.value
        fun told() = it.phone.core.view.value?.peers?.get(station)?.presence
        assertEquals(PlanDelivery.CONFIRMED, told())
        it.removeStation()
        it.disconnect()

        val alone = checkNotNull(it.phone.memory.saved().group?.verified())
        val again = it.owner().add(alone, it.station.identityOf().asMember(DeviceRole.BEDROOM), mayReplace = false)
        it.phone.core.changeGroup(again, alone.nextTrust)
        assertEquals(PlanDelivery.UNKNOWN, told())
    }

    @Test
    fun `a station does not know what another station has heard`() = onPair {
        val third = strangerKeys().identityOf(THIRD).asMember(DeviceRole.OFFICE)
        val larger = it.owner().add(it.composition, third, mayReplace = false)
        it.phone.core.changeGroup(larger, it.composition.nextTrust)
        runCurrent()
        fun told(peer: String) = it.station.core.view.value?.peers?.get(peer)?.presence
        assertEquals(PlanDelivery.CONFIRMED, told(THIRD))

        away(it.phone, "2027-01-10")
        assertEquals(PlanDelivery.UNKNOWN, told(THIRD))
        assertEquals(PlanDelivery.CONFIRMED, told(it.phone.state.self.value))
    }

    @Test
    fun `a station that holds an older plan may ring although the owner is away`() = onPair {
        away(it.phone, "2027-01-10")
        val view = checkNotNull(it.phone.core.view.value)
        val older = view.state.occurrences.mapValues { (_, occurrence) -> occurrence.copy(planRevision = 0) }
        val shown = PrivateViewBuilder.build(view.copy(state = view.state.copy(occurrences = older)), ZONE, it.phone.clock.utcMs, Role.USER) { null }
        val station = shown.alarms.single().targets.single { target -> target.deviceId == it.station.state.self.value }
        assertEquals(TargetView(station.deviceId, ArmedStatus.OLDER_REVISION, AlarmRisk.MAY_RING_EXTRA, isSilent = true), station)
    }

    @Test
    fun `the day of the return begins where the alarm rings`() = onPair {
        val phone = it.phone
        val known = checkNotNull(phone.onlyAlarm().spec)
        val tokyo = daily(phone, "06:00", alarmId = known.alarmId.value, base = 1).copy(
            zone = ZoneId.of("Asia/Tokyo"), offsetsSec = known.targets.associate { target -> target.deviceId.value to 0 },
            homeOnly = setOf(it.station.state.self.value),
        )
        assertEquals(EditResult.SAVED, phone.save(tokyo))
        assertEquals(EditResult.SAVED, away(phone, "2027-01-05"))
        // 06:00 of January 5 in Tokyo is still January 4 at the phone.
        it.advanceBothTo("2027-01-04T23:00")
        assertEquals(setOf(it.station.occurrence("2027-01-05")), it.station.playing)
        assertEquals(EditResult.IN_PAST, away(phone, "2027-01-05"))
    }

    @Test
    fun `a station stays silent also before the first unlock`() = onPair {
        away(it.phone, "2027-01-05")
        it.station.boot()
        it.station.advanceTo("2027-01-04T07:00")
        runCurrent()
        assertTrue(it.station.playing.isEmpty())
        it.station.advanceTo("2027-01-05T07:00")
        runCurrent()
        assertEquals(setOf(it.station.occurrence("2027-01-05")), it.station.playing)
    }

    @Test
    fun `wrong dates and devices are refused, and a station cannot speak for the owner`() = onPair {
        assertEquals(EditResult.IN_PAST, away(it.phone, "2027-01-04"))
        assertEquals(EditResult.INVALID, away(it.phone, "2030-01-04"))
        assertEquals(EditResult.ADMIN_REQUIRED, away(it.station, "2027-01-10"))
        val managing = PrivateUi(it.station, manages = true)
        assertEquals(EditResult.FAILED, managing.edit(AlarmEdit.Away(LocalDate.parse("2027-01-10"))))
        assertNull(view(it.phone).awayUntilUtcMs)
        assertEquals(EditResult.INVALID, it.phone.save(daily(it.phone).copy(homeOnly = setOf("unknown"))))
    }

    @Test
    fun `an edit sets and clears the silence, and keeps a rule that cannot be chosen`() = runTest {
        val device = CoreDevice(this, directory).also { it.core.refresh() }
        val self = device.state.self.value
        device.save(daily(device).copy(homeOnly = setOf(self)))
        val id = device.onlyAlarm().alarmId.value
        fun rule() = device.onlyAlarm().spec?.targets?.single()?.presence
        assertEquals(PresenceRule.HOME_ONLY, rule())
        device.save(daily(device, alarmId = id, base = 1))
        assertEquals(PresenceRule.ALWAYS, rule())

        val spec: AlarmSpec = checkNotNull(device.onlyAlarm().spec)
        val awayOnly = spec.copy(revision = 3, targets = listOf(AlarmTarget(device.state.self, presence = PresenceRule.AWAY_ONLY)))
        device.core.submit(Input.UpsertAlarm(Origin.Local(Authority.AUTHORIZED, MessageId("m")), awayOnly), WakeSource.SYSTEM)
        assertEquals(EditResult.SAVED, device.save(daily(device, "08:00", alarmId = id, base = 3)))
        assertEquals(PresenceRule.AWAY_ONLY, rule())
    }
}
