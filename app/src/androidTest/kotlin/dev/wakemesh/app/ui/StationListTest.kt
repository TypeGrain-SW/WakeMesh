package dev.wakemesh.app.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.test.platform.app.InstrumentationRegistry
import dev.wakemesh.app.R
import dev.wakemesh.app.ui.common.ClockTick
import dev.wakemesh.app.ui.common.TimeStyle
import dev.wakemesh.app.ui.common.WakeMeshTheme
import dev.wakemesh.app.ui.fake.sampleSnapshot
import dev.wakemesh.app.ui.schedule.AlarmDraft
import dev.wakemesh.app.ui.schedule.AlarmEditorScreen
import dev.wakemesh.app.ui.schedule.AlarmListScreen
import dev.wakemesh.app.ui.schedule.EditorActions
import dev.wakemesh.app.ui.schedule.ListActions
import dev.wakemesh.app.ui.schedule.ScheduleUi
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/** A station shows its alarms, but changes them only after one more confirmation. */
class StationListTest {
    @get:Rule
    val compose = createComposeRule()

    private fun text(id: Int) = InstrumentationRegistry.getInstrumentation().targetContext.getString(id)

    @Test
    fun aStationOffersTheConfirmationInsteadOfEditing() {
        val clicks = mutableListOf<String>()
        var snapshot by mutableStateOf(sampleSnapshot().copy(canEdit = false, issues = emptySet()))
        val tick = ClockTick(1_798_700_400_000, TimeStyle(ZoneId.of("Asia/Jerusalem"), Locale.US, is24Hour = true))
        val actions = ListActions(
            onCreate = { clicks += "create" }, onEdit = { clicks += "edit" }, onSkip = { _, _, _ -> clicks += "skip" },
            onFix = {}, onDevices = {}, onUnlockEditing = { clicks += "unlock" }, onClose = {},
        )
        val alarm = snapshot.alarms.first()
        snapshot = snapshot.copy(alarms = listOf(alarm.copy(skippedDates = listOf(LocalDate.of(2027, 1, 3)))))
        compose.setContent { WakeMeshTheme { AlarmListScreen(ScheduleUi.Alarms(snapshot), tick, actions) } }

        compose.onNodeWithText(text(R.string.schedule_station)).assertExists()
        compose.onNodeWithText(text(R.string.schedule_add)).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.alarm_skipped).substringBefore("%"), substring = true).assertExists()
        // Devices, close and the confirmation. No alarm can be opened or skipped.
        assertEquals(3, compose.onAllNodes(hasClickAction() and isEnabled()).fetchSemanticsNodes().size)
        compose.onNodeWithText(text(R.string.pair_unlock)).performClick()
        assertEquals(listOf("unlock"), clicks)

        snapshot = snapshot.copy(canEdit = true)
        compose.onNodeWithText(text(R.string.schedule_station)).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.schedule_add)).performClick()
        assertEquals(listOf("unlock", "create"), clicks)
    }

    private val tick = ClockTick(1_798_700_400_000, TimeStyle(ZoneId.of("Asia/Jerusalem"), Locale.US, is24Hour = true))

    /** station-o has not confirmed the last changes, station-b has. Both belong to the alarm. */
    @Test
    fun everyStationOfAnAlarmShowsItsOwnState() {
        val snapshot = sampleSnapshot().copy(issues = emptySet())
        val actions = ListActions({}, {}, { _, _, _ -> }, {}, {}, {}, {})
        compose.setContent { WakeMeshTheme { AlarmListScreen(ScheduleUi.Alarms(snapshot), tick, actions) } }

        fun reach(vararg parts: String) {
            val line = parts.map { hasText(it, substring = true) }.reduce { all, next -> all and next }
            val _ = compose.onNode(hasScrollToNodeAction()).performScrollToNode(line)
        }
        reach(text(R.string.plan_waiting).substringAfter("%1\$s"))
        compose.onNodeWithText(text(R.string.plan_unknown).substringAfter("%1\$s"), substring = true).assertDoesNotExist()
        reach(text(R.string.pair_role_bedroom), text(R.string.armed_yes), text(R.string.risk_none))
        reach(text(R.string.pair_role_office), text(R.string.contact_unknown), text(R.string.risk_may_not_ring))
    }

    @Test
    fun aRemovedStationThatMayStillRingIsShown() {
        val sample = sampleSnapshot().copy(issues = emptySet())
        val snapshot = sample.copy(
            devices = sample.devices.filter { it.deviceId == "station-o" }.map { it.copy(isLeaving = true, contact = null) },
            alarms = emptyList(),
        )
        val actions = ListActions({}, {}, { _, _, _ -> }, {}, {}, {}, {})
        compose.setContent { WakeMeshTheme { AlarmListScreen(ScheduleUi.Alarms(snapshot), tick, actions) } }
        compose.onNodeWithText(text(R.string.linked_leaving), substring = true).assertExists()
        compose.onNodeWithText(text(R.string.pair_role_office), substring = true).assertExists()
    }

    @Test
    fun aStationTellsThatItWasRemoved() {
        var snapshot by mutableStateOf(sampleSnapshot().copy(issues = emptySet(), devices = emptyList(), alarms = emptyList(), wasRemoved = true))
        val actions = ListActions({}, {}, { _, _, _ -> }, {}, {}, {}, {}, onRemovalSeen = { snapshot = snapshot.copy(wasRemoved = false) })
        compose.setContent { WakeMeshTheme { AlarmListScreen(ScheduleUi.Alarms(snapshot), tick, actions) } }
        compose.onNodeWithText(text(R.string.removed_notice)).assertExists()
        compose.onNodeWithText(text(R.string.removed_seen)).performClick()
        compose.onNodeWithText(text(R.string.removed_notice)).assertDoesNotExist()
    }

    @Test
    fun anAlarmOfThePhoneIsNotChangedOnAStation() {
        val sample = sampleSnapshot().copy(issues = emptySet())
        val snapshot = sample.copy(
            devices = sample.devices.map { it.copy(isSelf = !it.isOwner && it.deviceId == "station-b") },
            selfId = "station-b",
            alarms = sample.alarms.map { it.copy(canChange = false) },
        )
        val actions = ListActions({}, {}, { _, _, _ -> }, {}, {}, {}, {})
        compose.setContent { WakeMeshTheme { AlarmListScreen(ScheduleUi.Alarms(snapshot), tick, actions) } }
        compose.onNodeWithText(text(R.string.alarm_of_phone), substring = true).assertExists()
        // Add, devices and close. Only the phone says that the owner is away.
        assertEquals(3, compose.onAllNodes(hasClickAction() and isEnabled()).fetchSemanticsNodes().size)
        compose.onNodeWithText(text(R.string.plan_waiting).substringAfter("%1\$s"), substring = true).assertDoesNotExist()
    }

    @Test
    fun aStationIsChosenInTheEditor() {
        val snapshot = sampleSnapshot().copy(awayUntilUtcMs = tick.nowUtcMs + 86_400_000)
        var draft by mutableStateOf(AlarmDraft(targets = mapOf(snapshot.selfId to 0)))
        val actions = EditorActions(onChange = { draft = it(draft) }, {}, {}, {}, {}, {}, {})
        compose.setContent {
            WakeMeshTheme { AlarmEditorScreen(ScheduleUi.Editing(draft, snapshot, emptySet(), false, null, null), tick, actions) }
        }
        compose.onNodeWithText(text(R.string.pair_role_office), substring = true).performScrollTo().performClick()
        compose.onNodeWithText(text(R.string.station_self)).performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals(mapOf("station-o" to 0), draft.targets)

        val away = text(R.string.away_until).substringBefore("%")
        compose.onNodeWithText(away, substring = true).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.editor_home_only_all)).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.editor_home_only).substringBefore("%"), substring = true).performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals(setOf("station-o"), draft.homeOnly)
        compose.onNodeWithText(text(R.string.editor_home_only_all)).assertExists()
        compose.onNodeWithText(away, substring = true).assertExists()
        // The first row with this name chooses the station, the second one its silence.
        val _ = compose.onAllNodes(hasText(text(R.string.pair_role_office), substring = true) and isToggleable())[0].performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals(emptySet<String>(), draft.homeOnly)
    }

    @Test
    fun theOwnerSaysToBeAwayAndComesBack() {
        val sample = sampleSnapshot().copy(issues = emptySet())
        var snapshot by mutableStateOf(sample)
        val returns = mutableListOf<LocalDate?>()
        val actions = ListActions({}, {}, { _, _, _ -> }, {}, {}, {}, {}, onAway = { returns += it })
        compose.setContent { WakeMeshTheme { AlarmListScreen(ScheduleUi.Alarms(snapshot), tick, actions) } }

        compose.onNodeWithText(text(R.string.away_start)).performClick()
        compose.onNodeWithText(text(R.string.away_question)).assertExists()
        // Nothing is chosen yet.
        compose.onNodeWithText(text(R.string.dialog_ok)).assertIsNotEnabled()
        compose.onNodeWithText(text(R.string.editor_cancel)).performClick()

        val alarm = sample.alarms.single()
        snapshot = sample.copy(
            awayUntilUtcMs = tick.nowUtcMs + 86_400_000,
            alarms = listOf(alarm.copy(status = alarm.status.map { it.copy(isSilent = true) })),
        )
        compose.onNodeWithText(text(R.string.away_no_effect)).assertExists()
        compose.onNodeWithText(text(R.string.away_change)).assertExists()
        compose.onNodeWithText(text(R.string.away_end)).performClick()
        assertEquals(listOf<LocalDate?>(null), returns)
        val _ = compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText(text(R.string.away_rings_nowhere)))

        // The time is over, although Core has sent nothing new.
        snapshot = snapshot.copy(awayUntilUtcMs = tick.nowUtcMs)
        val _ = compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText(text(R.string.away_start)))
        compose.onNodeWithText(text(R.string.away_end)).assertDoesNotExist()
    }

    @Test
    fun aStationShowsThatTheOwnerIsAway() {
        val sample = sampleSnapshot().copy(issues = emptySet())
        val snapshot = sample.copy(
            devices = sample.devices.map { it.copy(isSelf = it.deviceId == "station-b") },
            selfId = "station-b", awayUntilUtcMs = tick.nowUtcMs + 86_400_000,
        )
        val actions = ListActions({}, {}, { _, _, _ -> }, {}, {}, {}, {})
        compose.setContent { WakeMeshTheme { AlarmListScreen(ScheduleUi.Alarms(snapshot), tick, actions) } }
        compose.onNodeWithText(text(R.string.away_until).substringBefore("%"), substring = true).assertExists()
        compose.onNodeWithText(text(R.string.away_end)).assertDoesNotExist()
    }
}
