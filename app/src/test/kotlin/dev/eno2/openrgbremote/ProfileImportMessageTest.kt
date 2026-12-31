package dev.eno2.openrgbremote

import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import dev.eno2.openrgbremote.feature.profiles.ProfilesActions
import dev.eno2.openrgbremote.feature.profiles.ProfilesMessage
import dev.eno2.openrgbremote.feature.profiles.ProfilesScreen
import dev.eno2.openrgbremote.feature.profiles.ProfilesUiState
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
class ProfileImportMessageTest {
    @get:Rule
    val compose = createComposeRule()

    private fun assertMessage(message: ProfilesMessage, text: String) {
        compose.setContent {
            ProfilesScreen(ProfilesUiState(loading = false, message = message), ProfilesActions())
        }
        compose.onNodeWithText(text).assertExists()
    }

    private fun assertTooLargeMessage(text: String) = assertMessage(ProfilesMessage.ImportTooLarge, text)

    @Test
    fun `oversized import message in English`() =
        assertTooLargeMessage("The file is too large (maximum: 1,000,000 bytes).")

    @Test
    @Config(qualifiers = "de")
    fun `oversized import message in German`() =
        assertTooLargeMessage("Die Datei ist zu groß (maximal: 1.000.000 Byte).")

    @Test
    fun `complete import message is unchanged`() =
        assertMessage(ProfilesMessage.Imported(3), "3 profiles imported")

    @Test
    fun `partial import message in English`() =
        assertMessage(ProfilesMessage.Imported(3, skipped = 2), "3 profiles imported, 2 skipped")

    @Test
    @Config(qualifiers = "de")
    fun `partial import message in German`() =
        assertMessage(ProfilesMessage.Imported(1, skipped = 1), "1 Profil importiert, 1 übersprungen")
}
