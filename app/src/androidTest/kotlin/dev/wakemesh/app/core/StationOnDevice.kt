package dev.wakemesh.app.core

import android.content.Context
import android.os.ParcelFileDescriptor
import androidx.test.platform.app.InstrumentationRegistry
import dev.wakemesh.app.WakeMeshApp
import dev.wakemesh.app.client.PrivateAccess
import dev.wakemesh.app.ui.schedule.AlarmDraft
import dev.wakemesh.app.ui.schedule.AlarmItem
import dev.wakemesh.app.ui.schedule.PrivateScheduleSession
import dev.wakemesh.app.ui.schedule.RepeatMode
import dev.wakemesh.app.ui.schedule.ScheduleSnapshot
import dev.wakemesh.runtime.core.EditResult
import dev.wakemesh.runtime.core.PublicSnapshot
import dev.wakemesh.runtime.security.AuthMethod
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.rules.ExternalResource

/**
 * The installed debug application with its real `:core` process. The tests are a client of the same UID,
 * so they skip only the system dialog. Alarms of the tests are deleted afterwards, others are not touched.
 *
 * Every test starts with [silence]: these tests must never sound.
 */
class StationOnDevice : ExternalResource() {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val label = "instrumented-${System.nanoTime()}"
    val context: Context = instrumentation.targetContext
    val app = context.applicationContext as WakeMeshApp
    private val public get() = app.clients.public
    private val private: PrivateAccess get() = app.clients.private

    override fun before() {
        silence()
        instrumentation.runOnMainSync { app.clients.onScreenStarted() }
    }

    override fun after() = runBlocking {
        val session = signIn()
        session.shown().alarms.filter { it.draft.label == label }.forEach {
            session.delete(checkNotNull(it.draft.alarmId), it.draft.baseRevision ?: 0)
        }
        private.lock()
    }

    /** The command also kills the core process, because the player is created with it. */
    fun silence() {
        val answer = command("SILENT")
        check("sound=SILENT" in answer) { "The station is not silent: $answer" }
        // The process ends right after the answer; the next calls must reach the new one.
        Thread.sleep(PROCESS_END_MS)
    }

    fun command(name: String): String =
        shell("am broadcast -a dev.wakemesh.debug.$name -n ${context.packageName}/dev.wakemesh.app.debug.DebugCommandReceiver")

    fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
            .bufferedReader().use { it.readText() }

    suspend fun signIn(): PrivateScheduleSession = withTimeout(LIMIT_MS) {
        var request = private.begin()
        while (request == null) {
            delay(RETRY_MS)
            request = private.begin()
        }
        check(private.finish(request, AuthMethod.DEVICE_CREDENTIAL))
        checkNotNull(private.session.value)
    }

    suspend fun PrivateScheduleSession.shown(condition: (ScheduleSnapshot) -> Boolean = { true }): ScheduleSnapshot =
        withTimeout(LIMIT_MS) { schedule.filterNotNull().first(condition) }

    suspend fun PrivateScheduleSession.add(draft: AlarmDraft): AlarmItem {
        val targets = shown().stations.associate { it.deviceId to 0 }
        val known = shown().alarms.map { it.draft.alarmId }.toSet()
        check(save(draft.copy(label = label, targets = targets)) == EditResult.SAVED)
        return shown { now -> now.alarms.any { it.draft.alarmId !in known } }.alarms.single { it.draft.alarmId !in known }
    }

    suspend fun public(limitMs: Long = LIMIT_MS, condition: (PublicSnapshot) -> Boolean): PublicSnapshot =
        withTimeout(limitMs) { public.state.filterNotNull().first(condition) }

    suspend fun stop(token: String) = public.stop(token)

    companion object {
        const val LIMIT_MS = 20_000L
        private const val PROCESS_END_MS = 1_000L
        private const val RETRY_MS = 200L

        /** A test ring starts at a whole minute that is 20 to 80 s away. */
        const val RING_LIMIT_MS = 100_000L

        fun soon(): AlarmDraft {
            val moment = ZonedDateTime.now().plusSeconds(80).truncatedTo(ChronoUnit.MINUTES)
            return once(moment.toLocalDate(), moment.toLocalTime())
        }

        fun once(date: LocalDate, time: LocalTime) = AlarmDraft(time = time, repeat = RepeatMode.ONCE, oneShotDate = date)

        fun daily() = AlarmDraft(time = LocalTime.of(5, 0), isoDays = (1..7).toSet())
    }
}
