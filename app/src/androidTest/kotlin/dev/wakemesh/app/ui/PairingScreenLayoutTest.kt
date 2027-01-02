package dev.wakemesh.app.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.LayoutDirection
import androidx.compose.ui.test.Locales
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.then
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.intl.LocaleList
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import androidx.test.espresso.Espresso
import androidx.test.platform.app.InstrumentationRegistry
import dev.wakemesh.app.R
import dev.wakemesh.app.ui.common.WakeMeshTheme
import dev.wakemesh.app.ui.pairing.Check
import dev.wakemesh.app.ui.pairing.LinkedDevice
import dev.wakemesh.app.ui.pairing.PairingActions
import dev.wakemesh.app.ui.pairing.PairingForm
import dev.wakemesh.app.ui.pairing.PairingScreen
import dev.wakemesh.app.ui.pairing.PairingUi
import dev.wakemesh.app.ui.pairing.StationRole
import dev.wakemesh.app.ui.pairing.readQr
import dev.wakemesh.runtime.core.CloudUse
import dev.wakemesh.runtime.core.PeerContact
import dev.wakemesh.runtime.core.PlanDelivery
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/** The owner compares the keys line by line, so a line must look the same on both devices. */
@RunWith(Parameterized::class)
class PairingScreenLayoutTest(private val language: Language, private val screen: Screen, private val fontScale: Float) {
    @get:Rule
    val compose = createComposeRule()

    /** As in KeyFingerprint.groups: eight groups of eight digits. */
    private val station = List(8) { "a%07x".format(it) }
    private val phone = List(8) { "b%07x".format(it) }
    private val clicks = mutableListOf<String>()
    private var ui by mutableStateOf<PairingUi>(
        PairingUi.Comparing(
            Check.Keys(station, phone), StationRole.BEDROOM, true, "SM-X130",
            replacesMember = true, leavesGroup = true, isConfirmed = false,
        ),
    )
    private val form = PairingForm()
    private var inputs = 0
    private var devices by mutableStateOf(emptyList<LinkedDevice>())
    private var mayNotRing = false
    private var cloud by mutableStateOf(CloudUse.UNAVAILABLE)
    private lateinit var texts: Map<Int, String>

    @Test
    fun keysAreWholeAndTheAnswersAreNotMixedUp() {
        show()
        (station + phone).forEach { group ->
            val line = compose.onNodeWithText(shown(group), substring = true)
            line.performScrollTo().assertIsDisplayed()
            val layout = mutableListOf<TextLayoutResult>()
            line.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { val _ = it(layout) }
            assertEquals(group, 1, layout.single().lineCount)
            // hasVisualOverflow compares with the offered width here, not with the glyphs.
            val text = layout.single()
            assertTrue(group, text.getLineRight(0) - text.getLineLeft(0) <= text.size.width)
            assertFalse(group, text.didOverflowHeight)
        }
        val first = compose.onNodeWithText(shown(station[0]), substring = true).getUnclippedBoundsInRoot()
        val second = compose.onNodeWithText(shown(station[1]), substring = true).getUnclippedBoundsInRoot()
        assertTrue(first.top < second.top)
        click(R.string.pair_different)
        click(R.string.pair_same)
        assertEquals(listOf("decline", "confirm"), clicks)
    }

    @Test
    fun theStationShowsItsAddressAndCanStop() {
        ui = PairingUi.Inviting("192.0.2.123", 41_234, deadlineMs = 0)
        show()
        listOf("192.0.2.123", "41234", "0:00").forEach {
            compose.onNodeWithText(it, substring = true).performScrollTo().assertIsDisplayed()
        }
        click(R.string.editor_cancel)
        assertEquals(listOf("cancel"), clicks)
    }

    @Test
    fun theCodeFitsTheScreenAndIsReadable() {
        val code = "WM1:" + "Ab3_-Zz9".repeat(20)
        ui = PairingUi.Inviting("192.0.2.123", 41_234, deadlineMs = 0, code)
        show()
        val image = compose.onNodeWithContentDescription(texts.getValue(R.string.pair_code_description)).performScrollTo()
        val bounds = image.getUnclippedBoundsInRoot()
        assertEquals(bounds.width.value, bounds.height.value, 1f)
        assertTrue("${bounds.width}", bounds.width >= 200.dp)
        val pixels = image.captureToImage().toPixelMap()
        val luma = ByteArray(pixels.width * pixels.height) {
            (pixels[it % pixels.width, it / pixels.width].luminance() * 255).toInt().toByte()
        }
        assertEquals(code, readQr(luma, pixels.width, pixels.width, pixels.height))
        // The address belongs to the other way, where the whole keys are compared.
        compose.onAllNodesWithText("192.0.2.123", substring = true).assertCountEquals(0)
    }

    @Test
    fun theKeyboardConnectsOnlyWithACompleteAddress() {
        ui = PairingUi.Idle
        show()
        val port = compose.onAllNodes(hasSetTextAction())[1]
        port.performScrollTo().performTextInput("41234")
        port.performImeAction()
        assertEquals(emptyList<String>(), clicks)
        compose.onAllNodes(hasSetTextAction())[0].performScrollTo().performTextInput("192.0.2.1")
        port.performScrollTo().performImeAction()
        assertEquals(listOf("join"), clicks)
        // Each of them keeps the session alive.
        assertEquals(2, inputs)
    }

    private fun linked(id: String, role: StationRole? = null, isSelf: Boolean = false, isLeaving: Boolean = false) =
        LinkedDevice(id, role, isSelf, isOwner = role == null, canControlRing = true, isLeaving)

    /** The window of a dialog has the language of the device, not the one of the test. */
    private fun inQuestion(text: Int) =
        compose.onNode(hasText(InstrumentationRegistry.getInstrumentation().targetContext.getString(text)) and hasAnyAncestor(isDialog()))

    /** Two stations of one place: the code on the button and in the question says which one goes. */
    @Test
    fun aStationIsRemovedOnlyAfterTheQuestion() {
        ui = PairingUi.Idle
        devices = listOf(
            linked("aaaa0001", isSelf = true), linked("1234bbbb", StationRole.BEDROOM), linked("1234cccc", StationRole.BEDROOM),
            linked("dddd-1", StationRole.OFFICE, isLeaving = true),
        )
        show()
        compose.onNodeWithText(texts.getValue(R.string.linked_leaving)).performScrollTo().assertIsDisplayed()
        // Neither the phone nor the station that is already leaving has the button.
        compose.onAllNodesWithText(texts.getValue(R.string.linked_remove)).assertCountEquals(2)
        val second = compose.onNode(hasContentDescription("CCCC", substring = true) and hasText(texts.getValue(R.string.linked_remove)) and hasClickAction())
        second.performScrollTo().performClick()
        compose.onNode(hasText("CCCC", substring = true) and hasAnyAncestor(isDialog())).assertIsDisplayed()
        inQuestion(R.string.editor_cancel).performClick()
        assertEquals(emptyList<String>(), clicks)

        second.performScrollTo().performClick()
        inQuestion(R.string.linked_remove).assertIsDisplayed().performClick()
        assertEquals(listOf("remove:1234cccc"), clicks)
        compose.onAllNodes(isDialog()).assertCountEquals(0)
    }

    /** The last known address is offered, and a text that is no address goes nowhere. */
    @Test
    fun anAddressIsEnteredOnlyForADeviceWithoutAConnection() {
        fun contact(isConnected: Boolean) = PeerContact(isConnected, lastUtcMs = null, PlanDelivery.UNKNOWN)
        ui = PairingUi.Idle
        devices = listOf(
            linked("aaaa0001", isSelf = true).copy(address = "192.0.2.1"),
            linked("1234bbbb", StationRole.BEDROOM).copy(contact = contact(true), address = "192.0.2.2"),
            linked("1234cccc", StationRole.OFFICE).copy(contact = contact(false), address = "192.0.2."),
        )
        show()
        compose.onNodeWithText("192.0.2.1", substring = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(texts.getValue(R.string.linked_connected), substring = true).performScrollTo().assertIsDisplayed()
        compose.onAllNodesWithText(texts.getValue(R.string.linked_enter_address)).assertCountEquals(1)
        click(R.string.linked_enter_address)
        inQuestion(R.string.linked_connect).assertIsDisplayed().assertIsNotEnabled()
        val field = compose.onNode(hasSetTextAction() and hasAnyAncestor(isDialog()))
        field.performImeAction()
        assertEquals(emptyList<String>(), clicks)
        field.performTextReplacement(" 192.0.2.33 ")
        inQuestion(R.string.linked_connect).assertIsDisplayed().performClick()
        assertEquals(listOf("connect:1234cccc:192.0.2.33"), clicks)
        compose.onAllNodes(isDialog()).assertCountEquals(0)

        // The device connects by itself while the question is open, and is lost again later.
        val before = devices
        click(R.string.linked_enter_address)
        compose.onAllNodes(isDialog()).assertCountEquals(1)
        devices = before.map { if (it.isSelf) it else it.copy(contact = contact(true)) }
        compose.onAllNodes(isDialog()).assertCountEquals(0)
        devices = before
        compose.onAllNodes(isDialog()).assertCountEquals(0)
        assertEquals(1, clicks.size)
    }

    /** The result would be closed before anybody has seen it. */
    @Test
    fun backDoesNotHideTheResultOfARemoval() {
        ui = PairingUi.Removing
        show()
        Espresso.pressBack()
        compose.waitForIdle()
        assertEquals(emptyList<String>(), clicks)
        ui = PairingUi.NotRemoved
        click(R.string.dialog_ok)
        assertEquals(listOf("cancel"), clicks)
        ui = PairingUi.ReplacingKey
        compose.waitForIdle()
        Espresso.pressBack()
        compose.waitForIdle()
        assertEquals(1, clicks.size)
        ui = PairingUi.KeyReplaced
        click(R.string.dialog_ok)
        assertEquals(2, clicks.size)
    }

    @Test
    fun aRiskOfThisDeviceIsShownAboveTheList() {
        ui = PairingUi.Idle
        mayNotRing = true
        devices = listOf(linked("aaaa-1", isSelf = true), linked("bbbb-1", StationRole.BEDROOM))
        show()
        compose.onNodeWithText(texts.getValue(R.string.linked_may_not_ring)).performScrollTo().assertIsDisplayed()
    }

    @Test
    fun aStationOnlyLooksAtTheGroup() {
        ui = PairingUi.Idle
        devices = listOf(linked("aaaa-1"), linked("bbbb-1", StationRole.BEDROOM, isSelf = true), linked("cccc-1", StationRole.OFFICE))
        show()
        compose.onNodeWithText(texts.getValue(R.string.linked_only_phone)).performScrollTo().assertIsDisplayed()
        listOf(R.string.linked_remove, R.string.linked_forget, R.string.key_replace).forEach {
            compose.onAllNodesWithText(texts.getValue(it)).assertCountEquals(0)
        }
    }

    /** The warnings are long: the answers must stay on the smallest screen with the largest font. */
    @Test
    fun theKeyIsReplacedOnlyAfterTheQuestion() {
        ui = PairingUi.Idle
        devices = listOf(linked("aaaa0001", isSelf = true), linked("1234bbbb", StationRole.BEDROOM))
        show()
        click(R.string.key_replace)
        inQuestion(R.string.editor_cancel).assertIsDisplayed().performClick()
        assertEquals(emptyList<String>(), clicks)
        click(R.string.key_replace)
        inQuestion(R.string.key_replace).assertIsDisplayed().performClick()
        assertEquals(listOf("key"), clicks)
        compose.onAllNodes(isDialog()).assertCountEquals(0)

        devices = devices.map { it.copy(awaitsKey = !it.isSelf) }
        compose.onNodeWithText(texts.getValue(R.string.linked_awaits_key), substring = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(texts.getValue(R.string.key_awaited)).performScrollTo().assertIsDisplayed()
        compose.onAllNodesWithText(texts.getValue(R.string.key_replace)).assertCountEquals(0)
    }

    /** The text of the consent is the longest one: the answers must stay on the smallest screen. */
    @Test
    fun theCloudIsTurnedOnOnlyAfterTheConsent() {
        ui = PairingUi.Idle
        devices = listOf(linked("aaaa0001", isSelf = true), linked("1234bbbb", StationRole.BEDROOM))
        show()
        compose.onAllNodesWithText(texts.getValue(R.string.cloud_title)).assertCountEquals(0)
        cloud = CloudUse.OFF
        click(R.string.cloud_turn_on)
        inQuestion(R.string.editor_cancel).assertIsDisplayed().performClick()
        assertEquals(emptyList<String>(), clicks)
        click(R.string.cloud_turn_on)
        inQuestion(R.string.cloud_agree).assertIsDisplayed().performClick()
        assertEquals(listOf("cloud:true"), clicks)
        cloud = CloudUse.ON
        compose.onAllNodes(isDialog()).assertCountEquals(0)
        click(R.string.cloud_turn_off)
        inQuestion(R.string.cloud_turn_off).assertIsDisplayed().performClick()
        assertEquals(listOf("cloud:true", "cloud:false"), clicks)
    }

    @Test
    fun aStationOnlySeesWhetherTheCloudIsOn() {
        ui = PairingUi.Idle
        cloud = CloudUse.ON
        devices = listOf(linked("aaaa0001"), linked("1234bbbb", StationRole.BEDROOM, isSelf = true))
        show()
        compose.onNodeWithText(texts.getValue(R.string.cloud_on)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(texts.getValue(R.string.cloud_only_phone)).performScrollTo().assertIsDisplayed()
        compose.onAllNodesWithText(texts.getValue(R.string.cloud_turn_off)).assertCountEquals(0)
    }

    @Test
    fun aStationWithAnotherGroupIsShown() {
        ui = PairingUi.Idle
        val contact = PeerContact(isConnected = true, lastUtcMs = null, PlanDelivery.UNKNOWN)
        devices = listOf(linked("aaaa0001", isSelf = true), linked("1234bbbb", StationRole.BEDROOM).copy(contact = contact))
        show()
        compose.onAllNodesWithText(texts.getValue(R.string.linked_other_group), substring = true).assertCountEquals(0)
        devices = devices.map { if (it.isSelf) it else it.copy(contact = contact.copy(hasOtherGroup = true)) }
        compose.onNodeWithText(texts.getValue(R.string.linked_other_group), substring = true).performScrollTo().assertIsDisplayed()
    }

    @Test
    fun aRemovedStationIsForgottenOnlyAfterTheQuestion() {
        ui = PairingUi.Idle
        devices = listOf(linked("aaaa0001", isSelf = true), linked("1234bbbb", StationRole.BEDROOM), linked("1234cccc", StationRole.OFFICE, isLeaving = true))
        show()
        click(R.string.linked_forget)
        compose.onNode(hasText("CCCC", substring = true) and hasAnyAncestor(isDialog())).assertIsDisplayed()
        inQuestion(R.string.editor_cancel).assertIsDisplayed().performClick()
        assertEquals(emptyList<String>(), clicks)
        click(R.string.linked_forget)
        // It confirms its removal while the question is open.
        val before = devices
        devices = before.filter { !it.isLeaving }
        compose.onAllNodes(isDialog()).assertCountEquals(0)
        devices = before
        inQuestion(R.string.linked_forget).assertIsDisplayed().performClick()
        assertEquals(listOf("forget:1234cccc"), clicks)
    }

    private fun shown(group: String) = group.chunked(4).joinToString(" ")

    private fun click(text: Int) {
        val _ = compose.onNodeWithText(texts.getValue(text)).performScrollTo().assertIsDisplayed().performClick()
    }

    private fun show() {
        val override = DeviceConfigurationOverride.ForcedSize(DpSize(screen.widthDp.dp, screen.heightDp.dp)) then
            DeviceConfigurationOverride.FontScale(fontScale) then
            DeviceConfigurationOverride.Locales(LocaleList(language.tag)) then
            DeviceConfigurationOverride.LayoutDirection(language.direction)
        val actions = PairingActions(
            onInput = { inputs++ }, onInvite = {}, onScan = {}, onScanned = {}, onJoin = { clicks += "join" }, onSettings = {}, onDiary = {}, onUnlock = {}, onClose = {},
            onConfirm = { clicks += "confirm" }, onDecline = { clicks += "decline" }, onRemove = { clicks += "remove:$it" },
            onForget = { clicks += "forget:$it" }, onReplaceKey = { clicks += "key" }, onUseCloud = { clicks += "cloud:$it" },
            onConnect = { device, address -> clicks += "connect:$device:$address" }, onCancel = { clicks += "cancel" },
        )
        compose.setContent {
            DeviceConfigurationOverride(override) {
                texts = listOf(R.string.pair_code_description, R.string.pair_different, R.string.pair_same, R.string.editor_cancel, R.string.dialog_ok, R.string.linked_remove, R.string.linked_enter_address, R.string.linked_connected, R.string.linked_leaving, R.string.linked_only_phone, R.string.linked_may_not_ring, R.string.linked_forget, R.string.linked_awaits_key, R.string.linked_other_group, R.string.key_replace, R.string.key_awaited, R.string.cloud_title, R.string.cloud_on, R.string.cloud_only_phone, R.string.cloud_turn_on, R.string.cloud_turn_off).associateWith { stringResource(it) }
                WakeMeshTheme { PairingScreen(ui, form, actions, devices, mayNotRing, cloud) }
            }
        }
    }

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0} {1} font {2}")
        fun cases(): List<Array<Any>> = PublicScreenLayoutTest.cases()
    }
}
