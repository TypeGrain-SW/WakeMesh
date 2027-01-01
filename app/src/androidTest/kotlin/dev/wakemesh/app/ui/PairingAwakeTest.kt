package dev.wakemesh.app.ui

import android.os.SystemClock
import android.view.View
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.junit4.v2.createComposeRule
import dev.wakemesh.app.ui.common.WakeMeshTheme
import dev.wakemesh.app.ui.pairing.Check
import dev.wakemesh.app.ui.pairing.PairingActions
import dev.wakemesh.app.ui.pairing.PairingForm
import dev.wakemesh.app.ui.pairing.PairingScreen
import dev.wakemesh.app.ui.pairing.PairingUi
import dev.wakemesh.app.ui.pairing.StationRole
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/** A phone that goes dark after 30 s locks itself while the owner compares the codes. */
class PairingAwakeTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun theScreenStaysOnOnlyWhileThePairingRuns() {
        var ui by mutableStateOf<PairingUi>(PairingUi.Idle)
        lateinit var view: View
        val actions = PairingActions({}, {}, {}, {}, {}, {}, {}, {}, {}, {}, {}, { _, _ -> }, {}, {}, {}, {}, {})
        compose.setContent {
            view = LocalView.current
            WakeMeshTheme { PairingScreen(ui, PairingForm(), actions) }
        }
        val comparing = PairingUi.Comparing(Check.Code("12345678"), StationRole.BEDROOM, true, null, false, false, isConfirmed = false)
        val states = listOf(
            PairingUi.Idle to false,
            PairingUi.Preparing to true,
            PairingUi.Inviting("192.0.2.1", 1, SystemClock.elapsedRealtime() + 60_000) to true,
            comparing to true,
            PairingUi.Done to false,
        )
        for ((state, isOn) in states) {
            compose.runOnIdle { ui = state }
            compose.runOnIdle { assertEquals("$state", isOn, view.keepScreenOn) }
        }
    }
}
