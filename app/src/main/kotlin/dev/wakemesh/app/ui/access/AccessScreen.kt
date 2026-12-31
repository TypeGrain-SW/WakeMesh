package dev.wakemesh.app.ui.access

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.wakemesh.app.R

/** Shown while there is no session. It holds nothing private. */
@Composable
fun AccessScreen(ui: AccessUi, onSetLock: () -> Unit, onRetry: () -> Unit, onClose: () -> Unit) {
    Surface(Modifier.fillMaxSize()) {
        val (message, action) = when (ui) {
            AccessUi.Confirming, AccessUi.Open, AccessUi.Closed -> return@Surface
            AccessUi.NoScreenLock -> R.string.auth_no_lock to (R.string.auth_set_lock to onSetLock)
            is AccessUi.Refused -> ui.problem.message() to (R.string.auth_retry to onRetry)
        }
        Column(
            Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(stringResource(message), style = MaterialTheme.typography.titleMedium)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(action.second) { Text(stringResource(action.first)) }
                OutlinedButton(onClose) { Text(stringResource(R.string.schedule_close)) }
            }
        }
    }
}

private fun AccessProblem.message(): Int = when (this) {
    AccessProblem.LOCKED_OUT -> R.string.auth_locked_out
    AccessProblem.UNAVAILABLE -> R.string.auth_unavailable
    AccessProblem.NO_CORE -> R.string.auth_no_core
}
