package dev.wakemesh.app.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.LayoutDirection
import androidx.compose.ui.test.Locales
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.then
import androidx.compose.ui.text.intl.LocaleList
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import dev.wakemesh.app.R
import dev.wakemesh.app.ui.common.WakeMeshTheme
import dev.wakemesh.app.ui.diary.DiaryScreen
import dev.wakemesh.app.ui.diary.DiaryUi
import dev.wakemesh.app.ui.diary.Saving
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

@RunWith(Parameterized::class)
class DiaryScreenLayoutTest(private val language: Language, private val screen: Screen, private val fontScale: Float) {
    @get:Rule
    val compose = createComposeRule()

    private val lines = List(300) { "${1_800_000_000_000 + it} 1000 b00t alive ready=true" }
    private val clicks = mutableListOf<String>()
    private var ui by mutableStateOf<DiaryUi>(DiaryUi.Shown(lines))
    private lateinit var texts: Map<Int, String>

    @Test
    fun theWholeDiaryCanBeReadAndThenSaved() {
        show()
        val list = compose.onNode(hasScrollToNodeAction())
        list.performScrollToNode(hasText(lines.last()))
        compose.onNodeWithText(lines.last()).assertIsDisplayed()
        list.performScrollToNode(hasText(texts.getValue(R.string.diary_title)))
        click(R.string.diary_save)
        click(R.string.diary_back)
        assertEquals(listOf("save", "close"), clicks)

        ui = DiaryUi.Shown(lines, Saving.Running)
        compose.onNodeWithText(texts.getValue(R.string.diary_save)).assertIsNotEnabled()
        ui = DiaryUi.Shown(lines, Saving.Done("WakeMesh/diary.txt"))
        compose.onNodeWithText("WakeMesh/diary.txt", substring = true).performScrollTo().assertIsDisplayed()
        ui = DiaryUi.Unavailable
        compose.onNodeWithText(texts.getValue(R.string.diary_unavailable)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(texts.getValue(R.string.diary_save)).assertDoesNotExist()
    }

    private fun click(text: Int) {
        val _ = compose.onNodeWithText(texts.getValue(text)).performScrollTo().assertIsDisplayed().performClick()
    }

    private fun show() {
        val override = DeviceConfigurationOverride.ForcedSize(DpSize(screen.widthDp.dp, screen.heightDp.dp)) then
            DeviceConfigurationOverride.FontScale(fontScale) then
            DeviceConfigurationOverride.Locales(LocaleList(language.tag)) then
            DeviceConfigurationOverride.LayoutDirection(language.direction)
        compose.setContent {
            DeviceConfigurationOverride(override) {
                texts = listOf(R.string.diary_title, R.string.diary_save, R.string.diary_back, R.string.diary_unavailable)
                    .associateWith { stringResource(it) }
                WakeMeshTheme { DiaryScreen(ui, { clicks += "save" }, { clicks += "close" }) }
            }
        }
    }

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0} {1} font {2}")
        fun cases(): List<Array<Any>> = PublicScreenLayoutTest.cases()
    }
}
