package dev.wakemesh.app

import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import dev.wakemesh.app.client.PublicStationClient
import dev.wakemesh.app.ui.common.WakeMeshTheme
import dev.wakemesh.app.ui.publicstation.PublicStationRoute
import dev.wakemesh.app.ui.publicstation.PublicStationViewModel
import dev.wakemesh.domain.publicapi.PublicActionResult
import dev.wakemesh.domain.publicapi.PublicStationState
import kotlinx.coroutines.flow.MutableStateFlow

class MainActivity : ComponentActivity() {
    private val publicStation: PublicStationViewModel by viewModels {
        viewModelFactory { initializer { PublicStationViewModel(DisconnectedClient) } }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(SystemBarStyle.dark(Color.TRANSPARENT), SystemBarStyle.dark(Color.TRANSPARENT))
        super.onCreate(savedInstanceState)
        setContent { WakeMeshTheme { PublicStationRoute(publicStation.holder, onUnlock = {}) } }
    }
}

/** Until A07 binds the real Core client, the screen honestly shows that Core is not connected. */
private object DisconnectedClient : PublicStationClient {
    override val state = MutableStateFlow<PublicStationState?>(null)

    override suspend fun stop(token: String) = PublicActionResult.FAILED

    override suspend fun snooze(token: String) = PublicActionResult.FAILED
}
