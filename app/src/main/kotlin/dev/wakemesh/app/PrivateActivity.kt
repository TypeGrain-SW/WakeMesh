package dev.wakemesh.app

import android.Manifest
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import dev.wakemesh.app.ui.access.AccessScreen
import dev.wakemesh.app.ui.access.AccessUi
import dev.wakemesh.app.ui.access.AccessViewModel
import dev.wakemesh.app.ui.common.WakeMeshTheme
import dev.wakemesh.app.ui.publicstation.PublicStationViewModel
import dev.wakemesh.app.ui.publicstation.RingOrContent
import dev.wakemesh.app.ui.schedule.AlarmDraft
import dev.wakemesh.app.ui.schedule.ScheduleHost
import dev.wakemesh.app.ui.schedule.ScheduleRoute
import dev.wakemesh.app.ui.schedule.ScheduleSnapshot
import dev.wakemesh.runtime.core.ReadinessIssue
import dev.wakemesh.runtime.security.AuthAvailability
import dev.wakemesh.runtime.security.AuthPromptText
import dev.wakemesh.runtime.security.SystemAuthenticator
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch

/**
 * Private area. Not exported, never in Recents and never captured. It always begins with a system
 * confirmation, so opening it by any way reveals nothing. When it is hidden, the session ends.
 */
class PrivateActivity : ComponentActivity() {
    private val model: AccessViewModel by viewModels {
        viewModelFactory { initializer { AccessViewModel(uiClients.private) } }
    }
    private val publicStation: PublicStationViewModel by viewModels {
        viewModelFactory { initializer { PublicStationViewModel(uiClients.public) } }
    }
    private val authenticator by lazy { SystemAuthenticator(this) }
    private val askNotifications = registerForActivityResult(RequestPermission()) { uiClients.public.recheck() }
    private var hasAskedNotifications = false

    override fun onCreate(savedInstanceState: Bundle?) {
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        setRecentsScreenshotEnabled(false)
        enableDarkEdgeToEdge()
        super.onCreate(savedInstanceState)
        val host = ScheduleHost(onFix = { SystemSettings.open(this, it) }, onSaving = ::askForNotifications)
        setContent {
            WakeMeshTheme {
                val ui by model.ui.collectAsStateWithLifecycle()
                val session by model.session.collectAsStateWithLifecycle()
                RingOrContent(publicStation.holder) {
                    if (ui == AccessUi.Open) {
                        ScheduleRoute(session, model.schedule, host, onClosed = ::closeAndLock)
                    } else {
                        AccessScreen(ui, { SystemSettings.openScreenLock(this) }, model::begin, ::closeAndLock)
                    }
                }
            }
        }
        lifecycleScope.launch { model.ui.collect { if (it == AccessUi.Closed) finishAndRemoveTask() } }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { model.openWhenConfirmed() }
                model.request.filterNotNull().collect(::showDialog)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        uiClients.onScreenStarted()
        // Back from the settings page with a new screen lock.
        if (model.ui.value == AccessUi.NoScreenLock && authenticator.isReady()) model.begin()
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        model.touch()
    }

    /** A system dialog over this screen does not stop it, or stops it before there is a session. */
    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations) model.hidden()
    }

    private fun showDialog(requestId: String) {
        if (!model.take(requestId)) return
        val text = AuthPromptText(getString(R.string.auth_title), getString(R.string.auth_subtitle))
        val target = model
        authenticator.authenticate(this, text) { target.onOutcome(requestId, it) }
    }

    /** Asked when an alarm is switched on, once per visit; the saving does not wait for the answer. */
    private fun askForNotifications(draft: AlarmDraft, snapshot: ScheduleSnapshot) {
        if (hasAskedNotifications || !draft.enabled || ReadinessIssue.NOTIFICATIONS_OFF !in snapshot.issues) return
        hasAskedNotifications = true
        askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun closeAndLock() {
        model.lock()
        finishAndRemoveTask()
    }
}

private fun SystemAuthenticator.isReady() = availability() is AuthAvailability.Ready
