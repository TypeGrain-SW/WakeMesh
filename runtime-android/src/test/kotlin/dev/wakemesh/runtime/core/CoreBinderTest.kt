package dev.wakemesh.runtime.core

import android.os.Binder
import android.os.DeadObjectException
import android.os.IBinder
import dev.wakemesh.runtime.core.ipc.AlarmParcel
import dev.wakemesh.runtime.core.ipc.CoreBinder
import dev.wakemesh.runtime.core.ipc.IPrivateCallback
import dev.wakemesh.runtime.core.ipc.IPrivateChannel
import dev.wakemesh.runtime.core.ipc.IPublicCallback
import dev.wakemesh.runtime.core.ipc.PublicStateParcel
import dev.wakemesh.runtime.core.ipc.ScheduleParcel
import dev.wakemesh.runtime.storage.at
import java.io.File
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/** `Binder.getCallingUid()` of the stubbed platform. */
private const val STUB_UID = 0

private class ClientProcess : Binder() {
    val watchers = mutableListOf<IBinder.DeathRecipient>()

    override fun linkToDeath(recipient: IBinder.DeathRecipient, flags: Int) {
        watchers += recipient
    }

    fun die() = watchers.forEach { it.binderDied() }
}

private class PublicScreen(private val process: ClientProcess) : IPublicCallback.Default() {
    val states = mutableListOf<PublicStateParcel>()
    var isDead = false

    override fun onState(state: PublicStateParcel) {
        if (isDead) throw DeadObjectException()
        states += state
    }

    override fun asBinder(): IBinder = process
}

private class PrivateScreen(private val process: ClientProcess) : IPrivateCallback.Default() {
    val schedules = mutableListOf<Pair<String, ScheduleParcel>>()
    val ends = mutableListOf<String>()

    override fun onSchedule(sessionId: String, schedule: ScheduleParcel) {
        schedules += sessionId to schedule
    }

    override fun onSessionEnded(reason: String) {
        ends += reason
    }

    override fun asBinder(): IBinder = process
}

class CoreBinderTest {
    @TempDir
    lateinit var directory: File

    private val process = ClientProcess()

    private fun onDevice(ownUid: Int = STUB_UID, test: suspend TestScope.(CoreDevice, CoreBinder) -> Unit) = runTest {
        val device = CoreDevice(this, directory, ownUid = ownUid)
        device.core.refresh()
        test(device, CoreBinder(device.hub))
    }

    private fun IPrivateChannel.signIn(): String =
        checkNotNull(finishAuth(checkNotNull(beginAuth(false)), "DEVICE_CREDENTIAL"))

    @Test
    fun `the caller is taken from Binder and a foreign one is refused`() = onDevice(ownUid = 10_123) { _, binder ->
        assertThrows(SecurityException::class.java) { binder.openPublic(PublicScreen(process)) }
        assertThrows(SecurityException::class.java) { binder.openPrivate(PrivateScreen(process)) }
    }

    @Test
    fun `an alarm is saved, skipped and removed through the binder`() = onDevice { device, binder ->
        val screen = PrivateScreen(process)
        val channel = binder.openPrivate(screen)
        val session = channel.signIn()
        val edit = screen.schedules.last().second.let { schedule ->
            AlarmParcel().apply {
                enabled = true
                minuteOfDay = 7 * 60
                isoDays = intArrayOf(1, 2, 3, 4, 5, 6, 7)
                targetIds = arrayOf(schedule.selfId)
                targetOffsetsSec = intArrayOf(0)
                homeOnlyIds = arrayOf(schedule.selfId)
                snoozeSec = 600
                label = "Private name"
            }
        }

        assertEquals("SAVED", channel.save(session, edit))
        val saved = screen.schedules.last().second.alarms.single()
        assertEquals("ARMED", saved.targets.single().armed)
        assertEquals(listOf(saved.targets.single().deviceId), saved.alarm.homeOnlyIds.toList())
        assertEquals("SAVED", channel.setAway(session, "2027-01-06"))
        assertEquals(at("2027-01-06T00:00"), screen.schedules.last().second.awayUntilUtcMs)
        assertTrue(screen.schedules.last().second.alarms.single().targets.single().isSilent)
        assertEquals("SAVED", channel.setAway(session, null))
        assertEquals(-1, screen.schedules.last().second.awayUntilUtcMs)
        assertEquals("SAVED", channel.skip(session, saved.alarm.alarmId, saved.nextDate, true))
        assertEquals(at("2027-01-05T07:00"), device.nextTimer)
        assertEquals("CONFLICT", channel.remove(session, saved.alarm.alarmId, 7))
        val revision = screen.schedules.last().second.alarms.single().alarm.baseRevision
        assertEquals("SAVED", channel.remove(session, saved.alarm.alarmId, revision))
        assertNull(device.nextTimer)
    }

    @Test
    fun `garbage is refused without an exception`() = onDevice { _, binder ->
        val private = binder.openPrivate(PrivateScreen(process))
        val public = binder.openPublic(PublicScreen(process))
        val session = private.signIn()

        assertEquals("FAILED", public.act(null, "STOP"))
        assertEquals("FAILED", public.act("token", "DELETE_ALL"))
        assertEquals("STALE", public.act("token", "STOP"))
        assertEquals("SESSION_ENDED", private.save(null, null))
        assertEquals("INVALID", private.save(session, null))
        assertEquals("INVALID", private.skip(session, "alarm", "tomorrow", true))
        assertEquals("INVALID", private.setAway(session, "tomorrow"))
        assertNull(private.finishAuth("unknown", "DEVICE_CREDENTIAL"))
        assertNull(private.finishAuth(checkNotNull(private.beginAuth(false)), "TRUST_ME"))
        assertNull(private.finishAuth(checkNotNull(private.beginAuth(false)), "BIOMETRIC_WEAK"))
    }

    @Test
    fun `the death of the UI process closes its session and subscriptions`() = onDevice { device, binder ->
        val screen = PrivateScreen(process)
        val public = PublicScreen(process)
        val channel = binder.openPrivate(screen)
        binder.openPublic(public)
        val session = channel.signIn()

        process.die()
        val seen = screen.schedules.size to public.states.size
        device.advanceTo("2027-01-04T07:00")
        device.facts = PlatformFacts(batteryPercent = 5)
        device.core.refresh()

        assertEquals(seen, screen.schedules.size to public.states.size)
        assertEquals("SESSION_ENDED", channel.remove(session, "alarm", 1))
    }

    @Test
    fun `a failed callback closes the subscription`() = onDevice { device, binder ->
        val public = PublicScreen(process)
        binder.openPublic(public)
        val seen = public.states.size
        assertTrue(seen > 0)

        public.isDead = true
        device.facts = PlatformFacts(batteryPercent = 5)
        device.core.refresh()
        public.isDead = false
        device.facts = PlatformFacts(batteryPercent = 6)
        device.core.refresh()
        assertEquals(seen, public.states.size)
    }
}
