package dev.eno2.openrgbremote

import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import dev.eno2.openrgbremote.core.domain.model.ConnectionStatus
import dev.eno2.openrgbremote.feature.devicedetail.DetailActions
import dev.eno2.openrgbremote.feature.devicedetail.DetailMessage
import dev.eno2.openrgbremote.feature.devicedetail.DeviceDetailScreen
import dev.eno2.openrgbremote.feature.devicedetail.DeviceDetailUiState
import dev.eno2.openrgbremote.sdk.model.Zone
import dev.eno2.openrgbremote.sdk.model.ZoneType
import dev.eno2.openrgbremote.sdk.testing.FakeOpenRgbServer
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.test.assertEquals

@RunWith(RobolectricTestRunner::class)
class ZoneResizeTest {
    @get:Rule
    val compose = createComposeRule()

    private val resized = mutableListOf<Pair<Int, Int>>()

    private fun show(status: ConnectionStatus = ConnectionStatus.Connected(6, null, null), max: Long = 120, message: DetailMessage? = null) {
        val device = FakeOpenRgbServer.device(1, "Board", 0).copy(
            zones = listOf(
                Zone("Fixed", ZoneType.LINEAR, ZoneType.LINEAR.raw, 4, 4, 4),
                Zone("Header", ZoneType.LINEAR, ZoneType.LINEAR.raw, 2, max, 0),
            ),
        )
        compose.setContent {
            DeviceDetailScreen(
                DeviceDetailUiState(loading = false, device = device, status = status, message = message),
                DetailActions(onResizeZone = { zone, size -> resized += zone to size }),
            )
        }
        // The default screen is kept small on purpose: under Robolectric a dialog with a text field
        // never becomes idle on a tall one. So the zone has to be scrolled into view.
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Header"))
    }

    private fun openDialog() = compose.onNodeWithContentDescription("Change size of Header").performClick()

    @Test
    fun `only resizable zones have a resize button`() {
        show()
        compose.onNodeWithContentDescription("Change size of Header").assertExists()
        compose.onNodeWithContentDescription("Change size of Fixed").assertDoesNotExist()
    }

    @Test
    fun `no resize button while disconnected`() {
        show(status = ConnectionStatus.Offline)
        compose.onNodeWithContentDescription("Change size of Header").assertDoesNotExist()
    }

    @Test
    fun `invalid sizes cannot be saved`() {
        show()
        openDialog()
        for (input in listOf("", "1", "121", "-5", "abc", "99999999999")) {
            compose.onNode(hasSetTextAction()).performTextReplacement(input)
            compose.onNodeWithText("Save").assertIsNotEnabled()
        }
        assertEquals(emptyList(), resized)
    }

    @Test
    fun `a valid size is passed on and closes the dialog`() {
        show()
        openDialog()
        compose.onNode(hasSetTextAction()).performTextReplacement("30")
        compose.onNodeWithText("Save").assertIsEnabled().performClick()
        assertEquals(listOf(1 to 30), resized)
        compose.onNode(hasSetTextAction()).assertDoesNotExist()
    }

    @Test
    fun `an unbounded maximum is capped at 65535`() {
        show(max = 0xFFFFFFFFL)
        compose.onNodeWithText("Adjustable size: 2–65535 LEDs").assertExists()
        openDialog()
        compose.onNode(hasSetTextAction()).performTextReplacement("65536")
        compose.onNodeWithText("Save").assertIsNotEnabled()
        compose.onNode(hasSetTextAction()).performTextReplacement("65535")
        compose.onNodeWithText("Save").assertIsEnabled()
    }

    @Test
    fun `a failed resize shows a snackbar`() {
        show(message = DetailMessage.RESIZE_FAILED)
        compose.onNodeWithText("The zone size could not be changed.").assertExists()
    }
}
