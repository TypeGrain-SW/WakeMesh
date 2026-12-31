package dev.wakemesh.app

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import dev.wakemesh.app.ui.common.WakeMeshTheme
import dev.wakemesh.app.ui.publicstation.PublicStationRoute
import dev.wakemesh.app.ui.publicstation.PublicStationUi
import dev.wakemesh.app.ui.publicstation.PublicStationViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.launch

/** Long enough to read the outcome of a tap. */
private const val OUTCOME_SHOWN_MS = 6_000L

/** The screen opens before Core has connected, and a restarted Core may go on ringing. */
private const val NO_CORE_SHOWN_MS = 30_000L

/**
 * Ring screen above the keyguard. It shows the public state only and works before the first unlock.
 * Not exported; the notification of the ring opens it.
 */
class RingActivity : ComponentActivity() {
    private val publicStation: PublicStationViewModel by viewModels {
        viewModelFactory { initializer { PublicStationViewModel(uiClients.public) } }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableDarkEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent {
            WakeMeshTheme { PublicStationRoute(publicStation.holder, onUnlock = { openPrivateScreen(::finish) }) }
        }
        lifecycleScope.launch { repeatOnLifecycle(Lifecycle.State.STARTED) { followRing() } }
    }

    override fun onStart() {
        super.onStart()
        uiClients.onScreenStarted()
    }

    /** Keeps the display on during a ring and leaves some time after it, so nothing stays above the keyguard. */
    private suspend fun followRing() = publicStation.holder.ui.distinctUntilChangedBy { it::class }.collectLatest {
        val flag = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        if (it is PublicStationUi.Ringing) {
            window.addFlags(flag)
            return@collectLatest
        }
        window.clearFlags(flag)
        delay(if (it is PublicStationUi.Disconnected) NO_CORE_SHOWN_MS else OUTCOME_SHOWN_MS)
        finish()
    }
}
