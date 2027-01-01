package dev.wakemesh.app.ui.access

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.wakemesh.app.client.PrivateAccess
import dev.wakemesh.app.ui.diary.DiaryHolder
import dev.wakemesh.app.ui.pairing.PairingForm
import dev.wakemesh.app.ui.schedule.ScheduleHolder
import dev.wakemesh.runtime.security.AuthFailure
import dev.wakemesh.runtime.security.AuthOutcome
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch

sealed interface AccessUi {
    /** The system dialog is on its way or on the screen. */
    data object Confirming : AccessUi

    /** Follow [PrivateAccess.session]. */
    data object Open : AccessUi

    /** No PIN, pattern or password on the device. */
    data object NoScreenLock : AccessUi

    data class Refused(val problem: AccessProblem) : AccessUi

    /** Nothing more to show here. */
    data object Closed : AccessUi
}

enum class AccessProblem { LOCKED_OUT, UNAVAILABLE, NO_CORE }

/** What the confirmation opens. */
enum class PrivateArea { ALARMS, DEVICES, DIARY }

/** Confirmation for one visit of the private screen. It survives a rotation, but never a process. */
class AccessViewModel(private val access: PrivateAccess, writeDiary: suspend (String) -> String?) : ViewModel() {
    val session = access.session
    val schedule = ScheduleHolder(access.session, viewModelScope)

    val diary = DiaryHolder(viewModelScope, write = writeDiary)

    val pairingForm = PairingForm()
    private val mutableArea = MutableStateFlow(PrivateArea.ALARMS)
    val area: StateFlow<PrivateArea> = mutableArea.asStateFlow()

    /** The alarms of a station are changed only by a managing session. */
    private var editsStation = false

    private val mutableUi = MutableStateFlow<AccessUi>(AccessUi.Confirming)
    val ui: StateFlow<AccessUi> = mutableUi.asStateFlow()

    /** A request announced to Core that the Activity still has to show. */
    private val mutableRequest = MutableStateFlow<String?>(null)
    val request: StateFlow<String?> = mutableRequest.asStateFlow()

    /** The dialog may cover the Activity completely; its result is used only when the Activity is back. */
    private val confirmed = MutableStateFlow<Pair<String, AuthOutcome.Confirmed>?>(null)
    private var shown: String? = null

    init {
        viewModelScope.launch {
            session.collect {
                if (it != null) return@collect
                diary.clear()
                close()
            }
        }
        begin()
    }

    fun begin() {
        mutableUi.value = AccessUi.Confirming
        viewModelScope.launch {
            when (val id = access.begin(manages = editsStation || area.value != PrivateArea.ALARMS)) {
                null -> mutableUi.value = AccessUi.Refused(AccessProblem.NO_CORE)
                else -> mutableRequest.value = id
            }
        }
    }

    /** The group can be changed only after a new confirmation. It ends the current session. */
    fun openDevices() {
        mutableArea.value = PrivateArea.DEVICES
        begin()
    }

    /** For a station. It ends the current session, like [openDevices]. */
    fun unlockEditing() {
        editsStation = true
        begin()
    }

    /** The session of the devices may also see the alarms. */
    fun closeDevices() {
        mutableArea.value = PrivateArea.ALARMS
    }

    /** From the devices, whose session manages already. */
    fun openDiary() {
        diary.open(session.value ?: return)
        mutableArea.value = PrivateArea.DIARY
    }

    fun closeDiary() {
        diary.clear()
        mutableArea.value = PrivateArea.DEVICES
    }

    /** @return false when the dialog of this request has already been started. */
    fun take(requestId: String): Boolean {
        if (shown == requestId) return false
        shown = requestId
        return true
    }

    fun onOutcome(requestId: String, outcome: AuthOutcome) {
        if (outcome is AuthOutcome.Confirmed) {
            confirmed.value = requestId to outcome
            return
        }
        access.cancel(requestId)
        mutableUi.value = when (outcome) {
            AuthOutcome.NotConfigured -> AccessUi.NoScreenLock
            is AuthOutcome.Failed -> AccessUi.Refused(problem(outcome.reason))
            else -> AccessUi.Closed
        }
    }

    /** Runs only while the private screen is visible: no session may start behind it. */
    suspend fun openWhenConfirmed() = confirmed.filterNotNull().collect { (requestId, outcome) ->
        confirmed.value = null
        val isOpen = access.finish(requestId, outcome.method)
        mutableUi.value = if (isOpen) AccessUi.Open else AccessUi.Refused(AccessProblem.UNAVAILABLE)
        // The session may have ended before the line above.
        if (session.value == null) close()
    }

    fun touch() = session.value?.touch() ?: Unit

    fun hidden() {
        access.hidden()
        close()
    }

    fun lock() {
        access.lock()
        close()
    }

    /** Only an open screen closes with its session; a refusal stays readable. */
    private fun close() {
        mutableUi.compareAndSet(AccessUi.Open, AccessUi.Closed)
    }

    private fun problem(reason: AuthFailure) = when (reason) {
        AuthFailure.LOCKED_OUT -> AccessProblem.LOCKED_OUT
        AuthFailure.UNAVAILABLE -> AccessProblem.UNAVAILABLE
    }
}
