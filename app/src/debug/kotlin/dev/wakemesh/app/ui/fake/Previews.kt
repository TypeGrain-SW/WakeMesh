package dev.wakemesh.app.ui.fake

import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.tooling.preview.Preview
import dev.wakemesh.app.ui.common.ClockTick
import dev.wakemesh.app.ui.common.TimeStyle
import dev.wakemesh.app.ui.common.WakeMeshTheme
import dev.wakemesh.app.ui.publicstation.PublicNotice
import dev.wakemesh.app.ui.publicstation.PublicStationActions
import dev.wakemesh.app.ui.publicstation.PublicStationScreen
import dev.wakemesh.app.ui.publicstation.PublicStationUi
import dev.wakemesh.app.ui.schedule.AlarmEditorScreen
import dev.wakemesh.app.ui.schedule.AlarmListScreen
import dev.wakemesh.app.ui.schedule.EditorActions
import dev.wakemesh.app.ui.schedule.ListActions
import dev.wakemesh.app.ui.schedule.ScheduleUi
import dev.wakemesh.domain.publicapi.PublicAction
import dev.wakemesh.domain.publicapi.PublicReadiness
import java.time.ZoneId
import java.util.Locale

private const val TABLET = "spec:width=601dp,height=962dp"
private const val TABLET_WIDE = "spec:width=962dp,height=601dp"
private const val NOW = 1_798_700_400_000

@Preview(name = "en", locale = "en", device = TABLET)
@Preview(name = "ru wide", locale = "ru", device = TABLET_WIDE)
@Preview(name = "he", locale = "iw", device = TABLET)
@Preview(name = "ru large font", locale = "ru", device = "spec:width=320dp,height=480dp", fontScale = 2f)
private annotation class StationPreviews

private val noActions = PublicStationActions({}, {}, {})

@Composable
private fun previewTick() = ClockTick(
    NOW,
    TimeStyle(
        ZoneId.of("Asia/Jerusalem"),
        LocalConfiguration.current.locales[0] ?: Locale.ENGLISH,
        is24Hour = true,
    ),
)

@StationPreviews
@Composable
private fun AmbientPreview() = WakeMeshTheme {
    PublicStationScreen(PublicStationUi.Ambient(PublicReadiness.READY, 80, true, null, null), previewTick(), noActions)
}

@StationPreviews
@Composable
private fun RingingPreview() = WakeMeshTheme {
    val ringing = PublicStationUi.Ringing("t", PublicAction.entries.toSet(), 600, null, emptySet(), PublicNotice.FAILED)
    PublicStationScreen(ringing, previewTick(), noActions)
}

@StationPreviews
@Composable
private fun SnoozedPreview() = WakeMeshTheme {
    val snoozed = PublicStationUi.Snoozed(NOW + 600_000, PublicNotice.OTHER_STATION_MAY_RING)
    PublicStationScreen(snoozed, previewTick(), noActions)
}

@StationPreviews
@Composable
private fun AlarmListPreview() = WakeMeshTheme {
    Surface { AlarmListScreen(ScheduleUi.Alarms(sampleSnapshot()), previewTick(), ListActions({}, {}, { _, _, _ -> }, {}, {}, {}, {})) }
}

@StationPreviews
@Composable
private fun EditorPreview() = WakeMeshTheme {
    val snapshot = sampleSnapshot()
    val ui = ScheduleUi.Editing(snapshot.alarms.first().draft, snapshot, emptySet(), false, null, null)
    Surface { AlarmEditorScreen(ui, previewTick(), EditorActions({}, {}, {}, {}, {}, {}, {})) }
}
