package dev.wakemesh.app.ui.schedule

import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.wakemesh.app.ui.common.rememberClockTick

/**
 * Private area. [session] is the unlocked session the host shows this screen for. Without it nothing
 * is composed and [onClosed] is called, so the host returns to the public screen.
 */
@Composable
fun ScheduleRoute(session: PrivateScheduleSession?, holder: ScheduleHolder, onClosed: () -> Unit) {
    val currentOnClosed by rememberUpdatedState(onClosed)
    if (session == null) {
        LaunchedEffect(Unit) { currentOnClosed() }
        return
    }
    SecureWindowEffect()
    val ui by holder.ui.collectAsStateWithLifecycle()
    BackHandler { if (ui is ScheduleUi.Editing) holder.close() else currentOnClosed() }
    Surface(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.TopCenter) {
            when (val current = ui) {
                ScheduleUi.Locked -> Unit
                ScheduleUi.Loading -> CircularProgressIndicator(Modifier.align(Alignment.Center))
                is ScheduleUi.Alarms ->
                    AlarmListScreen(current.snapshot, rememberClockTick(), holder::create, holder::edit, currentOnClosed)

                is ScheduleUi.Editing -> AlarmEditorScreen(
                    ui = current,
                    tick = rememberClockTick(),
                    actions = EditorActions(holder::change, holder::save, holder::close, holder::discard, holder::keepEditing),
                )
            }
        }
    }
}

/** Hides private content from Recents, screenshots and casting. Dialogs inherit the flag. */
@Composable
private fun SecureWindowEffect() {
    val window = LocalActivity.current?.window ?: return
    DisposableEffect(window) {
        val flag = WindowManager.LayoutParams.FLAG_SECURE
        val wasSecure = window.attributes.flags and flag != 0
        window.addFlags(flag)
        onDispose { if (!wasSecure) window.clearFlags(flag) }
    }
}
