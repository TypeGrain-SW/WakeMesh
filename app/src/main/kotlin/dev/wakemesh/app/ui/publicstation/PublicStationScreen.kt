package dev.wakemesh.app.ui.publicstation

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.wakemesh.app.ui.common.ClockTick
import dev.wakemesh.app.ui.common.rememberClockTick
import dev.wakemesh.domain.publicapi.PublicAction

object PublicTestTags {
    const val CLOCK = "public_clock"
    const val STOP = "public_stop"
    const val SNOOZE = "public_snooze"
    const val UNLOCK = "public_unlock"
    const val NOTICE = "public_notice"
}

class PublicStationActions(
    val onStop: (token: String) -> Unit,
    val onSnooze: (token: String) -> Unit,
    /** Opens the system authentication. It never grants anything by itself. */
    val onUnlock: () -> Unit,
)

@Composable
fun PublicStationRoute(holder: PublicStationHolder, onUnlock: () -> Unit) {
    val ui by holder.ui.collectAsStateWithLifecycle()
    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).safeDrawingPadding()) {
        PublicStationScreen(
            ui = ui,
            tick = rememberClockTick(),
            actions = PublicStationActions(holder::stop, holder::snooze, onUnlock),
        )
    }
}

/**
 * Puts Stop in place of [content] while a ring can be stopped: a screen of this application gets no
 * lasting notification. The state of [content] must live outside of it.
 */
@Composable
fun RingOrContent(holder: PublicStationHolder, content: @Composable () -> Unit) {
    val ui by holder.ui.collectAsStateWithLifecycle()
    val ringing = ui as? PublicStationUi.Ringing
    if (ringing != null && PublicAction.STOP in ringing.allowedActions) {
        // The handler of the content is gone, and leaving here would drop what the user has typed.
        BackHandler {}
        PublicStationRoute(holder, onUnlock = {})
    } else {
        content()
    }
}

/** Stateless. Everything it can show comes from [PublicStationUi], which has no private fields. */
@Composable
fun PublicStationScreen(
    ui: PublicStationUi,
    tick: ClockTick,
    actions: PublicStationActions,
    modifier: Modifier = Modifier,
) {
    CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onBackground) {
        Box(modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
            when (ui) {
                is PublicStationUi.Ringing -> RingingScreen(ui, tick, actions)
                else -> ClockScreen(ui, tick, actions.onUnlock)
            }
        }
    }
}
