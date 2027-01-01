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
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.wakemesh.app.ui.common.LocalUserActivity
import dev.wakemesh.app.ui.common.rememberClockTick
import dev.wakemesh.runtime.core.ReadinessIssue

/** What the private area needs from its Activity. */
class ScheduleHost(
    /** Opens the system page that solves the problem. */
    val onFix: (ReadinessIssue) -> Unit = {},
    /** Devices of the group. */
    val onDevices: () -> Unit = {},
    /** Asks for the person again, now with the right to edit on a station. */
    val onUnlockEditing: () -> Unit = {},
    /** A save has been requested: the moment to ask for the permissions of an enabled alarm. */
    val onSaving: (AlarmDraft, ScheduleSnapshot) -> Unit = { _, _ -> },
)

/**
 * Private area. [session] is the unlocked session the host shows this screen for. Without it nothing
 * is composed and [onClosed] is called, so the host returns to the public screen.
 */
@Composable
fun ScheduleRoute(
    session: PrivateScheduleSession?,
    holder: ScheduleHolder,
    host: ScheduleHost = ScheduleHost(),
    onClosed: () -> Unit,
) {
    val currentOnClosed by rememberUpdatedState(onClosed)
    if (session == null) {
        LaunchedEffect(Unit) { currentOnClosed() }
        return
    }
    SecureWindowEffect()
    val ui by holder.ui.collectAsStateWithLifecycle()
    BackHandler { if (ui is ScheduleUi.Editing) holder.close() else currentOnClosed() }
    CompositionLocalProvider(LocalUserActivity provides session::touch) {
        Surface(Modifier.fillMaxSize()) {
            Box(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.TopCenter) {
                when (val current = ui) {
                    ScheduleUi.Locked -> Unit
                    ScheduleUi.Loading -> CircularProgressIndicator(Modifier.align(Alignment.Center))
                    is ScheduleUi.Alarms -> AlarmListScreen(
                        ui = current,
                        tick = rememberClockTick(),
                        actions = ListActions(
                            onCreate = holder::create,
                            onEdit = holder::edit,
                            onSkip = holder::setSkipped,
                            onFix = host.onFix,
                            onDevices = host.onDevices,
                            onUnlockEditing = host.onUnlockEditing,
                            onClose = currentOnClosed,
                            onRemovalSeen = holder::dismissRemoval,
                            onAway = holder::setAway,
                        ),
                    )

                    is ScheduleUi.Editing ->
                        AlarmEditorScreen(current, rememberClockTick(), editorActions(holder, host, current))
                }
            }
        }
    }
}

private fun editorActions(holder: ScheduleHolder, host: ScheduleHost, ui: ScheduleUi.Editing): EditorActions {
    val saving = { host.onSaving(ui.draft, ui.snapshot) }
    return EditorActions(
        onChange = holder::change,
        onSave = {
            saving()
            holder.save()
        },
        onDelete = holder::askToDelete,
        onDeleteConfirmed = holder::delete,
        onClose = holder::close,
        onDiscard = holder::discard,
        onKeepEditing = holder::keepEditing,
    )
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
