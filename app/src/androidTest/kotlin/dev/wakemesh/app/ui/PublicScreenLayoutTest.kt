package dev.wakemesh.app.ui

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.LayoutDirection
import androidx.compose.ui.test.Locales
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.then
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.intl.LocaleList
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import dev.wakemesh.app.ui.common.ClockTick
import dev.wakemesh.app.ui.common.TimeStyle
import dev.wakemesh.app.ui.common.WakeMeshTheme
import dev.wakemesh.app.ui.publicstation.PublicNotice
import dev.wakemesh.app.ui.publicstation.PublicStationActions
import dev.wakemesh.app.ui.publicstation.PublicStationScreen
import dev.wakemesh.app.ui.publicstation.PublicStationUi
import dev.wakemesh.app.ui.publicstation.PublicTestTags
import dev.wakemesh.domain.publicapi.PublicAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.time.ZoneId
import java.util.Locale

enum class Language(val tag: String, val stop: String, val snooze: String, val direction: LayoutDirection) {
    ENGLISH("en-US", "Stop", "Snooze for 10 minutes", LayoutDirection.Ltr),
    RUSSIAN("ru-RU", "Остановить", "Отложить на 10 минут", LayoutDirection.Ltr),
    HEBREW("he-IL", "עצירה", "דחייה ב־10 דקות", LayoutDirection.Rtl),
}

/** A plain class: a value class such as DpSize changes the constructor, and JUnit cannot call it. */
data class Screen(val widthDp: Int, val heightDp: Int) {
    override fun toString() = "${widthDp}x$heightDp"
}

/** T20: Stop and Snooze are visible without scrolling, large, readable in full and never swapped. */
@RunWith(Parameterized::class)
class PublicScreenLayoutTest(private val language: Language, private val screen: Screen, private val fontScale: Float) {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun stopAndSnoozeAreVisibleAndNotMixedUp() {
        val clicks = mutableListOf<String>()
        val ui = PublicStationUi.Ringing("t", PublicAction.entries.toSet(), 600, null, emptySet(), PublicNotice.FAILED)
        val tick = ClockTick(
            1_798_700_400_000,
            TimeStyle(ZoneId.of("Asia/Jerusalem"), Locale.forLanguageTag(language.tag), is24Hour = true),
        )
        val override = DeviceConfigurationOverride.ForcedSize(DpSize(screen.widthDp.dp, screen.heightDp.dp)) then
            DeviceConfigurationOverride.FontScale(fontScale) then
            DeviceConfigurationOverride.Locales(LocaleList(language.tag)) then
            DeviceConfigurationOverride.LayoutDirection(language.direction)
        compose.setContent {
            DeviceConfigurationOverride(override) {
                WakeMeshTheme {
                    PublicStationScreen(ui, tick, PublicStationActions({ clicks += "stop" }, { clicks += "snooze" }, {}))
                }
            }
        }

        val stop = compose.onNodeWithTag(PublicTestTags.STOP)
        val snooze = compose.onNodeWithTag(PublicTestTags.SNOOZE)
        stop.assertTextEquals(language.stop)
        snooze.assertTextEquals(language.snooze)
        listOf(stop, snooze).forEach {
            it.assertIsDisplayed().assertHasClickAction().assertHeightIsAtLeast(72.dp).assertWidthIsAtLeast(120.dp)
        }
        assertSeparated(stop, snooze)
        listOf(PublicTestTags.STOP, PublicTestTags.SNOOZE).forEach(::assertTextFits)
        stop.performClick()
        snooze.performClick()
        assertEquals(listOf("stop", "snooze"), clicks)
    }

    private fun assertSeparated(stop: SemanticsNodeInteraction, snooze: SemanticsNodeInteraction) {
        val a = stop.getUnclippedBoundsInRoot()
        val b = snooze.getUnclippedBoundsInRoot()
        val horizontal = maxOf(a.left - b.right, b.left - a.right)
        val vertical = maxOf(a.top - b.bottom, b.top - a.bottom)
        assertTrue("gap $horizontal x $vertical", maxOf(horizontal, vertical) >= 24.dp)
        assertTrue(a.width > 0.dp && a.height > 0.dp)
    }

    private fun assertTextFits(buttonTag: String) {
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNode(hasAnyAncestor(hasTestTag(buttonTag)), useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { val _ = it(layouts) }
        assertFalse(buttonTag, layouts.single().hasVisualOverflow)
    }

    companion object {
        private val screens = listOf(
            Screen(320, 480),
            Screen(480, 320),
            Screen(600, 960),
            Screen(962, 601),
        )

        @JvmStatic
        @Parameterized.Parameters(name = "{0} {1} font {2}")
        fun cases(): List<Array<Any>> = Language.entries.flatMap { language ->
            screens.flatMap { screen -> listOf(1f, 2f).map { arrayOf(language, screen, it) } }
        }
    }
}
