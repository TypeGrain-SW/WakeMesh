package dev.wakemesh.app.client

import android.os.SharedMemory
import dev.wakemesh.app.ui.diary.DiarySession
import dev.wakemesh.app.ui.pairing.PairingSession
import dev.wakemesh.app.ui.pairing.PairingUi
import dev.wakemesh.app.ui.pairing.StationRole
import dev.wakemesh.app.ui.schedule.AlarmDraft
import dev.wakemesh.app.ui.schedule.PrivateScheduleSession
import dev.wakemesh.app.ui.schedule.ScheduleSnapshot
import dev.wakemesh.runtime.core.ConnectResult
import dev.wakemesh.runtime.core.EditResult
import dev.wakemesh.runtime.core.GroupResult
import dev.wakemesh.runtime.core.ipc.IPrivateCallback
import dev.wakemesh.runtime.core.ipc.IPrivateChannel
import dev.wakemesh.runtime.core.ipc.PairingParcel
import dev.wakemesh.runtime.core.ipc.ScheduleParcel
import dev.wakemesh.runtime.pairing.PairingProblem
import dev.wakemesh.runtime.security.AuthMethod
import dev.wakemesh.runtime.security.EndReason
import java.time.LocalDate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/** Everything that one confirmation of the person opens. Core checks the rights of each call. */
interface PrivateSession : PrivateScheduleSession, PairingSession, DiarySession

private const val CONNECT_LIMIT_MS = 5_000L
private const val TOUCH_INTERVAL_MS = 1_000L

private fun SharedMemory.text(): String {
    val buffer = mapReadOnly()
    return try {
        Charsets.UTF_8.decode(buffer).toString()
    } finally {
        SharedMemory.unmap(buffer)
    }
}

/** Way to a private session. There is one private channel for the UI process. */
class PrivateAccess(
    private val source: CoreSource,
    private val scope: CoroutineScope,
    private val monotonicMs: () -> Long,
) {
    private val lock = Any()
    private var client: Client? = null
    private val mutableSession = MutableStateFlow<CoreSession?>(null)

    /** Null as soon as Core ends the session, the private screen is hidden or Core dies. */
    val session: StateFlow<PrivateSession?> = mutableSession.asStateFlow()

    init {
        scope.launch {
            source.core.collect {
                synchronized(lock) { client = null }
                mutableSession.value = null
            }
        }
    }

    /**
     * Announces the system dialog to Core. Null when Core is not available.
     *
     * @param manages for a session that may also change the group
     */
    suspend fun begin(manages: Boolean = false): String? {
        mutableSession.value = null
        val current = open() ?: return null
        return scope.ipc(null) { current.channel?.beginAuth(manages) }
    }

    /** @return false when Core refuses, for example because the request is too old. */
    suspend fun finish(requestId: String, method: AuthMethod): Boolean {
        val current = synchronized(lock) { client } ?: return false
        val endsBefore = current.ends
        val id = scope.ipc(null) { current.channel?.finishAuth(requestId, method.name) } ?: return false
        return synchronized(lock) {
            // The callbacks come on other threads and may overtake the answer.
            if (client !== current || current.ends != endsBefore) return@synchronized false
            val granted = CoreSession(id, current)
            current.last?.takeIf { it.first == id }?.let { granted.schedule.value = it.second }
            mutableSession.value = granted
            true
        }
    }

    fun cancel(requestId: String) = tell { it.cancelAuth(requestId) }

    /** The private screen is not visible any more. The UI closes at once, whatever Core answers. */
    fun hidden() {
        mutableSession.value = null
        tell { it.hidden() }
    }

    fun lock() {
        mutableSession.value = null
        tell { it.lock() }
    }

    private fun tell(call: (IPrivateChannel) -> Unit) {
        val channel = synchronized(lock) { client }?.channel ?: return
        scope.launch { ipc(Unit) { call(channel) } }
    }

    private suspend fun open(): Client? {
        synchronized(lock) { client }?.let { return it }
        val core = withTimeoutOrNull(CONNECT_LIMIT_MS) { source.core.filterNotNull().first() } ?: return null
        val opened = Client()
        opened.channel = scope.ipc(null) { core.openPrivate(opened) } ?: return null
        return synchronized(lock) { if (source.core.value === core) opened.also { client = it } else null }
    }

    private inner class Client : IPrivateCallback.Stub() {
        @Volatile
        var channel: IPrivateChannel? = null

        @Volatile
        var last: Pair<String, ScheduleSnapshot>? = null

        /** Counts ended sessions. */
        @Volatile
        var ends = 0

        override fun onSchedule(sessionId: String, schedule: ScheduleParcel) {
            val snapshot = schedule.toSnapshot()
            synchronized(lock) {
                last = sessionId to snapshot
                mutableSession.value?.takeIf { it.id == sessionId && it.client === this }?.schedule?.value = snapshot
            }
        }

        override fun onPairing(sessionId: String, pairing: PairingParcel) {
            val state = pairing.toUi()
            synchronized(lock) {
                mutableSession.value?.takeIf { it.id == sessionId && it.client === this }?.onPairing(state)
            }
        }

        override fun onSessionEnded(reason: String) {
            // This end was caused by the new request itself and may arrive after its success.
            if (reason == EndReason.REAUTHENTICATION.name) return
            synchronized(lock) {
                ends++
                last = null
                if (mutableSession.value?.client === this) mutableSession.value = null
            }
        }
    }

    private inner class CoreSession(val id: String, val client: Client) : PrivateSession {
        override val schedule = MutableStateFlow<ScheduleSnapshot?>(null)
        override val pairing = MutableStateFlow<PairingUi>(PairingUi.Idle)

        /** Fair, so the calls reach Core in the order of the buttons. */
        private val pairingOrder = Mutex()
        private var touchedMs = Long.MIN_VALUE

        /** From the start of a change of the group until its result is closed. Guarded by [lock]. */
        private var showsChange = false

        /** The last state of an ended pairing may come late. It must not replace a change. Call it under [lock]. */
        fun onPairing(state: PairingUi) {
            if (!showsChange) pairing.value = state
        }

        private fun showChange(state: PairingUi) = synchronized(lock) {
            showsChange = state != PairingUi.Idle
            pairing.value = state
        }

        override suspend fun save(draft: AlarmDraft) = edit { it.save(id, draft.toParcel()) }

        override suspend fun delete(alarmId: String, baseRevision: Long) = edit { it.remove(id, alarmId, baseRevision) }

        override suspend fun setSkipped(alarmId: String, date: LocalDate, skipped: Boolean) =
            edit { it.skip(id, alarmId, date.toString(), skipped) }

        override suspend fun setAway(returnDate: LocalDate?) = edit { it.setAway(id, returnDate?.toString()) }

        override suspend fun dismissRemoval() = edit { it.dismissRemoval(id) }

        override fun inviteByCode() = pair { it.pairInvite(id, true) }

        override fun inviteByAddress() = pair { it.pairInvite(id, false) }

        override fun joinByCode(code: String, role: StationRole, canControlRing: Boolean) {
            val rights = rights(canControlRing)
            pair { it.pairByCode(id, code, role.name, rights) }
        }

        override fun joinByAddress(address: String, port: Int, role: StationRole, canControlRing: Boolean) {
            val rights = rights(canControlRing)
            pair { it.pairByAddress(id, address, port, role.name, rights) }
        }

        override fun confirm() = pair { it.pairConfirm(id) }

        override fun decline() = pair { it.pairDecline(id) }

        /** Nothing to cancel is fine too: the screen has to close either way. */
        override fun cancel() = pair {
            val _ = it.pairCancel(id)
            showChange(PairingUi.Idle)
            true
        }

        override fun remove(deviceId: String) =
            change(PairingUi.Removing, PairingUi.Idle, PairingUi.NotRemoved) { it.removeDevice(id, deviceId) }

        override fun forget(deviceId: String) =
            change(PairingUi.Removing, PairingUi.Idle, PairingUi.NotRemoved) { it.forgetDevice(id, deviceId) }

        override fun replaceKey() =
            change(PairingUi.ReplacingKey, PairingUi.KeyReplaced, PairingUi.KeyNotReplaced) { it.replaceKey(id) }

        override fun useCloud(isOn: Boolean) =
            change(PairingUi.SwitchingCloud, PairingUi.Idle, PairingUi.CloudNotSwitched) { it.useCloud(id, isOn) }

        private fun change(running: PairingUi, done: PairingUi, failed: PairingUi, call: (IPrivateChannel) -> String?) = ordered {
            showChange(running)
            val answer = scope.ipc(null) { client.channel?.let(call) }
            val result = when (GroupResult.entries.find { it.name == answer }) {
                GroupResult.DONE -> done
                GroupResult.REFUSED -> PairingUi.Refused
                GroupResult.FAILED, null -> failed
            }
            showChange(result)
        }

        override fun connectTo(deviceId: String, address: String) = ordered {
            val answer = scope.ipc(null) { client.channel?.connectDevice(id, deviceId, address) }
            when (ConnectResult.entries.find { it.name == answer }) {
                ConnectResult.STARTED -> Unit
                ConnectResult.REFUSED -> pairing.value = PairingUi.Refused
                ConnectResult.NO_PERMISSION -> pairing.value = PairingUi.Failed(PairingProblem.NO_PERMISSION)
                ConnectResult.NO_NETWORK -> pairing.value = PairingUi.Failed(PairingProblem.NO_NETWORK)
                ConnectResult.FAILED, null -> pairing.value = PairingUi.Failed(PairingProblem.CONNECTION)
            }
        }

        override suspend fun readDiary(): String? = scope.ipc(null) { client.channel?.readDiary(id)?.use { it.text() } }

        private fun rights(canControlRing: Boolean) = if (canControlRing) arrayOf(CONTROL_RIGHT) else emptyArray()

        private fun pair(call: (IPrivateChannel) -> Boolean) = ordered {
            val isAccepted = scope.ipc(false) { client.channel?.let(call) ?: false }
            if (!isAccepted) pairing.value = PairingUi.Refused
        }

        private fun ordered(work: suspend () -> Unit) {
            val _ = scope.launch(start = CoroutineStart.UNDISPATCHED) { pairingOrder.withLock { work() } }
        }

        override fun touch() {
            val now = monotonicMs()
            synchronized(this) {
                if (touchedMs != Long.MIN_VALUE && now - touchedMs < TOUCH_INTERVAL_MS) return
                touchedMs = now
            }
            tell { it.touch(id) }
        }

        private suspend fun edit(call: (IPrivateChannel) -> String): EditResult =
            scope.ipc(EditResult.FAILED) { client.channel?.let { EditResult.valueOf(call(it)) } ?: EditResult.FAILED }
    }
}
