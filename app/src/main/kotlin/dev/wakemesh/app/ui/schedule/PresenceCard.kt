package dev.wakemesh.app.ui.schedule

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.wakemesh.app.R
import dev.wakemesh.app.ui.common.ClockTick
import dev.wakemesh.app.ui.common.formatMoment
import java.time.Instant
import java.time.LocalDate

/** Whether the owner is away. Only the phone of the owner changes it, a station just shows why it is silent. */
@Composable
internal fun PresenceCard(ui: ScheduleUi.Alarms, tick: ClockTick, onAway: (LocalDate?) -> Unit) {
    val snapshot = ui.snapshot
    val awayUntil = snapshot.awayUntilUtcMs?.takeIf { it > tick.nowUtcMs }
    val canChange = snapshot.canEdit && !snapshot.isStation
    if (awayUntil == null && !canChange) return
    var picksDate by remember { mutableStateOf(false) }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (awayUntil == null) {
                Text(stringResource(R.string.away_hint))
            } else {
                Text(stringResource(R.string.away_until, formatMoment(awayUntil, tick.nowUtcMs, tick.style)))
                if (snapshot.alarms.none { it.draft.homeOnly.isNotEmpty() }) Text(stringResource(R.string.away_no_effect))
            }
            if (canChange) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (awayUntil != null) {
                        OutlinedButton({ onAway(null) }, enabled = !ui.isBusy) { Text(stringResource(R.string.away_end)) }
                    }
                    OutlinedButton({ picksDate = true }, enabled = !ui.isBusy) {
                        Text(stringResource(if (awayUntil == null) R.string.away_start else R.string.away_change))
                    }
                }
            }
        }
    }
    if (!picksDate) return
    val tomorrow = Instant.ofEpochMilli(tick.nowUtcMs).atZone(snapshot.zone).toLocalDate().plusDays(1)
    DateDialog(
        initial = null, first = tomorrow, tick.style.locale, onDismiss = { picksDate = false },
        question = stringResource(R.string.away_question),
    ) { date ->
        picksDate = false
        onAway(date)
    }
}
