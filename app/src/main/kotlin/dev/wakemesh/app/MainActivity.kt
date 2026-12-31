package dev.wakemesh.app

import android.app.Activity
import android.app.KeyguardManager
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import dev.wakemesh.app.ui.common.WakeMeshTheme
import dev.wakemesh.app.ui.publicstation.PublicStationRoute
import dev.wakemesh.app.ui.publicstation.PublicStationViewModel

/** Public clock and the only exported screen. It reads nothing from the intent that has opened it. */
class MainActivity : ComponentActivity() {
    private val publicStation: PublicStationViewModel by viewModels {
        viewModelFactory { initializer { PublicStationViewModel(uiClients.public) } }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableDarkEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent { WakeMeshTheme { PublicStationRoute(publicStation.holder, onUnlock = { openPrivateScreen() }) } }
    }

    override fun onStart() {
        super.onStart()
        uiClients.onScreenStarted()
    }
}

internal fun ComponentActivity.enableDarkEdgeToEdge() =
    enableEdgeToEdge(SystemBarStyle.dark(Color.TRANSPARENT), SystemBarStyle.dark(Color.TRANSPARENT))

/**
 * Opens the private screen, which asks for a confirmation itself. Leaving the keyguard is only a way to it
 * and grants nothing: on an unprotected or trusted device the keyguard goes away without any check.
 */
internal fun Activity.openPrivateScreen(onOpened: () -> Unit = {}) {
    val open = {
        startActivity(Intent(this, PrivateActivity::class.java))
        onOpened()
    }
    val keyguard = getSystemService(KeyguardManager::class.java)
    if (keyguard?.isKeyguardLocked != true) return open()
    keyguard.requestDismissKeyguard(
        this,
        object : KeyguardManager.KeyguardDismissCallback() {
            override fun onDismissSucceeded() = open()
        },
    )
}
