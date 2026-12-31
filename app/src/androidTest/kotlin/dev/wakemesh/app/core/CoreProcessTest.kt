package dev.wakemesh.app.core

import android.app.AlarmManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ComponentInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.view.WindowManager
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import dev.wakemesh.app.MainActivity
import dev.wakemesh.app.PrivateActivity
import dev.wakemesh.app.RingActivity
import dev.wakemesh.app.ui.schedule.ArmedState
import dev.wakemesh.app.ui.schedule.RiskState
import dev.wakemesh.domain.publicapi.PublicActionResult
import dev.wakemesh.domain.publicapi.PublicMode
import dev.wakemesh.domain.publicapi.PublicReadiness
import dev.wakemesh.runtime.audio.AlarmPlaybackService
import dev.wakemesh.runtime.core.CoreService
import dev.wakemesh.runtime.core.EditResult
import dev.wakemesh.runtime.core.ReadinessIssue
import dev.wakemesh.runtime.core.RingActionReceiver
import dev.wakemesh.runtime.receiver.AlarmTriggerReceiver
import dev.wakemesh.runtime.receiver.SystemEventReceiver
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/**
 * T06-T11 and T18 as far as one installed application can check them by itself. A reboot before the first
 * unlock (T08), Force Stop and the revoking of permissions (T07) kill the test process, so they are manual.
 */
class CoreProcessTest {
    @get:Rule
    val station = StationOnDevice()

    private val context get() = station.context
    private val canArm get() = checkNotNull(context.getSystemService(AlarmManager::class.java)).canScheduleExactAlarms()

    @Test
    fun theUiProcessHasNoCore() {
        assertThrows(IllegalStateException::class.java) { station.app.coreProcess }
    }

    /** T06: the death of Core. The timer belongs to the system, the plan to the storage. */
    @Test
    fun anAlarmSurvivesTheDeathOfCore(): Unit = runBlocking {
        // The plan is shown first and the answer of the system scheduler a moment later.
        val before = with(station) {
            val session = signIn()
            val id = session.add(StationOnDevice.daily()).draft.alarmId
            session.shown { shown -> shown.alarms.single { it.draft.alarmId == id }.status.single().armed != ArmedState.UNKNOWN }
                .alarms.single { it.draft.alarmId == id }
        }

        station.silence()
        with(station) {
            public { true }
            val after = signIn().shown { shown -> shown.alarms.any { it.draft == before.draft && it.status == before.status } }
                .alarms.single { it.draft.alarmId == before.draft.alarmId }
            assertEquals(before.draft, after.draft)
            assertEquals(before.nextUtcMs, after.nextUtcMs)
            assertEquals(before.status, after.status)
        }
    }

    /** T07: whatever the permission is, the screen tells the truth about it. */
    @Test
    fun armedMeansThatTheSystemAllowsExactAlarms(): Unit = runBlocking {
        with(station) {
            val session = signIn()
            val id = session.add(StationOnDevice.daily()).draft.alarmId
            // The plan is shown first and the answer of the system scheduler a moment later.
            val status = session.shown { shown -> shown.alarms.single { it.draft.alarmId == id }.status.single().armed != ArmedState.UNKNOWN }
                .alarms.single { it.draft.alarmId == id }.status.single()
            val issues = session.shown().issues
            assertEquals(!canArm, ReadinessIssue.EXACT_ALARMS_OFF in issues)
            assertEquals(if (canArm) ArmedState.ARMED else ArmedState.FAILED, status.armed)
            assertEquals(if (canArm) RiskState.NONE else RiskState.MAY_NOT_RING, status.risk)
            if (!canArm) assertEquals(PublicReadiness.NOT_READY, public { true }.station.readiness)
        }
    }

    /** T08, the static part: without these flags nothing can ring before the first unlock. */
    @Test
    fun everythingThatRingsWorksBeforeTheFirstUnlock() {
        val receivers = listOf(AlarmTriggerReceiver::class, SystemEventReceiver::class, RingActionReceiver::class)
            .map { context.packageManager.getReceiverInfo(ComponentName(context, it.java), FLAGS) }
        val services = listOf(AlarmPlaybackService::class, CoreService::class)
            .map { context.packageManager.getServiceInfo(ComponentName(context, it.java), FLAGS) }
        (receivers + services).forEach {
            assertTrue(it.name, it.directBootAware)
            assertEquals(it.name, "${context.packageName}:core", it.processName)
        }
        assertTrue(activity(RingActivity::class.java).directBootAware)
        assertFalse(activity(PrivateActivity::class.java).directBootAware)
    }

    /** T09: the zone belongs to the alarm. Both dates are around the DST changes of New York. */
    @Test
    fun anAlarmKeepsItsOwnZoneAcrossDst(): Unit = runBlocking {
        val zone = ZoneId.of("America/New_York")
        val today = LocalDate.now(zone)
        val change = checkNotNull(zone.rules.nextTransition(ZonedDateTime.now(zone).toInstant()))
        val date = maxOf(change.dateTimeBefore.toLocalDate(), today.plusDays(1))
        with(station) {
            val draft = StationOnDevice.once(date, LocalTime.of(12, 0)).copy(zone = zone)
            val item = signIn().add(draft)
            // Only dates of the planning horizon are armed; the plan itself must be exact at once.
            assertEquals(zone, item.draft.zone)
            item.nextUtcMs?.let { assertEquals(ZonedDateTime.of(date, LocalTime.NOON, zone).toInstant().toEpochMilli(), it) }
        }
    }

    /** T10: an old revision changes nothing and a deleted alarm does not come back. */
    @Test
    fun oldRevisionsAndDeletedAlarmsStayDead(): Unit = runBlocking {
        with(station) {
            val session = signIn()
            val first = session.add(StationOnDevice.daily())
            val id = checkNotNull(first.draft.alarmId)
            assertEquals(EditResult.SAVED, session.save(first.draft.copy(time = LocalTime.of(4, 30))))
            assertEquals(EditResult.CONFLICT, session.save(first.draft))
            assertEquals(EditResult.CONFLICT, session.delete(id, checkNotNull(first.draft.baseRevision)))
            val current = session.shown { shown -> shown.alarms.any { it.draft.time == LocalTime.of(4, 30) } }
                .alarms.single { it.draft.alarmId == id }
            assertEquals(EditResult.SAVED, session.delete(id, checkNotNull(current.draft.baseRevision)))

            silence()
            public { true }
            assertTrue(signIn().shown().alarms.none { it.draft.alarmId == id })
        }
    }

    /** T11: other applications can open only the public clock (and the bench receiver of a debug build). */
    @Test
    fun onlyThePublicClockIsExported() {
        val info = context.packageManager.getPackageInfo(
            context.packageName,
            PackageManager.PackageInfoFlags.of(
                (PackageManager.GET_ACTIVITIES or PackageManager.GET_SERVICES or PackageManager.GET_RECEIVERS or
                    PackageManager.GET_PROVIDERS).toLong(),
            ),
        )
        val components: List<ComponentInfo> = listOf<Array<out ComponentInfo>?>(info.activities, info.services, info.receivers, info.providers)
            .flatMap { it.orEmpty().toList() }
        val open = components.filter { it.exported && it.name.startsWith("dev.wakemesh") }.map { it.name.substringAfterLast('.') }
        assertEquals(setOf("MainActivity", "DebugCommandReceiver"), open.toSet())
    }

    /** T11: the data of a deep link is ignored. */
    @Test
    fun aDeepLinkOpensNothingPrivate() {
        val link = Intent(context, MainActivity::class.java)
            .setData(Uri.parse("wakemesh://schedule/edit"))
            .putExtra("screen", "schedule")
        ActivityScenario.launch<MainActivity>(link).use { it.onActivity { shown -> assertFalse(shown.isFinishing) } }
        assertNull(station.app.clients.private.session.value)
    }

    /** T11: the window is protected before any content, and leaving it leaves no session. */
    @Test
    fun thePrivateScreenIsSecureAndClosesItsSession(): Unit = runBlocking {
        val declared = activity(PrivateActivity::class.java)
        assertNotEquals(0, declared.flags and ActivityInfo.FLAG_EXCLUDE_FROM_RECENTS)
        ActivityScenario.launch(PrivateActivity::class.java).use { scenario ->
            scenario.onActivity {
                assertNotEquals(0, it.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE)
            }
            // With a screen lock the cancelled dialog closes the screen, sometimes before the scenario sees it stopped.
            try {
                scenario.moveToState(Lifecycle.State.CREATED)
            } catch (e: AssertionError) {
                if (scenario.state != Lifecycle.State.DESTROYED) throw e
            }
        }
        withTimeout(StationOnDevice.LIMIT_MS) { station.app.clients.private.session.first { it == null } }
        assertNull(station.app.clients.private.session.value)
    }

    /** T18: two alarms at the same minute. Stopping one leaves the other. Silent, takes up to 100 s. */
    @Test
    fun twoSimultaneousAlarmsAreStoppedOneByOne(): Unit = runBlocking {
        assumeTrue("Exact alarms are not allowed on this device", canArm)
        with(station) {
            val session = signIn()
            val draft = StationOnDevice.soon()
            session.add(draft)
            session.add(draft)

            val first = checkNotNull(public(StationOnDevice.RING_LIMIT_MS) { it.station.mode == PublicMode.RINGING }.station.ringing)
            assertEquals(PublicActionResult.APPLIED, stop(first.token))
            val second = public { it.station.ringing?.token.let { token -> token != null && token != first.token } }
            assertEquals(PublicActionResult.STALE, stop(first.token))
            assertEquals(PublicActionResult.APPLIED, stop(checkNotNull(second.station.ringing).token))
            assertNotNull(public { it.station.mode == PublicMode.AMBIENT })
        }
        assertTrue("playing=0" in station.command("STATE"))
    }

    private fun activity(type: Class<*>): ActivityInfo =
        context.packageManager.getActivityInfo(ComponentName(context, type), FLAGS)

    private companion object {
        val FLAGS: PackageManager.ComponentInfoFlags = PackageManager.ComponentInfoFlags.of(
            (PackageManager.MATCH_DIRECT_BOOT_AWARE or PackageManager.MATCH_DIRECT_BOOT_UNAWARE).toLong(),
        )
    }
}
