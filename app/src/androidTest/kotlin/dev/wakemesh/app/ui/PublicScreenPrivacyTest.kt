package dev.wakemesh.app.ui

import android.view.KeyEvent
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import dev.wakemesh.app.R
import dev.wakemesh.app.ui.common.ClockTick
import dev.wakemesh.app.ui.common.TimeStyle
import dev.wakemesh.app.ui.common.WakeMeshTheme
import dev.wakemesh.app.ui.fake.FakePublicStationClient
import dev.wakemesh.app.ui.fake.FakeScheduleSession
import dev.wakemesh.app.ui.fake.ringingState
import dev.wakemesh.app.ui.publicstation.PublicNotice
import dev.wakemesh.app.ui.publicstation.PublicStationActions
import dev.wakemesh.app.ui.publicstation.PublicStationRoute
import dev.wakemesh.app.ui.publicstation.PublicStationScreen
import dev.wakemesh.app.ui.publicstation.PublicStationHolder
import dev.wakemesh.app.ui.publicstation.PublicStationUi
import dev.wakemesh.app.ui.publicstation.PublicTestTags
import dev.wakemesh.app.ui.publicstation.RingOrContent
import dev.wakemesh.app.ui.schedule.PrivateScheduleSession
import dev.wakemesh.app.ui.schedule.ScheduleHolder
import dev.wakemesh.app.ui.schedule.ScheduleRoute
import dev.wakemesh.app.ui.schedule.ScheduleUi
import dev.wakemesh.domain.publicapi.PublicAction
import dev.wakemesh.domain.publicapi.PublicReadiness
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.time.ZoneId
import java.util.Locale

/** T11: nothing private in the semantics tree, which is what TalkBack and other services can read. */
class PublicScreenPrivacyTest {
    @get:Rule
    val compose = createComposeRule()

    private val resources = InstrumentationRegistry.getInstrumentation().targetContext.resources
    private val scope = CoroutineScope(Dispatchers.Main.immediate)
    private val tick = ClockTick(1_798_700_400_000, TimeStyle(ZoneId.of("Asia/Jerusalem"), Locale.US, is24Hour = true))
    private val token = "opaque-token-value"

    @After
    fun tearDown() = scope.cancel()

    private fun spoken(node: SemanticsNode): List<String> {
        val config = node.config
        val own = config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } +
            config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() +
            listOfNotNull(
                config.getOrNull(SemanticsProperties.StateDescription),
                config.getOrNull(SemanticsProperties.TestTag),
                config.getOrNull(SemanticsProperties.PaneTitle),
                config.getOrNull(SemanticsActions.OnClick)?.label,
            )
        return own + node.children.flatMap(::spoken)
    }

    private fun allSpoken() = spoken(compose.onRoot(useUnmergedTree = true).fetchSemanticsNode())

    @Test
    fun ringingScreenExposesOnlyClockAndActions() {
        val ringing = PublicStationUi.Ringing(token, PublicAction.entries.toSet(), 600, null, emptySet(), null)
        compose.setContent { WakeMeshTheme { PublicStationScreen(ringing, tick, PublicStationActions({}, {}, {})) } }

        val time = "\u206609:00\u2069"
        assertEquals(
            setOf(
                time,
                resources.getString(R.string.public_clock_description, time),
                resources.getString(R.string.ring_stop),
                resources.getQuantityString(R.plurals.ring_snooze_minutes, 10, 10),
                PublicTestTags.CLOCK, PublicTestTags.STOP, PublicTestTags.SNOOZE,
            ),
            allSpoken().toSet(),
        )
    }

    @Test
    fun noPublicStateExposesTheToken() {
        val states = PublicNotice.entries.map { PublicStationUi.Ringing(token, setOf(PublicAction.STOP), 600, null, emptySet(), it) } +
            PublicStationUi.Ambient(PublicReadiness.READY, 50, false, null, null) +
            PublicStationUi.Snoozed(tick.nowUtcMs + 600_000, PublicNotice.OTHER_STATION_MAY_RING) +
            PublicStationUi.Disconnected
        val current = mutableStateOf(states.first())
        compose.setContent { WakeMeshTheme { PublicStationScreen(current.value, tick, PublicStationActions({}, {}, {})) } }

        states.forEach {
            current.value = it
            compose.waitForIdle()
            assertFalse("$it", allSpoken().any { text -> token in text })
        }
    }

    @Test
    fun disallowedActionIsNotInTheTree() {
        val ringing = PublicStationUi.Ringing(token, setOf(PublicAction.SNOOZE), 600, null, emptySet(), null)
        compose.setContent { WakeMeshTheme { PublicStationScreen(ringing, tick, PublicStationActions({}, {}, {})) } }

        compose.onNodeWithTag(PublicTestTags.SNOOZE).assertIsDisplayed()
        assertEquals(0, compose.onAllNodesWithTag(PublicTestTags.STOP).fetchSemanticsNodes().size)
    }

    @Test
    fun stopEndsTheRing() {
        val holder = PublicStationHolder(FakePublicStationClient(ringingState(token)), scope)
        compose.setContent { WakeMeshTheme { PublicStationRoute(holder, onUnlock = {}) } }

        compose.onNodeWithTag(PublicTestTags.STOP).performClick()

        compose.waitUntil { compose.onAllNodesWithTag(PublicTestTags.STOP).fetchSemanticsNodes().isEmpty() }
    }

    @Test
    fun aRingCoversTheEditorAndKeepsItsDraft() {
        val station = PublicStationHolder(FakePublicStationClient(ringingState(token)), scope)
        val session = FakeScheduleSession()
        val schedule = ScheduleHolder(MutableStateFlow<PrivateScheduleSession?>(session), scope)
        compose.runOnUiThread {
            schedule.create()
            schedule.change { it.copy(label = "Draft") }
        }
        compose.setContent { WakeMeshTheme { RingOrContent(station) { ScheduleRoute(session, schedule) {} } } }
        assertFalse(allSpoken().any { "Draft" in it })

        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        compose.onNodeWithTag(PublicTestTags.STOP).assertIsDisplayed()

        compose.onNodeWithTag(PublicTestTags.STOP).performClick()

        compose.waitUntil { compose.onAllNodesWithTag(PublicTestTags.STOP).fetchSemanticsNodes().isEmpty() }
        assertEquals("Draft", (schedule.ui.value as ScheduleUi.Editing).draft.label)
        compose.onNodeWithText(resources.getString(R.string.editor_title_new)).assertIsDisplayed()
    }

    @Test
    fun lostSessionRemovesPrivateContent() {
        val sessions = MutableStateFlow<PrivateScheduleSession?>(FakeScheduleSession())
        val holder = ScheduleHolder(sessions, scope)
        val session = mutableStateOf(sessions.value)
        var closed = false
        compose.setContent { WakeMeshTheme { ScheduleRoute(session.value, holder) { closed = true } } }
        compose.onNodeWithText("Work", substring = true).assertIsDisplayed()

        compose.runOnIdle {
            sessions.value = null
            session.value = null
        }
        compose.waitForIdle()

        assertTrue(allSpoken().isEmpty())
        assertTrue(closed)
    }
}
