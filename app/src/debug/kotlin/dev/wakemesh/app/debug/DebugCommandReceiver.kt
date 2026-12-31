package dev.wakemesh.app.debug

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Process
import dev.wakemesh.app.DebugPlayback
import dev.wakemesh.app.WakeMeshApp
import dev.wakemesh.runtime.audio.PlaybackOutput
import dev.wakemesh.runtime.audio.PlaybackPhase
import dev.wakemesh.runtime.core.AlarmEdit
import dev.wakemesh.runtime.core.CoreProcess
import dev.wakemesh.runtime.core.EditResult
import dev.wakemesh.runtime.core.PrivateEvents
import dev.wakemesh.runtime.core.PrivateView
import dev.wakemesh.runtime.pairing.PairingState
import dev.wakemesh.runtime.security.AuthMethod
import dev.wakemesh.runtime.security.EndReason
import java.time.Instant
import java.time.temporal.ChronoUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Commands of the test bench. Only the debug build has them, and only a holder of DUMP (adb shell) may
 * send them. An alarm goes the ordinary way: a client of the hub, a session and the command gate; the
 * system dialog alone is skipped.
 */
class DebugCommandReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val process = (context.applicationContext as WakeMeshApp).coreProcess
        val pending = goAsync()
        process.scope.launch {
            var mustRestart = false
            try {
                val answer = when (intent.action) {
                    RING_SOON, MOVE_LAST -> {
                        val leadSec = intent.getLongExtra(LEAD, MIN_LEAD_SEC)
                        val prepare = { view: PrivateView -> if (intent.action == RING_SOON) oneShot(view, leadSec) else moveLast(view, leadSec) }
                        withTimeoutOrNull(LIMIT_MS) { edit(process, prepare) } ?: "TIMEOUT"
                    }
                    STATE -> state(context, process)
                    NOTICE, NOTICE_OFF -> notice(context, intent.action == NOTICE)
                    in OUTPUTS -> {
                        DebugPlayback.set(context, OUTPUTS.getValue(intent.action.orEmpty()))
                        mustRestart = true
                        state(context, process)
                    }
                    else -> "UNKNOWN_COMMAND"
                }
                // The result is sent by finish(), so it must be set before.
                pending.setResult(Activity.RESULT_OK, answer, null)
            } finally {
                pending.finish()
            }
            // The player is created with the process. The system timers stay.
            if (mustRestart) Process.killProcess(Process.myPid())
        }
    }

    /** One more notification of the application beside the ring, as important as a real notice. */
    private fun notice(context: Context, isShown: Boolean): String {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return "NO_MANAGER"
        if (isShown) {
            manager.createNotificationChannel(NotificationChannel(NOTICE_CHANNEL, "Debug", NotificationManager.IMPORTANCE_HIGH))
            val notice = Notification.Builder(context, NOTICE_CHANNEL).setSmallIcon(android.R.drawable.ic_dialog_info).setContentTitle("Debug")
            manager.notify(NOTICE, 1, notice.build())
        } else {
            manager.cancel(NOTICE, 1)
        }
        return "DONE"
    }

    /** Public facts only, so the answer may appear in a report. */
    private suspend fun state(context: Context, process: CoreProcess): String {
        process.core.refresh()
        val shown = process.core.publicState.value?.station
        val sound = when (DebugPlayback.output(context)) {
            PlaybackOutput.AUDIBLE -> "AUDIBLE"
            PlaybackOutput.SILENT_RAMP -> "RAMP"
            PlaybackOutput.SILENT_TEST -> "SILENT"
        }
        // A requested or failed player is not a sound, so it is counted apart.
        val (playing, other) = process.audio.state.value.phases.values.partition { it == PlaybackPhase.PLAYING }
        return "mode=${shown?.mode} readiness=${shown?.readiness} sound=$sound playing=${playing.size} other=${other.size}"
    }

    private suspend fun edit(process: CoreProcess, prepare: (PrivateView) -> AlarmEdit?): String {
        val views = MutableStateFlow<PrivateView?>(null)
        val uid = Process.myUid()
        val client = process.hub.openPrivate(
            uid,
            object : PrivateEvents {
                override fun onSchedule(sessionId: String, view: PrivateView) {
                    views.value = view
                }

                override fun onPairing(sessionId: String, state: PairingState) = Unit

                override fun onSessionEnded(reason: EndReason) = Unit
            },
        )
        return try {
            val session = client.beginAuth(uid)?.let { client.finishAuth(uid, it, AuthMethod.DEVICE_CREDENTIAL) }
            if (session == null) return "NO_SESSION"
            val before = views.filterNotNull().first()
            val change = prepare(before) ?: return "NO_ALARM"
            val result = client.edit(uid, session, change)
            if (result == EditResult.SAVED && change is AlarmEdit.Save && change.alarmId == null) {
                val known = before.ids()
                createdId = views.filterNotNull().map { it.ids() - known }.first { it.isNotEmpty() }.first()
            }
            result.name
        } finally {
            client.close()
        }
    }

    private fun PrivateView.ids(): Set<String> = alarms.map { it.spec.alarmId.value }.toSet()

    /** Moves only the alarm that [RING_SOON] has made in this process, never another one of the device. */
    private fun moveLast(view: PrivateView, leadSec: Long): AlarmEdit.Save? {
        val last = view.alarms.firstOrNull { it.spec.alarmId.value == createdId }
        return last?.let { oneShot(view, leadSec).copy(alarmId = it.spec.alarmId.value, baseRevision = it.revision) }
    }

    /** One-shot at the next whole minute that is at least [leadSec] away: `--el lead_sec 240`. */
    private fun oneShot(view: PrivateView, leadSec: Long): AlarmEdit.Save {
        val time = Instant.now().plusSeconds(leadSec.coerceIn(MIN_LEAD_SEC, MAX_LEAD_SEC) + 60).atZone(view.zone).truncatedTo(ChronoUnit.MINUTES)
        return AlarmEdit.Save(
            alarmId = null,
            baseRevision = 0,
            enabled = true,
            time = time.toLocalTime(),
            zone = null,
            weekdays = emptySet(),
            oneShotDate = time.toLocalDate(),
            offsetsSec = mapOf(view.selfId to 0),
            snoozeSec = 60,
            label = "Debug",
        )
    }

    private companion object {
        /** The system makes a new receiver for every command. */
        @Volatile
        var createdId: String? = null

        const val PREFIX = "dev.wakemesh.debug"
        const val RING_SOON = "$PREFIX.RING_SOON"
        const val MOVE_LAST = "$PREFIX.MOVE_LAST"
        const val STATE = "$PREFIX.STATE"
        const val NOTICE = "$PREFIX.NOTICE"
        const val NOTICE_OFF = "$PREFIX.NOTICE_OFF"
        const val NOTICE_CHANNEL = "debug"
        val OUTPUTS = mapOf(
            "$PREFIX.SILENT" to PlaybackOutput.SILENT_TEST,
            "$PREFIX.RAMP" to PlaybackOutput.SILENT_RAMP,
            "$PREFIX.AUDIBLE" to PlaybackOutput.AUDIBLE,
        )
        const val LIMIT_MS = 8_000L
        const val LEAD = "lead_sec"
        const val MIN_LEAD_SEC = 15L
        const val MAX_LEAD_SEC = 3_600L
    }
}
