package dev.wakemesh.app.client

import android.os.DeadObjectException
import android.os.SharedMemory
import dev.wakemesh.app.ui.access.AccessProblem
import dev.wakemesh.app.ui.access.AccessUi
import dev.wakemesh.app.ui.access.AccessViewModel
import dev.wakemesh.app.ui.access.PrivateArea
import dev.wakemesh.app.ui.diary.DiaryUi
import dev.wakemesh.app.ui.pairing.Check
import dev.wakemesh.app.ui.pairing.LinkedDevice
import dev.wakemesh.app.ui.pairing.PairingUi
import dev.wakemesh.app.ui.pairing.StationRole
import dev.wakemesh.app.ui.schedule.AlarmDraft
import dev.wakemesh.app.ui.schedule.ArmedState
import dev.wakemesh.app.ui.schedule.RepeatMode
import dev.wakemesh.app.ui.schedule.RiskState
import dev.wakemesh.domain.publicapi.PublicActionResult
import dev.wakemesh.domain.publicapi.PublicReadiness
import dev.wakemesh.runtime.core.ArmedStatus
import dev.wakemesh.runtime.core.AlarmRisk
import dev.wakemesh.runtime.core.CloudUse
import dev.wakemesh.runtime.core.ConnectResult
import dev.wakemesh.runtime.core.EditResult
import dev.wakemesh.runtime.core.GroupResult
import dev.wakemesh.runtime.core.ReadinessIssue
import dev.wakemesh.runtime.core.ipc.AlarmParcel
import dev.wakemesh.runtime.core.ipc.AlarmViewParcel
import dev.wakemesh.runtime.core.ipc.TargetParcel
import dev.wakemesh.runtime.core.PeerContact
import dev.wakemesh.runtime.core.PlanDelivery
import dev.wakemesh.runtime.core.ipc.DeviceParcel
import dev.wakemesh.runtime.core.ipc.ICore
import dev.wakemesh.runtime.core.ipc.IPrivateCallback
import dev.wakemesh.runtime.core.ipc.IPrivateChannel
import dev.wakemesh.runtime.core.ipc.IPublicCallback
import dev.wakemesh.runtime.core.ipc.IPublicChannel
import dev.wakemesh.runtime.core.ipc.PairingParcel
import dev.wakemesh.runtime.core.ipc.PairingStage
import dev.wakemesh.runtime.core.ipc.PublicStateParcel
import dev.wakemesh.runtime.core.ipc.ScheduleParcel
import dev.wakemesh.runtime.pairing.PairingProblem
import dev.wakemesh.runtime.security.AuthFailure
import dev.wakemesh.runtime.security.AuthMethod
import dev.wakemesh.runtime.security.AuthOutcome
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/** Core on the other side of the Binder, answering from a script. */
private class FakeCore : ICore.Default(), CoreSource {
    override val core = MutableStateFlow<ICore?>(this)
    lateinit var publicCallback: IPublicCallback
    lateinit var privateCallback: IPrivateCallback
    val calls = CopyOnWriteArrayList<String>()
    var isDead = false
    var sessionId: String? = "s1"

    /** Runs inside finishAuth, before its answer: callbacks may overtake it. */
    var beforeGrant: () -> Unit = {}
    var saved: AlarmParcel? = null

    var acceptsPairing = true
    var connection: String? = ConnectResult.STARTED.name
    var removal: String? = GroupResult.DONE.name

    /** Runs before the answer to a removal. */
    var duringRemoval: () -> Unit = {}

    private fun pair(call: String): Boolean {
        calls += call
        return acceptsPairing
    }

    override fun openPublic(callback: IPublicCallback): IPublicChannel {
        publicCallback = callback
        return object : IPublicChannel.Default() {
            override fun act(token: String, action: String): String {
                if (isDead) throw DeadObjectException()
                return PublicActionResult.APPLIED.name
            }
        }
    }

    override fun openPrivate(callback: IPrivateCallback): IPrivateChannel {
        privateCallback = callback
        return object : IPrivateChannel.Default() {
            override fun beginAuth(manages: Boolean): String {
                calls += "begin:$manages"
                return "request"
            }

            override fun pairInvite(sessionId: String, withCode: Boolean) = pair("invite:$sessionId:$withCode")

            override fun pairByAddress(sessionId: String, address: String, port: Int, role: String, rights: Array<String>) =
                pair("join:$address:$port:$role:${rights.joinToString()}")

            override fun pairByCode(sessionId: String, code: String, role: String, rights: Array<String>) =
                pair("code:$code:$role:${rights.joinToString()}")

            override fun pairConfirm(sessionId: String) = pair("confirm")

            override fun pairDecline(sessionId: String) = pair("decline")

            override fun pairCancel(sessionId: String) = pair("cancel")

            override fun removeDevice(sessionId: String, deviceId: String): String? {
                if (isDead) throw DeadObjectException()
                calls += "remove:$sessionId:$deviceId"
                duringRemoval()
                return removal
            }

            override fun forgetDevice(sessionId: String, deviceId: String): String? {
                calls += "forget:$sessionId:$deviceId"
                return removal
            }

            override fun readDiary(sessionId: String): SharedMemory? {
                calls += "diary:$sessionId"
                return null
            }

            override fun replaceKey(sessionId: String): String? {
                calls += "key:$sessionId"
                return removal
            }

            override fun useCloud(sessionId: String, isOn: Boolean): String? {
                calls += "cloud:$sessionId:$isOn"
                return removal
            }

            override fun connectDevice(sessionId: String, deviceId: String, address: String): String? {
                calls += "connect:$deviceId:$address"
                return connection
            }

            override fun setAway(sessionId: String, returnDate: String?): String {
                calls += "away:$sessionId:$returnDate"
                return EditResult.SAVED.name
            }

            override fun dismissRemoval(sessionId: String): String {
                calls += "seen:$sessionId"
                return EditResult.SAVED.name
            }

            override fun finishAuth(requestId: String, method: String): String? {
                calls += "finish:$requestId:$method"
                beforeGrant()
                return sessionId
            }

            override fun cancelAuth(requestId: String) {
                calls += "cancel:$requestId"
            }

            override fun hidden() {
                calls += "hidden"
            }

            override fun touch(sessionId: String) {
                calls += "touch:$sessionId"
            }

            override fun save(sessionId: String, alarm: AlarmParcel): String {
                if (isDead) throw DeadObjectException()
                saved = alarm
                return EditResult.SAVED.name
            }
        }
    }
}

private fun schedule() = ScheduleParcel().apply {
    selfId = "self"
    zoneId = "Asia/Jerusalem"
    wasRemoved = true
    awayUntilUtcMs = 77
    cloud = CloudUse.ON.name
    issues = arrayOf(ReadinessIssue.EXACT_ALARMS_OFF.name)
    devices = arrayOf(
        DeviceParcel().apply {
            deviceId = "1a2b3c4d"
            role = "OFFICE"
            canControlRing = true
            isLeaving = true
            awaitsKey = true
        },
        DeviceParcel().apply {
            deviceId = "self"
            role = "PHONE"
            isSelf = true
            isOwner = true
            address = "192.0.2.1"
        },
    )
    alarms = arrayOf(
        AlarmViewParcel().apply {
            alarm = AlarmParcel().apply {
                alarmId = "a"
                baseRevision = 3
                enabled = true
                minuteOfDay = 425
                zoneId = "Europe/Paris"
                isoDays = intArrayOf(1, 7)
                targetIds = arrayOf("self")
                targetOffsetsSec = intArrayOf(90)
                homeOnlyIds = arrayOf("self")
                snoozeSec = 300
                label = "Work"
            }
            targets = arrayOf(
                TargetParcel().apply {
                    deviceId = "self"
                    armed = ArmedStatus.FAILED.name
                    risk = AlarmRisk.MAY_NOT_RING.name
                    isSilent = true
                },
            )
            nextDate = "2027-01-04"
            nextUtcMs = 42
            skippedDates = arrayOf("2027-01-10")
        },
    )
}

@OptIn(ExperimentalCoroutinesApi::class)
class CoreClientsTest {
    private val scope = CoroutineScope(Dispatchers.Unconfined)
    private val core = FakeCore()
    private var now = 0L
    private val access by lazy { PrivateAccess(core, scope) { now } }

    @BeforeEach
    fun setUp() = Dispatchers.setMain(Dispatchers.Unconfined)

    @AfterEach
    fun tearDown() {
        scope.cancel()
        Dispatchers.resetMain()
    }

    private fun <T> StateFlow<T>.await(condition: (T) -> Boolean): T =
        runBlocking { withTimeout(5_000) { first(condition) } }

    private fun eventually(condition: () -> Boolean) = runBlocking {
        withTimeout(5_000) { while (!condition()) delay(5) }
    }

    private fun signIn(): PrivateSession = runBlocking {
        val request = checkNotNull(access.begin())
        assertTrue(access.finish(request, AuthMethod.DEVICE_CREDENTIAL))
        checkNotNull(access.session.value)
    }

    @Test
    fun `a lost Core clears the public state and a call to it fails`() {
        val client = CorePublicClient(core, scope)
        eventually { runCatching { core.publicCallback }.isSuccess }
        core.publicCallback.onState(
            PublicStateParcel().apply {
                mode = "AMBIENT"
                readiness = "READY"
                otherStationMayRing = true
            },
        )
        val shown = client.state.await { it != null }
        assertEquals(PublicReadiness.READY, shown?.station?.readiness)
        assertEquals(true, shown?.otherStationMayRing)

        core.isDead = true
        assertEquals(PublicActionResult.FAILED, runBlocking { client.stop("t") })
        core.core.value = null
        client.state.await { it == null }
        assertEquals(PublicActionResult.FAILED, runBlocking { client.stop("t") })
    }

    @Test
    fun `a schedule that overtakes the grant is not lost`() {
        core.beforeGrant = { core.privateCallback.onSchedule("s1", schedule()) }

        val item = checkNotNull(signIn().schedule.value).alarms.single()
        assertEquals(LocalTime.of(7, 5), item.draft.time)
        assertEquals(ZoneId.of("Europe/Paris"), item.draft.zone)
        assertEquals(mapOf("self" to 90), item.draft.targets)
        assertEquals(ArmedState.FAILED, item.status.single().armed)
        assertEquals(RiskState.MAY_NOT_RING, item.status.single().risk)
        assertTrue(item.status.single().isSilent)
        assertEquals(setOf("self"), item.draft.homeOnly)
        assertEquals(listOf(LocalDate.parse("2027-01-10")), item.skippedDates)
    }

    @Test
    fun `the notice about a removal is shown and dismissed`() {
        core.beforeGrant = { core.privateCallback.onSchedule("s1", schedule()) }
        val session = signIn()
        assertEquals(true, session.schedule.value?.wasRemoved)
        assertEquals(CloudUse.ON, session.schedule.value?.cloud)
        assertEquals(EditResult.SAVED, runBlocking { session.dismissRemoval() })
        assertTrue("seen:s1" in core.calls)
    }

    @Test
    fun `being away is shown, set and ended`() {
        core.beforeGrant = { core.privateCallback.onSchedule("s1", schedule()) }
        val session = signIn()
        assertEquals(77L, session.schedule.value?.awayUntilUtcMs)
        assertEquals(EditResult.SAVED, runBlocking { session.setAway(LocalDate.parse("2027-01-10")) })
        assertEquals(EditResult.SAVED, runBlocking { session.setAway(null) })
        assertEquals(listOf("away:s1:2027-01-10", "away:s1:null"), core.calls.filter { it.startsWith("away") })
    }

    @Test
    fun `an end that overtakes the grant wins`() {
        core.beforeGrant = { core.privateCallback.onSessionEnded("SCREEN_OFF") }

        assertFalse(runBlocking { access.finish(checkNotNull(access.begin()), AuthMethod.DEVICE_CREDENTIAL) })
        assertNull(access.session.value)
    }

    @Test
    fun `data of another session is ignored`() {
        val session = signIn()
        core.privateCallback.onSchedule("old", schedule())

        assertNull(session.schedule.value)
    }

    @Test
    fun `the end of the session, a hidden screen and a dead Core clear the private data at once`() {
        signIn()
        core.privateCallback.onSessionEnded("IDLE")
        assertNull(access.session.value)

        signIn()
        access.hidden()
        assertNull(access.session.value)
        eventually { "hidden" in core.calls }

        val session = signIn()
        core.isDead = true
        assertEquals(EditResult.FAILED, runBlocking { session.save(AlarmDraft()) })
        core.core.value = null
        assertNull(access.session.value)
    }

    @Test
    fun `the late echo of a repeated confirmation does not end the new session`() {
        signIn()
        core.privateCallback.onSessionEnded("REAUTHENTICATION")
        assertNotNull(access.session.value)
    }

    @Test
    fun `touches are sent at most once per second`() {
        val session = signIn()
        repeat(5) { session.touch() }
        now += 1_000
        session.touch()

        eventually { core.calls.count { it == "touch:s1" } == 2 }
    }

    @Test
    fun `a draft reaches Core unchanged`() {
        val draft = AlarmDraft(
            alarmId = "a", baseRevision = 4, time = LocalTime.of(23, 59), repeat = RepeatMode.ONCE,
            oneShotDate = LocalDate.parse("2027-02-28"), targets = mapOf("x" to 0, "y" to 61), homeOnly = setOf("y"), snoozeSec = 61, label = "L",
        )
        assertEquals(EditResult.SAVED, runBlocking { signIn().save(draft) })

        val sent = checkNotNull(core.saved)
        assertEquals(listOf("a", 4L, 1_439, null, "2027-02-28", 61, "L"),
            listOf(sent.alarmId, sent.baseRevision, sent.minuteOfDay, sent.zoneId, sent.oneShotDate, sent.snoozeSec, sent.label))
        assertEquals(listOf("y"), sent.homeOnlyIds.toList())
        assertEquals(listOf("x" to 0, "y" to 61), sent.targetIds.zip(sent.targetOffsetsSec.asIterable()))
    }

    @Test
    fun `every status of Core has a counterpart on the screen`() {
        ArmedStatus.entries.forEach { ArmedState.valueOf(it.name) }
        AlarmRisk.entries.forEach { RiskState.valueOf(it.name) }
    }

    @Test
    fun `a confirmation is used only while the screen is visible`() {
        val model = AccessViewModel(access) { null }
        val request = checkNotNull(model.request.await { it != null })
        model.onOutcome(request, AuthOutcome.Confirmed(AuthMethod.DEVICE_CREDENTIAL))
        assertTrue(core.calls.none { it.startsWith("finish") })

        val visible = scope.launch { model.openWhenConfirmed() }
        model.ui.await { it == AccessUi.Open }
        visible.cancel()
        model.hidden()
        model.ui.await { it == AccessUi.Closed }
    }

    @Test
    fun `refused confirmations have their own screens`() {
        mapOf(
            AuthOutcome.NotConfigured to AccessUi.NoScreenLock,
            AuthOutcome.Cancelled to AccessUi.Closed,
            AuthOutcome.Failed(AuthFailure.LOCKED_OUT) to AccessUi.Refused(AccessProblem.LOCKED_OUT),
        ).forEach { (outcome, expected) ->
            val model = AccessViewModel(access) { null }
            model.onOutcome(checkNotNull(model.request.await { it != null }), outcome)
            assertEquals(expected, model.ui.value)
        }
        assertNull(access.session.value)
    }

    @Test
    fun `the buttons of the pairing reach Core in their order`() {
        val session = signIn()
        session.inviteByAddress()
        session.joinByAddress("192.0.2.1", 4_000, StationRole.OFFICE, canControlRing = true)
        session.joinByAddress("192.0.2.1", 4_000, StationRole.BEDROOM, canControlRing = false)
        session.inviteByCode()
        session.joinByCode("WM1:x", StationRole.BEDROOM, canControlRing = true)
        session.confirm()
        session.decline()
        session.cancel()
        val expected = listOf(
            "invite:s1:false", "join:192.0.2.1:4000:OFFICE:CONTROL_ACTIVE", "join:192.0.2.1:4000:BEDROOM:",
            "invite:s1:true", "code:WM1:x:BEDROOM:CONTROL_ACTIVE", "confirm", "decline", "cancel",
        )
        eventually { core.calls.size >= expected.size + 2 }
        assertEquals(expected, core.calls.takeLast(expected.size))
        assertEquals(PairingUi.Idle, session.pairing.value)
    }

    @Test
    fun `a refused pairing asks for a new confirmation and can always be closed`() {
        val session = signIn()
        core.acceptsPairing = false
        session.inviteByAddress()
        session.pairing.await { it == PairingUi.Refused }
        session.cancel()
        session.pairing.await { it == PairingUi.Idle }
    }

    @Test
    fun `an alarm can ring on this device and on the members, and only its own risk warns here`() {
        fun member(id: String, lastUtcMs: Long) = DeviceParcel().apply {
            deviceId = id
            role = "BEDROOM"
            lastContactUtcMs = lastUtcMs
            plans = PlanDelivery.WAITING.name
        }
        val session = signIn()
        core.privateCallback.onSchedule(
            "s1",
            schedule().apply {
                devices += arrayOf(member("b", lastUtcMs = 7), member("c", lastUtcMs = -1))
                alarms.single().targets.single().deviceId = "b"
            },
        )
        val shown = checkNotNull(session.schedule.value)
        assertEquals(listOf("self", "b", "c"), shown.stationIds)
        assertEquals(
            listOf(7L, null).map { PeerContact(isConnected = false, it, PlanDelivery.WAITING) },
            shown.others.map { it.contact },
        )
        assertFalse(shown.mayNotRing)

        core.privateCallback.onSchedule("s1", schedule().apply { devices.single { it.isSelf }.isOwner = false })
        val station = checkNotNull(session.schedule.value)
        assertEquals(listOf("self"), station.stationIds)
        assertFalse(station.alarms.single().canChange)
    }

    @Test
    fun `the linked devices come with the schedule`() {
        val session = signIn()
        core.privateCallback.onSchedule("s1", schedule())
        val devices = checkNotNull(session.schedule.value).devices
        assertEquals(
            listOf(
                LinkedDevice("1a2b3c4d", StationRole.OFFICE, isSelf = false, isOwner = false, canControlRing = true, isLeaving = true, awaitsKey = true),
                LinkedDevice("self", role = null, isSelf = true, isOwner = true, canControlRing = false, isLeaving = false, address = "192.0.2.1"),
            ),
            devices,
        )
        assertEquals("1A2B-3C4D", devices.first().code)
        assertTrue(checkNotNull(session.schedule.value).mayNotRing)

        listOf(true, false).forEach { differs ->
            val changed = schedule().apply {
                this.devices.first().plans = PlanDelivery.UNKNOWN.name
                this.devices.first().hasOtherGroup = differs
            }
            core.privateCallback.onSchedule("s1", changed)
            assertEquals(differs, session.schedule.value?.devices?.first()?.contact?.hasOtherGroup)
        }
    }

    @Test
    fun `an address goes to the core, and every problem has its own screen`() {
        val session = signIn()
        mapOf(
            ConnectResult.STARTED.name to PairingUi.Idle,
            ConnectResult.REFUSED.name to PairingUi.Refused,
            ConnectResult.NO_PERMISSION.name to PairingUi.Failed(PairingProblem.NO_PERMISSION),
            ConnectResult.NO_NETWORK.name to PairingUi.Failed(PairingProblem.NO_NETWORK),
            ConnectResult.FAILED.name to PairingUi.Failed(PairingProblem.CONNECTION),
            "NEWER" to PairingUi.Failed(PairingProblem.CONNECTION),
            null to PairingUi.Failed(PairingProblem.CONNECTION),
        ).entries.forEachIndexed { index, (answer, expected) ->
            core.connection = answer
            session.connectTo("x", "192.0.2.7")
            eventually { core.calls.count { it == "connect:x:192.0.2.7" } == index + 1 }
            session.pairing.await { it == expected }
            session.cancel()
            session.pairing.await { it == PairingUi.Idle }
        }
    }

    @Test
    fun `every answer to a removal has its own screen`() {
        val session = signIn()
        mapOf(
            GroupResult.DONE.name to PairingUi.Idle,
            GroupResult.REFUSED.name to PairingUi.Refused,
            GroupResult.FAILED.name to PairingUi.NotRemoved,
            "NEWER" to PairingUi.NotRemoved,
            null to PairingUi.NotRemoved,
        ).entries.forEachIndexed { index, (answer, expected) ->
            core.removal = answer
            session.remove("x")
            eventually { core.calls.count { it == "remove:s1:x" } == index + 1 }
            session.pairing.await { it == expected }
        }
        core.isDead = true
        session.cancel()
        session.pairing.await { it == PairingUi.Idle }
        session.remove("x")
        session.pairing.await { it == PairingUi.NotRemoved }
    }

    @Test
    fun `a station is forgotten and the key replaced, and every answer has its own screen`() {
        val session = signIn()
        listOf(
            Triple(GroupResult.DONE.name, PairingUi.Idle, PairingUi.KeyReplaced),
            Triple(GroupResult.REFUSED.name, PairingUi.Refused, PairingUi.Refused),
            Triple(GroupResult.FAILED.name, PairingUi.NotRemoved, PairingUi.KeyNotReplaced),
            Triple(null, PairingUi.NotRemoved, PairingUi.KeyNotReplaced),
        ).forEachIndexed { index, (answer, forgotten, replaced) ->
            core.removal = answer
            session.forget("x")
            eventually { core.calls.count { it == "forget:s1:x" } == index + 1 }
            session.pairing.await { it == forgotten }
            session.replaceKey()
            eventually { core.calls.count { it == "key:s1" } == index + 1 }
            session.pairing.await { it == replaced }
        }
    }

    @Test
    fun `the cloud is turned on and off, and a failure is shown`() {
        val session = signIn()
        listOf(
            GroupResult.DONE.name to PairingUi.Idle,
            GroupResult.REFUSED.name to PairingUi.Refused,
            GroupResult.FAILED.name to PairingUi.CloudNotSwitched,
            null to PairingUi.CloudNotSwitched,
        ).forEachIndexed { index, (answer, expected) ->
            core.removal = answer
            session.useCloud(index % 2 == 0)
            eventually { core.calls.count { it.startsWith("cloud:s1:") } == index + 1 }
            session.pairing.await { it == expected }
        }
        assertEquals(listOf("cloud:s1:true", "cloud:s1:false"), core.calls.filter { it.startsWith("cloud") }.take(2))
    }

    @Test
    fun `a late state of an ended pairing does not hide a removal`() {
        val session = signIn()
        val late = PairingParcel().apply { stage = "IDLE" }
        core.removal = GroupResult.FAILED.name
        var shown: PairingUi? = null
        core.duringRemoval = {
            core.privateCallback.onPairing("s1", late)
            shown = session.pairing.value
        }
        session.remove("x")
        session.pairing.await { it == PairingUi.NotRemoved }
        assertEquals(PairingUi.Removing, shown)
        core.privateCallback.onPairing("s1", late)
        assertEquals(PairingUi.NotRemoved, session.pairing.value)

        session.cancel()
        session.pairing.await { it == PairingUi.Idle }
        core.privateCallback.onPairing("s1", PairingParcel().apply { stage = "PREPARING" })
        assertEquals(PairingUi.Preparing, session.pairing.value)
    }

    @Test
    fun `only the own session shows a pairing`() {
        val session = signIn()
        val parcel = PairingParcel().apply { stage = "DONE" }
        core.privateCallback.onPairing("old", parcel)
        assertEquals(PairingUi.Idle, session.pairing.value)
        core.privateCallback.onPairing("s1", parcel)
        assertEquals(PairingUi.Done, session.pairing.value)
        core.privateCallback.onSessionEnded("IDLE")
        core.privateCallback.onPairing("s1", PairingParcel().apply { stage = "IDLE" })
        assertNull(access.session.value)
        assertEquals(PairingUi.Done, session.pairing.value)
    }

    @Test
    fun `the devices need a confirmation of their own`() {
        val model = AccessViewModel(access) { null }
        val visible = scope.launch { model.openWhenConfirmed() }
        model.onOutcome(checkNotNull(model.request.await { it != null }), AuthOutcome.Confirmed(AuthMethod.DEVICE_CREDENTIAL))
        model.ui.await { it == AccessUi.Open }
        model.openDevices()
        assertEquals(AccessUi.Confirming, model.ui.value)
        assertNull(access.session.value)
        eventually { "begin:true" in core.calls }
        assertEquals("begin:false", core.calls.first())
        assertEquals(PrivateArea.DEVICES, model.area.value)
        visible.cancel()
    }

    @Test
    fun `the diary opens from the devices and disappears with the session`() {
        val model = AccessViewModel(access) { null }
        val visible = scope.launch { model.openWhenConfirmed() }
        model.onOutcome(checkNotNull(model.request.await { it != null }), AuthOutcome.Confirmed(AuthMethod.DEVICE_CREDENTIAL))
        model.ui.await { it == AccessUi.Open }

        model.openDiary()
        assertEquals(PrivateArea.DIARY, model.area.value)
        model.diary.ui.await { it == DiaryUi.Unavailable }
        assertTrue("diary:s1" in core.calls)
        model.closeDiary()
        assertEquals(PrivateArea.DEVICES, model.area.value)
        assertEquals(DiaryUi.Loading, model.diary.ui.value)

        model.openDiary()
        model.diary.ui.await { it == DiaryUi.Unavailable }
        model.hidden()
        assertEquals(DiaryUi.Loading, model.diary.ui.value)
        assertEquals(AccessUi.Closed, model.ui.value)
        visible.cancel()
    }

    @Test
    fun `the alarms of a station are changed after a managing confirmation`() {
        val model = AccessViewModel(access) { null }
        val visible = scope.launch { model.openWhenConfirmed() }
        val first = checkNotNull(model.request.await { it != null })
        model.onOutcome(first, AuthOutcome.Confirmed(AuthMethod.DEVICE_CREDENTIAL))
        model.ui.await { it == AccessUi.Open }
        val session = checkNotNull(access.session.value)
        core.privateCallback.onSchedule("s1", schedule().apply { canEdit = false })
        assertEquals(false, checkNotNull(session.schedule.value).canEdit)
        model.unlockEditing()
        assertNull(access.session.value)
        eventually { "begin:true" in core.calls }
        assertEquals(PrivateArea.ALARMS, model.area.value)
        visible.cancel()
    }

    @Test
    fun `every state of the pairing has a counterpart on the screen`() {
        fun ui(name: String, change: PairingParcel.() -> Unit = {}) = PairingParcel().apply { stage = name }.apply(change).toUi()
        val shown = PairingStage.entries.associateWith { ui(it.name) }
        assertEquals(PairingStage.entries.size, shown.values.map { it::class }.toSet().size)
        PairingProblem.entries.forEach { problem ->
            assertEquals(PairingUi.Failed(problem), ui("FAILED") { this.problem = problem.name })
        }
        // A defect must not look like a success.
        assertEquals(PairingUi.Failed(PairingProblem.INCOMPATIBLE), ui("NEWER"))
        assertEquals(PairingUi.Inviting("", 0, 0, "WM1:x"), ui("INVITING") { code = "WM1:x" })
        val comparing = ui("COMPARING") {
            stationKey = arrayOf("a")
            phoneKey = arrayOf("b")
            role = "OFFICE"
            rights = arrayOf("CONTROL_ACTIVE")
            leavesGroup = true
        }
        val keys = Check.Keys(listOf("a"), listOf("b"))
        assertEquals(
            PairingUi.Comparing(keys, StationRole.OFFICE, true, null, replacesMember = false, leavesGroup = true, isConfirmed = false),
            comparing,
        )
        assertEquals(Check.Code("01234567"), (ui("COMPARING") { digits = "01234567" } as PairingUi.Comparing).check)
    }

    @Test
    fun `without a grant the private screen stays closed`() {
        core.sessionId = null
        val model = AccessViewModel(access) { null }
        val request = checkNotNull(model.request.await { it != null })
        scope.launch { model.openWhenConfirmed() }
        model.onOutcome(request, AuthOutcome.Confirmed(AuthMethod.DEVICE_CREDENTIAL))

        model.ui.await { it == AccessUi.Refused(AccessProblem.UNAVAILABLE) }
        assertNull(model.session.value)
    }
}
