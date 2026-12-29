package dev.eno2.openrgbremote

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import dev.eno2.openrgbremote.core.domain.model.ConnectionStatus
import dev.eno2.openrgbremote.core.domain.model.Server
import dev.eno2.openrgbremote.core.domain.testing.FakeConnectionRepository
import dev.eno2.openrgbremote.core.domain.testing.FakeServerRepository
import dev.eno2.openrgbremote.core.domain.usecase.ObserveServerOverviews
import dev.eno2.openrgbremote.feature.devices.DevicesActions
import dev.eno2.openrgbremote.feature.devices.DevicesScreen
import dev.eno2.openrgbremote.feature.devices.DevicesUiState
import dev.eno2.openrgbremote.sdk.testing.FakeOpenRgbServer
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
class DuplicateDeviceTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    @Config(qualifiers = "w400dp-h1200dp")
    fun `devices screen shows two devices with the same name, location and serial`() {
        val connections = FakeConnectionRepository()
        connections.statuses.value = mapOf(1L to ConnectionStatus.Connected(6, null, null))
        connections.devices.value = mapOf(
            1L to listOf(FakeOpenRgbServer.device(100, "Twin", 8), FakeOpenRgbServer.device(101, "Twin", 8)),
        )
        val servers = FakeServerRepository(listOf(Server(1, "PC", "192.168.1.20")))
        val overviews = runBlocking { ObserveServerOverviews(servers, connections)().first() }

        compose.setContent { DevicesScreen(DevicesUiState(loading = false, servers = overviews), DevicesActions()) }

        compose.onAllNodesWithContentDescription("Twin", substring = true).assertCountEquals(2)
    }
}
