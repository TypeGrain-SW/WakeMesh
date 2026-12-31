package dev.wakemesh.app.ui.common

import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput

/** Called on real user input. A private screen prolongs its session with it. */
val LocalUserActivity = staticCompositionLocalOf<() -> Unit> { {} }

/** For dialogs: they have their own window, so Activity.onUserInteraction does not see their input. */
fun Modifier.reportsUserActivity(onActivity: () -> Unit): Modifier = pointerInput(onActivity) {
    awaitPointerEventScope {
        while (true) {
            awaitPointerEvent(PointerEventPass.Initial)
            onActivity()
        }
    }
}
