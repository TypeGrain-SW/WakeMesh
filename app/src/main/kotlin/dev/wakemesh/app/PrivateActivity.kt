package dev.wakemesh.app

import android.Manifest
import android.os.Build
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
import dev.wakemesh.app.ui.access.PrivateArea
import dev.wakemesh.app.ui.common.WakeMeshTheme
import dev.wakemesh.app.ui.diary.DiaryDownloads
import dev.wakemesh.app.ui.diary.DiaryScreen
import dev.wakemesh.app.ui.pairing.PairingActions
import dev.wakemesh.app.ui.pairing.PairingScreen
import dev.wakemesh.app.ui.pairing.PairingSession
import dev.wakemesh.app.ui.publicstation.PublicStationViewModel
import dev.wakemesh.app.ui.publicstation.RingOrContent
import dev.wakemesh.app.ui.schedule.AlarmDraft
import dev.wakemesh.app.ui.schedule.ScheduleHost
import dev.wakemesh.app.ui.schedule.ScheduleRoute
import dev.wakemesh.app.ui.schedule.ScheduleSnapshot
import dev.wakemesh.runtime.core.CloudUse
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
        viewModelFactory { initializer { AccessViewModel(uiClients.private, DiaryDownloads(applicationContext.contentResolver)::save) } }
    }
    private val publicStation: PublicStationViewModel by viewModels {
        viewModelFactory { initializer { PublicStationViewModel(uiClients.public) } }
    }
    private val authenticator by lazy { SystemAuthenticator(this) }
    private val askNotifications = registerForActivityResult(RequestPermission()) { uiClients.public.recheck() }
    private var hasAskedNotifications = false

    /** Core itself checks the permission, so the pairing goes on after any answer. A rotation drops it. */
    private var afterNetworkAnswer: () -> Unit = {}
    private val askNetwork = registerForActivityResult(RequestPermission()) {
        afterNetworkAnswer()
        afterNetworkAnswer = {}
    }

    /** Answers at once when the camera is already allowed. */
    private val askCamera = registerForActivityResult(RequestPermission()) { isGranted ->
        model.pairingForm.isScanning = isGranted
        model.pairingForm.isCameraRefused = !isGranted
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        setRecentsScreenshotEnabled(false)
        enableDarkEdgeToEdge()
        super.onCreate(savedInstanceState)
        val host = ScheduleHost(
            onFix = { SystemSettings.open(this, it) },
            onDevices = model::openDevices,
            onUnlockEditing = model::unlockEditing,
            onSaving = ::askForNotifications,
        )
        setContent {
            WakeMeshTheme {
                val ui by model.ui.collectAsStateWithLifecycle()
                val session by model.session.collectAsStateWithLifecycle()
                RingOrContent(publicStation.holder) {
                    val area by model.area.collectAsStateWithLifecycle()
                    val devices = session
                    if (ui == AccessUi.Open && area == PrivateArea.DEVICES && devices != null) {
                        val pairing by devices.pairing.collectAsStateWithLifecycle()
                        val schedule by devices.schedule.collectAsStateWithLifecycle()
                        PairingScreen(
                            pairing, model.pairingForm, pairingActions(devices), schedule?.devices.orEmpty(),
                            mayNotRing = schedule?.mayNotRing == true, cloud = schedule?.cloud ?: CloudUse.UNAVAILABLE,
                        )
                    } else if (ui == AccessUi.Open && area == PrivateArea.DIARY) {
                        val diary by model.diary.ui.collectAsStateWithLifecycle()
                        DiaryScreen(diary, model.diary::save, model::closeDiary)
                    } else if (ui == AccessUi.Open) {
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
        val title = if (model.area.value == PrivateArea.DEVICES) R.string.devices_title else R.string.auth_title
        val text = AuthPromptText(getString(title), getString(R.string.auth_subtitle))
        val target = model
        authenticator.authenticate(this, text) { target.onOutcome(requestId, it) }
    }

    private fun pairingActions(session: PairingSession): PairingActions {
        val form = model.pairingForm
        return PairingActions(
            onInput = model::touch,
            onInvite = { withCode -> withNetwork { if (withCode) session.inviteByCode() else session.inviteByAddress() } },
            onScan = { askCamera.launch(Manifest.permission.CAMERA) },
            onScanned = { code ->
                form.isScanning = false
                withNetwork { session.joinByCode(code, form.role, form.canControlRing) }
            },
            onJoin = {
                val port = form.portNumber
                if (port != null) {
                    withNetwork { session.joinByAddress(form.address.trim(), port, form.role, form.canControlRing) }
                }
            },
            onConfirm = session::confirm,
            onDecline = session::decline,
            onRemove = session::remove,
            onForget = session::forget,
            onReplaceKey = session::replaceKey,
            onUseCloud = session::useCloud,
            onConnect = { deviceId, address -> withNetwork { session.connectTo(deviceId, address) } },
            onCancel = session::cancel,
            onSettings = { SystemSettings.openApplication(this) },
            onDiary = model::openDiary,
            onUnlock = model::openDevices,
            onClose = model::closeDevices,
        )
    }

    /** The system asks only while the permission is missing and the user has not refused it twice. */
    private fun withNetwork(action: () -> Unit) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.CINNAMON_BUN) return action()
        afterNetworkAnswer = action
        askNetwork.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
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
