package dev.wakemesh.app.ui.diary

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import dev.wakemesh.app.R
import dev.wakemesh.app.ui.common.isolateLtr
import dev.wakemesh.app.ui.schedule.ContentMaxWidth

/** Everything that would be saved, before it is saved. */
@Composable
fun DiaryScreen(ui: DiaryUi, onSave: () -> Unit, onClose: () -> Unit) {
    BackHandler(onBack = onClose)
    Surface(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.TopCenter) {
            LazyColumn(
                Modifier.widthIn(max = ContentMaxWidth).fillMaxSize().padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                item { Header(ui, onSave, onClose) }
                if (ui is DiaryUi.Shown) items(ui.lines) { DiaryLine(it) }
            }
        }
    }
}

@Composable
private fun Header(ui: DiaryUi, onSave: () -> Unit, onClose: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text(
            stringResource(R.string.diary_title),
            Modifier.semantics { heading() },
            style = MaterialTheme.typography.headlineMedium,
        )
        Text(stringResource(R.string.diary_content))
        when (ui) {
            DiaryUi.Loading -> CircularProgressIndicator()
            DiaryUi.Unavailable -> Status(stringResource(R.string.diary_unavailable))
            is DiaryUi.Shown -> SavingStatus(ui.saving)
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            if (ui is DiaryUi.Shown) {
                Button(onSave, enabled = ui.saving != Saving.Running) { Text(stringResource(R.string.diary_save)) }
            }
            OutlinedButton(onClose) { Text(stringResource(R.string.diary_back)) }
        }
    }
}

@Composable
private fun SavingStatus(saving: Saving) = when (saving) {
    Saving.Idle -> Unit
    Saving.Running -> CircularProgressIndicator()
    is Saving.Done -> Status(stringResource(R.string.diary_saved, isolateLtr(saving.fileName)))
    Saving.Failed -> Status(stringResource(R.string.diary_not_saved))
}

/** A screen reader says it at once. */
@Composable
private fun Status(text: String) = Text(text, Modifier.semantics { liveRegion = LiveRegionMode.Polite })

/** Not a text of any language: it goes from left to right in Hebrew too. */
@Composable
private fun DiaryLine(line: String) = Text(
    line,
    Modifier.fillMaxWidth(),
    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, textDirection = TextDirection.Ltr),
)
