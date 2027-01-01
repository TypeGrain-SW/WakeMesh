package dev.wakemesh.runtime.core

import dev.wakemesh.domain.model.AlarmSpec
import dev.wakemesh.domain.publicapi.PublicAction
import dev.wakemesh.domain.publicapi.PublicMode
import dev.wakemesh.domain.publicapi.PublicRinging
import dev.wakemesh.domain.publicapi.PublicReadiness
import dev.wakemesh.domain.publicapi.PublicStationState
import dev.wakemesh.runtime.core.ipc.AlarmParcel
import dev.wakemesh.runtime.core.ipc.PublicStateParcel
import dev.wakemesh.runtime.core.ipc.toEdit
import dev.wakemesh.runtime.core.ipc.toParcel
import dev.wakemesh.runtime.core.ipc.toSnapshot
import dev.wakemesh.runtime.pairing.PairingState
import dev.wakemesh.runtime.security.AuthMethod
import dev.wakemesh.runtime.security.EndReason
import dev.wakemesh.runtime.security.OWN_UID
import dev.wakemesh.runtime.security.SessionManager
import java.io.File
import java.lang.reflect.Modifier
import java.time.LocalDate
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir

private const val FOREIGN_UID = OWN_UID + 1

@OptIn(ExperimentalCoroutinesApi::class)
class ClientHubTest {
    @TempDir
    lateinit var directory: File

    private fun onDevice(test: suspend TestScope.(CoreDevice) -> Unit) =
        runTest { test(CoreDevice(this, directory).also { it.core.refresh() }) }

    @Test
    fun `a foreign application gets no channel`() = onDevice {
        assertThrows(ForeignCallerException::class.java) { it.hub.openPublic(FOREIGN_UID) {} }
        assertThrows(ForeignCallerException::class.java) { PrivateUi(it, FOREIGN_UID) }
    }

    @Test
    fun `a channel handed to a foreign application does not work there`() = onDevice {
        val ui = PrivateUi(it)
        val public = it.hub.openPublic(OWN_UID) {}

        assertThrows<ForeignCallerException> { public.act(FOREIGN_UID, "token", PublicAction.STOP) }
        assertThrows<ForeignCallerException> { ui.client.edit(FOREIGN_UID, ui.sessionId, daily(it)) }
        assertThrows<ForeignCallerException> { ui.client.beginAuth(FOREIGN_UID) }
        assertTrue(it.state.alarms.isEmpty())
    }

    @Test
    fun `without a confirmed session nothing private is sent or accepted`() = onDevice {
        val received = mutableListOf<PrivateView>()
        val client = it.hub.openPrivate(
            OWN_UID,
            object : PrivateEvents {
                override fun onSchedule(sessionId: String, view: PrivateView) {
                    received += view
                }

                override fun onPairing(sessionId: String, state: PairingState) = Unit

                override fun onSessionEnded(reason: EndReason) = Unit
            },
        )
        val request = checkNotNull(client.beginAuth(OWN_UID))

        assertEquals(EditResult.SESSION_ENDED, client.edit(OWN_UID, request, daily(it)))
        assertNull(client.finishAuth(OWN_UID, "wrong", AuthMethod.DEVICE_CREDENTIAL))
        client.cancelAuth(OWN_UID, request)
        assertNull(client.finishAuth(OWN_UID, request, AuthMethod.DEVICE_CREDENTIAL))
        assertTrue(received.isEmpty())
    }

    @Test
    fun `a session sees its own changes`() = onDevice {
        val ui = PrivateUi(it)
        assertEquals(1, ui.views.size)

        ui.edit(daily(it))
        val alarm = ui.views.last().alarms.single()
        assertEquals("Private name", alarm.spec.privateLabel)
        assertEquals(listOf(TargetView(it.state.self.value, ArmedStatus.ARMED, AlarmRisk.NONE)), alarm.targets)
        assertEquals(LocalDate.parse("2027-01-04"), alarm.nextDate)
    }

    @Test
    fun `screen off, a hidden screen and an explicit lock close the subscription`() = onDevice {
        val ends = listOf<Pair<EndReason, (PrivateUi) -> Unit>>(
            EndReason.SCREEN_OFF to { _ -> it.hub.onScreenOff() },
            EndReason.UI_HIDDEN to { ui -> ui.client.hidden(OWN_UID) },
            EndReason.LOCKED to { ui -> ui.client.lock(OWN_UID) },
        )
        ends.forEach { (reason, end) ->
            val ui = PrivateUi(it)
            end(ui)
            val seen = ui.views.size
            it.save(daily(it))

            assertEquals(listOf(reason), ui.ended)
            assertEquals(seen, ui.views.size, "$reason")
            assertEquals(EditResult.SESSION_ENDED, ui.edit(daily(it)))
        }
    }

    @Test
    fun `thirty idle seconds end the session without any call`() = onDevice {
        val ui = PrivateUi(it)
        advanceTimeBy(SessionManager.IDLE_TIMEOUT_MS - 1_000)
        ui.client.touch(OWN_UID, ui.sessionId)
        advanceTimeBy(SessionManager.IDLE_TIMEOUT_MS - 1_000)
        assertTrue(ui.ended.isEmpty())

        advanceTimeBy(1_001)
        assertEquals(listOf(EndReason.IDLE), ui.ended)
        assertEquals(EditResult.SESSION_ENDED, ui.edit(daily(it)))
    }

    @Test
    fun `background updates do not prolong a session`() = onDevice {
        val ui = PrivateUi(it)
        repeat(4) { _ ->
            advanceTimeBy(9_000)
            it.core.refresh()
        }
        assertEquals(listOf(EndReason.IDLE), ui.ended)
    }

    @Test
    fun `a dead client ends its session`() = onDevice {
        val ui = PrivateUi(it)
        ui.client.close()
        val seen = ui.views.size

        it.save(daily(it))
        assertEquals(seen, ui.views.size)
        assertEquals(EditResult.SESSION_ENDED, ui.edit(daily(it)))
    }

    @Test
    fun `the session of one client is useless for another`() = onDevice {
        val first = PrivateUi(it)
        val second = PrivateUi(it)

        assertEquals(EditResult.SESSION_ENDED, second.client.edit(OWN_UID, first.sessionId, daily(it)))
        second.client.lock(OWN_UID)
        assertEquals(EditResult.SAVED, first.edit(daily(it)))
    }

    @Test
    fun `a ringing alarm opens nothing private`() = onDevice {
        it.save(daily(it))
        val states = mutableListOf<PublicSnapshot>()
        it.hub.openPublic(OWN_UID) { state -> states += state }
        it.advanceTo("2027-01-04T07:00")

        val shown = states.last()
        assertEquals(PublicMode.RINGING, shown.station.mode)
        val text = shown.toString()
        assertFalse("Private name" in text)
        assertFalse(it.onlyAlarm().alarmId.value in text)
        assertNull(shown.station.nextAlarmUtcMs)
    }

    /** Every new field of the public parcel needs a privacy decision (RFC section 13). */
    @Test
    fun `the public parcel holds only allowed fields`() {
        val fields = PublicStateParcel::class.java.declaredFields.filter { !Modifier.isStatic(it.modifiers) }
        assertEquals(
            setOf(
                "mode", "readiness", "batteryPercent", "externalPower", "ringToken", "canStop", "canSnooze",
                "snoozeSec", "snoozedUntilUtcMs", "nextAlarmUtcMs", "otherStationMayRing",
            ),
            fields.map { it.name }.toSet(),
        )
    }

    @Test
    fun `public states survive the trip between processes`() {
        val ringing = PublicRinging("token", setOf(PublicAction.STOP), 600)
        val states = listOf(
            PublicStationState(PublicMode.AMBIENT, PublicReadiness.UNKNOWN, null, null),
            PublicStationState(PublicMode.RINGING, PublicReadiness.READY, 0, false, ringing),
            PublicStationState(PublicMode.SNOOZED, PublicReadiness.NOT_READY, 100, true, null, 5_000, 0),
        )
        states.forEach {
            assertEquals(PublicSnapshot(it, true), PublicSnapshot(it, true).toParcel().toSnapshot())
        }
    }

    @Test
    fun `an alarm survives the trip between processes`() = onDevice {
        val ui = PrivateUi(it)
        val once = daily(it).copy(weekdays = emptySet(), oneShotDate = LocalDate.parse("2027-01-05"))
        ui.edit(once)
        ui.edit(daily(it, "08:00"))

        ui.views.last().toParcel().alarms.zip(ui.views.last().alarms).forEach { (parcel, view) ->
            val edit = checkNotNull(parcel.alarm.toEdit())
            val spec: AlarmSpec = view.spec
            assertEquals(spec.localTime, edit.time)
            assertEquals(spec.zoneId, edit.zone)
            assertEquals(spec.weekdays, edit.weekdays)
            assertEquals(spec.oneShotDate, edit.oneShotDate)
            assertEquals(spec.targets.associate { target -> target.deviceId.value to target.offsetSec }, edit.offsetsSec)
            assertEquals(spec.privateLabel, edit.label)
            assertEquals(view.revision, edit.baseRevision)
        }
    }

    @Test
    fun `a malformed alarm is refused at the border`() = onDevice {
        val ui = PrivateUi(it)
        ui.edit(daily(it))
        fun parcel(change: AlarmParcel.() -> Unit) = ui.views.last().toParcel().alarms.single().alarm.apply(change)

        assertNotNull(parcel {}.toEdit())
        assertNull(parcel { minuteOfDay = 1_440 }.toEdit())
        assertNull(parcel { minuteOfDay = -61 }.toEdit())
        assertNull(parcel { isoDays = intArrayOf(8) }.toEdit())
        assertNull(parcel { zoneId = "Nowhere/City" }.toEdit())
        assertNull(parcel { oneShotDate = "tomorrow" }.toEdit())
        assertNull(parcel { targetOffsetsSec = intArrayOf() }.toEdit())
    }

    @Test
    fun `a notification button carries only a token and an action`() {
        val uri = RingActionUri.of("abc_-1", PublicAction.STOP)

        assertEquals("abc_-1" to PublicAction.STOP, RingActionUri.parse(uri))
        listOf(null, "", "wakemesh://ring/abc", "wakemesh://ring/abc/DELETE", "wakemesh://ring//STOP", "$uri/x", "http://ring/a/STOP")
            .forEach { assertNull(RingActionUri.parse(it), "$it") }
    }
}
