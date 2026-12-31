package dev.wakemesh.runtime.core

import dev.wakemesh.domain.model.AlarmId
import dev.wakemesh.domain.model.DeviceId
import dev.wakemesh.domain.model.Effect
import dev.wakemesh.domain.model.EffectId
import dev.wakemesh.domain.model.EffectVersion
import dev.wakemesh.domain.model.Input
import dev.wakemesh.domain.model.MessageId
import dev.wakemesh.domain.model.Outbound
import dev.wakemesh.domain.model.Phase
import dev.wakemesh.domain.model.ReconcileReason
import dev.wakemesh.domain.model.TriggerPurpose
import dev.wakemesh.domain.publicapi.PublicAction
import dev.wakemesh.domain.publicapi.PublicActionResult
import dev.wakemesh.domain.publicapi.PublicMode
import dev.wakemesh.domain.publicapi.PublicReadiness
import dev.wakemesh.runtime.receiver.WakeSource
import dev.wakemesh.runtime.scheduling.FakeAudio
import dev.wakemesh.runtime.scheduling.RingWatchdog
import dev.wakemesh.runtime.security.OWN_UID
import dev.wakemesh.runtime.storage.B
import dev.wakemesh.runtime.storage.LoadResult
import dev.wakemesh.runtime.storage.MemoryStore
import dev.wakemesh.runtime.storage.P
import dev.wakemesh.runtime.storage.at
import dev.wakemesh.runtime.storage.emptyState
import java.io.File
import java.time.LocalDate
import java.time.LocalTime
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

@OptIn(ExperimentalCoroutinesApi::class)
class NodeCoreTest {
    @TempDir
    lateinit var directory: File

    private fun onDevice(start: String = "2027-01-04T06:00", test: suspend TestScope.(CoreDevice) -> Unit) =
        runTest { test(CoreDevice(this, directory, start).also { it.core.refresh() }) }

    private suspend fun CoreDevice.ringing(): CoreDevice {
        assertEquals(EditResult.SAVED, save(daily(this)))
        advanceTo("2027-01-04T07:00")
        return this
    }

    private suspend fun CoreDevice.press(action: PublicAction): PublicActionResult {
        val client = hub.openPublic(OWN_UID) {}
        return client.act(OWN_UID, checkNotNull(public.station.ringing).token, action)
    }

    @Test
    fun `the first start creates a household of one node with its own identity`() = onDevice {
        assertEquals(setOf(it.state.self), it.state.household.members)
        assertEquals(it.state.self, it.state.household.ownerId)
        assertEquals(it.state, it.memory.saved().state)
        assertEquals(PublicMode.AMBIENT, it.public.station.mode)
        assertEquals(PublicReadiness.NOTHING_PLANNED, it.public.station.readiness)

        val identity = it.state.self
        it.restartProcess()
        it.core.refresh()
        assertEquals(identity, it.state.self)
    }

    @Test
    fun `a saved alarm is armed by a confirmed timer and rings`() = onDevice {
        it.save(daily(it))

        assertEquals(at("2027-01-04T07:00"), it.alarms.timers.values.min())
        assertEquals(at("2027-01-04T07:00"), it.nextTimer)
        it.advanceTo("2027-01-04T07:00")
        assertEquals(PublicMode.RINGING, it.public.station.mode)
        assertEquals(setOf(it.occurrence("2027-01-04")), it.playing)
    }

    @Test
    fun `stop from the public channel ends the sound and leaves tomorrow`() = onDevice {
        it.ringing()

        assertEquals(PublicActionResult.APPLIED, it.press(PublicAction.STOP))
        assertTrue(it.playing.isEmpty())
        assertEquals(PublicMode.AMBIENT, it.public.station.mode)
        assertEquals(at("2027-01-05T07:00"), it.nextTimer)
    }

    @Test
    fun `snooze moves the ring and a stale button does nothing`() = onDevice {
        it.ringing()
        val client = it.hub.openPublic(OWN_UID) {}
        val token = checkNotNull(it.public.station.ringing).token

        assertEquals(PublicActionResult.APPLIED, client.act(OWN_UID, token, PublicAction.SNOOZE))
        assertEquals(PublicMode.SNOOZED, it.public.station.mode)
        assertEquals(PublicActionResult.STALE, client.act(OWN_UID, token, PublicAction.STOP))
        it.advanceTo("2027-01-04T07:10")
        assertEquals(PublicMode.RINGING, it.public.station.mode)
        assertNotEquals(token, it.public.station.ringing?.token)
    }

    @Test
    fun `parallel inputs are handled one after another without a lost change`() = onDevice { device ->
        val ui = PrivateUi(device)
        val before = device.memory.saved().sequence

        val results = (0 until 20).map { minute ->
            async { ui.edit(daily(device, "08:%02d".format(minute))) }
        }.awaitAll()

        assertEquals(List(20) { EditResult.SAVED }, results)
        assertEquals(20, device.state.alarms.size)
        assertEquals(device.state, device.memory.saved().state)
        assertTrue(device.memory.saved().sequence >= before + 20)
    }

    @Test
    fun `a crash between the commit and the sound is repaired by the next start`() = onDevice {
        it.save(daily(it))
        it.audio = DyingAudio()
        assertThrows(IllegalStateException::class.java) { runBlocking { it.advanceTo("2027-01-04T07:00") } }
        assertEquals(Phase.RINGING, it.memory.saved().state.occurrences.getValue(it.occurrence("2027-01-04")).phase)

        it.restartProcess()
        // The service may not start from the background here, so an exact alarm finishes the work.
        it.core.start()
        testScheduler.advanceTimeBy(2_000)
        testScheduler.runCurrent()
        assertTrue(it.playing.isEmpty())
        it.advanceTo("2027-01-04T07:00:05")
        assertEquals(setOf(it.occurrence("2027-01-04")), it.playing)
        assertEquals(1, (it.audio as FakeAudio).starts.size)
    }

    @Test
    fun `the timer that starts a dead process may start the sound at once`() = onDevice {
        it.save(daily(it))
        it.restartProcess()

        it.advanceTo("2027-01-04T07:00")
        assertEquals(setOf(it.occurrence("2027-01-04")), it.playing)
    }

    /** The same calls as in CoreProcess: the notification client, the sticky battery broadcast and the start. */
    @Test
    fun `nothing inside a cold process opens the node before the exact alarm that has started it`() = onDevice {
        it.save(daily(it))
        val timer = it.alarms.timers.minByOrNull { entry -> entry.value }!!.key
        it.killProcess()
        it.clock.advanceTo(at("2027-01-04T07:00"))
        it.startProcess()
        it.hub.openPublic(OWN_UID) {}
        it.core.refreshIfOpen()
        it.core.start()
        assertNull(it.core.publicState.value)

        it.fire(timer)
        assertEquals(listOf(WakeSource.EXACT_ALARM), it.soundSources)
        assertEquals(setOf(it.occurrence("2027-01-04")), it.playing)
        val check = it.alarms.ringTimers().entries.single { entry -> entry.key.purpose == TriggerPurpose.CHECK }
        assertEquals(it.clock.utcMs + RingWatchdog.PERIOD_MS, check.value, "only the watchdog, no relaunch")
    }

    @Test
    fun `the locked node rings from the plan and the unlock merges the stop`() = onDevice {
        it.save(daily(it))
        it.boot()
        val opened = it.mainOpened

        assertEquals(PublicReadiness.READY, it.public.station.readiness)
        it.advanceTo("2027-01-04T07:00")
        val ring = it.occurrence("2027-01-04")
        assertEquals(setOf(ring), it.playing)
        assertEquals(PublicActionResult.APPLIED, it.press(PublicAction.STOP))
        assertEquals(opened, it.mainOpened, "the main storage must stay closed before the unlock")

        it.unlocked = true
        it.core.onUserUnlocked()
        assertEquals(Phase.DISMISSED, it.phase(ring))
        assertEquals(Phase.DISMISSED, it.memory.saved().state.occurrences.getValue(ring).phase)
        assertEquals("Private name", it.onlyAlarm().spec?.privateLabel)
        it.advanceTo("2027-01-04T07:30")
        assertTrue(it.playing.isEmpty())
    }

    @Test
    fun `the unlock during a ring does not start it again`() = onDevice {
        it.save(daily(it))
        it.boot()
        it.advanceTo("2027-01-04T07:00")
        it.unlocked = true

        it.core.onUserUnlocked()
        it.broadcast("android.intent.action.BOOT_COMPLETED")
        assertEquals(PublicMode.RINGING, it.public.station.mode)
        assertEquals(1, (it.audio as FakeAudio).starts.size)
    }

    @Test
    fun `an edit before the first unlock is refused`() = onDevice {
        it.save(daily(it))
        it.boot()

        val timers = it.alarms.timers.toMap()
        assertEquals(EditResult.FAILED, it.save(daily(it, "09:00")))
        assertEquals(timers, it.alarms.timers)
    }

    @Test
    fun `a node that was never opened does not claim to be ready before the first unlock`() = runTest {
        val device = CoreDevice(this, directory).also { it.unlocked = false }

        device.core.refresh()
        assertEquals(PublicReadiness.UNKNOWN, device.public.station.readiness)
        assertEquals(0, device.mainOpened)

        device.unlocked = true
        device.core.onUserUnlocked()
        assertEquals(1, device.mainOpened)
        assertEquals(EditResult.SAVED, device.save(daily(device)))
        assertEquals(PublicReadiness.READY, device.public.station.readiness)
    }

    @Test
    fun `an unreadable database keeps ringing from the plan copy and is not replaced`() = onDevice {
        it.save(daily(it))
        it.store.unreadable = true
        it.restartProcess()
        it.core.refresh()

        assertEquals(PublicReadiness.NOT_READY, it.public.station.readiness)
        assertEquals(EditResult.FAILED, it.save(daily(it, "09:00")))
        it.advanceTo("2027-01-04T07:00")
        assertEquals(setOf(it.occurrence("2027-01-04")), it.playing)
        assertEquals(PublicActionResult.APPLIED, it.press(PublicAction.STOP))

        it.store.unreadable = false
        it.restartProcess()
        it.core.refresh()
        assertEquals(Phase.DISMISSED, it.phase(it.occurrence("2027-01-04")))
    }

    @Test
    fun `a lost database is not taken for a new node`() = onDevice {
        it.save(daily(it))
        it.store = BreakableStore(MemoryStore())
        it.restartProcess()
        it.core.refresh()

        assertEquals(PublicReadiness.NOT_READY, it.public.station.readiness)
        assertEquals(LoadResult.Empty, it.store.load(), "the loss must stay visible")
        it.advanceTo("2027-01-04T07:00")
        assertEquals(1, it.playing.size)
    }

    @Test
    fun `without any plan the fired timer itself rings`() = onDevice {
        it.save(daily(it))
        val uri = it.alarms.timers.minByOrNull { timer -> timer.value }!!.key
        val ring = it.occurrence("2027-01-04")
        it.store.unreadable = true
        File(directory, "plan").writeBytes(byteArrayOf(1))
        File(directory, "plan.bak").delete()
        it.restartProcess()
        it.clock.advanceTo(at("2027-01-04T07:00"))

        it.fire(uri)
        assertEquals(setOf(ring), it.playing)
        assertEquals(PublicReadiness.NOT_READY, it.public.station.readiness)
        assertEquals(PublicActionResult.APPLIED, it.press(PublicAction.STOP))
        assertTrue(it.playing.isEmpty())
    }

    @Test
    fun `a database that returns during an emergency ring neither cuts nor doubles it`() = onDevice {
        it.save(daily(it))
        val uri = it.alarms.timers.minByOrNull { timer -> timer.value }!!.key
        val ring = it.occurrence("2027-01-04")
        it.store.unreadable = true
        File(directory, "plan").writeBytes(byteArrayOf(1))
        File(directory, "plan.bak").delete()
        it.restartProcess()
        it.clock.advanceTo(at("2027-01-04T07:00"))
        it.fire(uri)
        assertEquals(setOf(ring), it.playing)

        it.store.unreadable = false
        it.core.reconcilePeriodically()
        assertEquals(setOf(ring), it.playing)
        assertEquals(1, (it.audio as FakeAudio).starts.size)
        assertEquals(Phase.RINGING, it.phase(ring))
        assertEquals(PublicReadiness.READY, it.public.station.readiness)
        assertEquals(PublicActionResult.APPLIED, it.press(PublicAction.STOP))
        assertTrue(it.playing.isEmpty())

        it.advanceTo("2027-01-05T07:00")
        assertEquals(setOf(it.occurrence("2027-01-05")), it.playing, "the schedule goes on")
    }

    @Test
    fun `a full disk refuses edits but neither the ring nor the stop`() = onDevice {
        it.save(daily(it))
        it.memory.failWrites = true

        assertEquals(EditResult.FAILED, it.save(daily(it, "09:00")))
        assertEquals(1, it.state.alarms.size)
        assertEquals(PublicReadiness.NOT_READY, it.public.station.readiness)
        it.advanceTo("2027-01-04T07:00")
        assertEquals(1, it.playing.size)
        it.press(PublicAction.STOP)
        assertTrue(it.playing.isEmpty())

        it.memory.failWrites = false
        it.core.reconcilePeriodically()
        assertEquals(PublicReadiness.READY, it.public.station.readiness)
        assertEquals(it.state, it.memory.saved().state)
    }

    @Test
    fun `an edited alarm moves its timer and an outdated edit is a conflict`() = onDevice {
        it.save(daily(it))
        val id = it.onlyAlarm().alarmId.value

        assertEquals(EditResult.SAVED, it.save(daily(it, "08:30", id, base = 1)))
        assertEquals(EditResult.CONFLICT, it.save(daily(it, "09:30", id, base = 1)))
        assertEquals(at("2027-01-04T08:30"), it.alarms.timers.values.min())
    }

    @Test
    fun `disabling and deleting remove every timer`() = onDevice {
        it.save(daily(it))
        val id = it.onlyAlarm().alarmId.value

        assertEquals(EditResult.SAVED, it.save(daily(it, alarmId = id, base = 1, enabled = false)))
        assertTrue(it.alarms.timers.isEmpty())
        assertNull(it.nextTimer)
        assertEquals(EditResult.SAVED, it.save(daily(it, alarmId = id, base = 2)))
        assertFalse(it.alarms.timers.isEmpty())
        assertEquals(EditResult.CONFLICT, it.save(AlarmEdit.Remove(id, 2)))
        assertEquals(EditResult.SAVED, it.save(AlarmEdit.Remove(id, 3)))
        assertTrue(it.alarms.timers.isEmpty())
    }

    @Test
    fun `a skipped date does not ring and can be returned`() = onDevice {
        it.save(daily(it))
        val id = it.onlyAlarm().alarmId.value
        val date = LocalDate.parse("2027-01-04")

        assertEquals(EditResult.SAVED, it.save(AlarmEdit.Skip(id, date, skip = true)))
        assertEquals(at("2027-01-05T07:00"), it.nextTimer)
        assertEquals(EditResult.SAVED, it.save(AlarmEdit.Skip(id, date, skip = false)))
        assertEquals(at("2027-01-04T07:00"), it.nextTimer)
    }

    @Test
    fun `too many skipped dates are refused with their own answer`() = onDevice {
        it.save(daily(it))
        val id = it.onlyAlarm().alarmId.value
        val first = LocalDate.parse("2027-01-05")

        val results = (0L..20L).map { day -> it.save(AlarmEdit.Skip(id, first.plusDays(day), skip = true)) }
        assertEquals(EditResult.SAVED, results.first())
        assertEquals(EditResult.SKIP_LIMIT, results.last())
    }

    @Test
    fun `a one-shot that has rung today is saved with a later time and rings again`() = onDevice {
        val today = LocalDate.parse("2027-01-04")
        val once = daily(it).copy(weekdays = emptySet(), oneShotDate = today)
        assertEquals(EditResult.SAVED, it.save(once))
        val id = it.onlyAlarm().alarmId.value
        it.advanceTo("2027-01-04T07:00")
        it.press(PublicAction.STOP)

        val later = once.copy(alarmId = id, baseRevision = 1, time = LocalTime.of(9, 0))
        assertEquals(EditResult.IN_PAST, it.save(later.copy(time = LocalTime.of(6, 30))))
        assertEquals(EditResult.SAVED, it.save(later))
        assertEquals(at("2027-01-04T09:00"), it.alarms.timers.values.single())
        assertEquals(at("2027-01-04T09:00"), it.nextTimer)

        it.restartProcess()
        it.advanceTo("2027-01-04T09:00")
        assertEquals(setOf(it.occurrence("2027-01-04")), it.playing)
        assertEquals(PublicActionResult.APPLIED, it.press(PublicAction.STOP))
        val renamed = later.copy(baseRevision = 2, label = "Other name")
        assertEquals(EditResult.IN_PAST, it.save(renamed))
        assertTrue(it.playing.isEmpty() && it.alarms.timers.isEmpty())
    }

    @Test
    fun `a stop before the unlock ends the moved ring too`() = onDevice {
        val today = LocalDate.parse("2027-01-04")
        it.save(daily(it).copy(weekdays = emptySet(), oneShotDate = today))
        val id = it.onlyAlarm().alarmId.value
        it.advanceTo("2027-01-04T07:00")
        it.press(PublicAction.STOP)
        it.save(daily(it, "09:00", id, base = 1).copy(weekdays = emptySet(), oneShotDate = today))

        it.boot()
        it.advanceTo("2027-01-04T09:00")
        assertEquals(setOf(it.occurrence("2027-01-04")), it.playing)
        it.press(PublicAction.STOP)
        it.unlocked = true
        it.core.onUserUnlocked()
        assertEquals(Phase.DISMISSED, it.phase(it.occurrence("2027-01-04")))
        it.advanceTo("2027-01-04T10:00")
        assertTrue(it.playing.isEmpty())
    }

    @Test
    fun `values out of range are refused before the engine`() = onDevice {
        assertEquals(EditResult.INVALID, it.save(daily(it).copy(snoozeSec = 0)))
        assertEquals(EditResult.INVALID, it.save(daily(it).copy(offsetsSec = emptyMap())))
        assertEquals(EditResult.INVALID, it.save(daily(it).copy(offsetsSec = mapOf("stranger" to 0))))
        assertEquals(EditResult.INVALID, it.save(daily(it).copy(label = "x".repeat(500))))
        assertTrue(it.state.alarms.isEmpty())
    }

    @Test
    fun `lost exact alarms are visible and a returned permission arms again`() = onDevice {
        it.save(daily(it))
        it.alarms.allowed = false
        it.alarms.timers.clear()
        it.facts = PlatformFacts(exactAlarms = false)
        it.restartProcess()
        it.core.refresh()
        assertEquals(PublicReadiness.NOT_READY, it.public.station.readiness)
        assertEquals(Phase.DEGRADED, it.phase(it.occurrence("2027-01-04")))

        it.alarms.allowed = true
        it.facts = PlatformFacts()
        it.core.refresh()
        assertEquals(Phase.ARMED, it.phase(it.occurrence("2027-01-04")))
        assertEquals(PublicReadiness.READY, it.public.station.readiness)
    }

    @Test
    fun `muted alarms are visible and stay armed`() = onDevice {
        it.save(daily(it))
        it.facts = PlatformFacts(audible = false)
        it.core.refresh()
        assertEquals(PublicReadiness.NOT_READY, it.public.station.readiness)
        assertEquals(Phase.ARMED, it.phase(it.occurrence("2027-01-04")))

        it.facts = PlatformFacts()
        it.core.refresh()
        assertEquals(PublicReadiness.READY, it.public.station.readiness)
    }

    @Test
    fun `the process reconciles every hour while it lives`() = onDevice {
        it.save(daily(it))
        it.restartProcess()
        it.core.start()
        advanceTimeBy(2_000)
        val before = it.memory.saved().sequence

        advanceTimeBy(NodeCore.PERIOD_MS + 1)
        assertTrue(it.memory.saved().sequence > before)
    }

    @Test
    fun `nothing is forgotten right after a boot with a wrong clock`() = onDevice {
        it.ringing()
        it.press(PublicAction.STOP)
        val ring = it.occurrence("2027-01-04")
        it.boot(isUnlocked = true)
        val real = it.clock.utcMs
        it.clock.utcMs = real + 400L * 24 * 3_600_000

        it.core.reconcilePeriodically()
        it.clock.utcMs = real
        it.broadcast("android.intent.action.TIME_SET")
        assertEquals(Phase.DISMISSED, it.phase(ring))
        assertTrue(it.playing.isEmpty())
    }

    @Test
    fun `one node keeps no messages`() = onDevice {
        it.ringing()
        it.press(PublicAction.STOP)
        it.save(daily(it, "08:00", it.onlyAlarm().alarmId.value, base = 1))

        assertTrue(it.outbox.entries().isEmpty())
        assertTrue(it.state.pendingEffects.isEmpty())
    }

    @Test
    fun `the core remembers that another station may still ring`() = runTest {
        val device = CoreDevice(this, directory)
        device.memory.create(emptyState(P))
        device.core.refresh()
        val both = daily(device).copy(offsetsSec = mapOf(P.value to 0, B.value to 0))
        assertEquals(EditResult.SAVED, device.save(both))
        device.advanceTo("2027-01-04T07:00")
        assertFalse(device.public.otherStationMayRing)

        assertEquals(PublicActionResult.APPLIED_PARTIAL_DELIVERY, device.press(PublicAction.STOP))
        assertTrue(device.public.otherStationMayRing)
        device.restartProcess()
        device.core.refresh()
        assertTrue(device.public.otherStationMayRing, "a restart must not hide the risk")

        device.advanceTo("2027-01-04T09:30")
        device.core.refresh()
        assertFalse(device.public.otherStationMayRing)
    }

    @Test
    fun `messages for removed members are dropped`() = onDevice {
        val stranger = DeviceId("gone")
        val message = MessageId("m")
        val id = EffectId("e")
        val version = EffectVersion(0, 0, 0)
        it.outbox.enqueue(
            Effect.Broadcast(id, version, message, setOf(stranger), Outbound.Delete(AlarmId("a"), 1)),
            it.clock.utcMs,
        )

        it.core.submit(Input.Reconcile(ReconcileReason.PERIODIC), WakeSource.SYSTEM)
        assertTrue(it.outbox.entries().isEmpty())
    }

    @Test
    fun `an unknown timer of a removed alarm changes nothing`() = onDevice {
        it.save(daily(it))
        val uri = it.alarms.timers.keys.first()
        it.save(AlarmEdit.Remove(it.onlyAlarm().alarmId.value, 1))

        it.fire(uri)
        assertTrue(it.playing.isEmpty())
    }
}
