package dev.eno2.openrgbremote

import androidx.lifecycle.SavedStateHandle
import dev.eno2.openrgbremote.core.domain.model.ConnectionStatus
import dev.eno2.openrgbremote.core.domain.model.DeviceKey
import dev.eno2.openrgbremote.core.domain.model.Server
import dev.eno2.openrgbremote.core.domain.testing.FakeConnectionRepository
import dev.eno2.openrgbremote.core.domain.testing.FakeEffectController
import dev.eno2.openrgbremote.core.domain.testing.FakeLightingRepository
import dev.eno2.openrgbremote.core.domain.testing.FakeProfileRepository
import dev.eno2.openrgbremote.core.domain.testing.FakeServerRepository
import dev.eno2.openrgbremote.core.domain.testing.FakeSshCredentials
import dev.eno2.openrgbremote.core.domain.usecase.DeleteServer
import dev.eno2.openrgbremote.core.domain.usecase.ObserveDevice
import dev.eno2.openrgbremote.core.domain.usecase.ObserveServerOverviews
import dev.eno2.openrgbremote.core.domain.usecase.SaveProfile
import dev.eno2.openrgbremote.core.effects.EffectId
import dev.eno2.openrgbremote.core.domain.model.EffectConfig
import dev.eno2.openrgbremote.core.domain.model.EffectState
import dev.eno2.openrgbremote.core.effects.EffectParams
import dev.eno2.openrgbremote.feature.devicedetail.DetailMessage
import dev.eno2.openrgbremote.feature.devicedetail.DeviceDetailViewModel
import dev.eno2.openrgbremote.feature.effects.EffectSettingsViewModel
import dev.eno2.openrgbremote.feature.servers.ServersViewModel
import dev.eno2.openrgbremote.sdk.testing.RealDevices
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ScreenViewModelsTest {
    @get:Rule val main = MainDispatcherRule()

    private val keyboard = RealDevices.all()[0]
    private val keyboardKey = DeviceKey.of(1, keyboard)
    private val servers = FakeServerRepository(listOf(Server(1, "PC", "h")))
    private val connections = FakeConnectionRepository()
    private val credentials = FakeSshCredentials()
    private val lighting = FakeLightingRepository()
    private val effects = FakeEffectController()
    private val overviews = ObserveServerOverviews(servers, connections)

    private fun TestScope.detail(encodedKey: String): DeviceDetailViewModel {
        val vm = DeviceDetailViewModel(SavedStateHandle(mapOf("key" to encodedKey)), ObserveDevice(overviews), lighting, effects)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }
        return vm
    }

    private fun TestScope.settings(effect: EffectId = EffectId.BREATHING): EffectSettingsViewModel {
        val profiles = FakeProfileRepository()
        val vm = EffectSettingsViewModel(SavedStateHandle(mapOf("effect" to effect.name)), overviews, effects, effects, profiles, SaveProfile(profiles))
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }
        return vm
    }

    private fun TestScope.serversVm(): ServersViewModel {
        val vm = ServersViewModel(overviews, servers, connections, DeleteServer(servers, credentials))
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }
        return vm
    }

    // DeviceDetailViewModel

    @Test
    fun `detail maps a connected device into its state`() = runTest {
        connections.statuses.value = mapOf(1L to ConnectionStatus.Connected(6, null, null))
        connections.devices.value = mapOf(1L to listOf(keyboard))
        val state = detail(keyboardKey.encode()).state.value
        assertEquals(false, state.loading)
        assertEquals(keyboard.name, state.device?.name)
        assertEquals("PC", state.serverName)
        assertEquals(keyboard.name, state.keyName)
        assertNull(state.message)
    }

    @Test
    fun `detail without a valid key stays empty and ignores actions`() = runTest {
        val vm = detail("not-a-key")
        assertNull(vm.state.value.device)
        assertEquals(ConnectionStatus.Offline, vm.state.value.status)
        assertEquals("", vm.state.value.keyName)
        vm.saveActiveMode()
        vm.selectMode(0)
        assertTrue(lighting.calls.isEmpty())
        assertTrue(effects.calls.isEmpty())
    }

    @Test
    fun `detail reports an unreachable device and clears the message`() = runTest {
        connections.statuses.value = mapOf(1L to ConnectionStatus.Connected(6, null, null))
        connections.devices.value = mapOf(1L to listOf(keyboard))
        val vm = detail(keyboardKey.encode())
        lighting.modeSucceeds = false
        vm.saveActiveMode()
        assertEquals(DetailMessage.DEVICE_UNREACHABLE, vm.state.value.message)
        vm.messageShown()
        assertNull(vm.state.value.message)
        vm.updateActiveMode(vm.state.value.device!!.modes[0])
        assertEquals(DetailMessage.DEVICE_UNREACHABLE, vm.state.value.message)
    }

    @Test
    fun `resizing a zone stops a running effect first`() = runTest {
        connections.statuses.value = mapOf(1L to ConnectionStatus.Connected(6, null, null))
        connections.devices.value = mapOf(1L to listOf(keyboard))
        effects.start(EffectConfig(EffectId.BREATHING))
        effects.calls.clear()
        val order = mutableListOf<String>()
        lighting.onResize = { order += effects.calls }
        val vm = detail(keyboardKey.encode())
        vm.resizeZone(1, 30)
        assertEquals(listOf("resize Debug Keyboard 1 30"), lighting.calls)
        assertEquals(listOf("stop"), order, "stopped before the resize")
        assertEquals(EffectState.Idle, effects.state.value)
        assertNull(vm.state.value.message)
    }

    @Test
    fun `a failed resize is reported`() = runTest {
        connections.statuses.value = mapOf(1L to ConnectionStatus.Connected(6, null, null))
        connections.devices.value = mapOf(1L to listOf(keyboard))
        lighting.resizeSucceeds = false
        val vm = detail(keyboardKey.encode())
        vm.resizeZone(1, 30)
        assertEquals(DetailMessage.RESIZE_FAILED, vm.state.value.message)
    }

    // EffectSettingsViewModel

    @Test
    fun `settings start with the effect defaults and no devices`() = runTest {
        val vm = settings()
        val state = vm.state.value
        assertEquals(EffectId.BREATHING, state.config.effect)
        assertEquals(false, state.running)
        assertEquals(false, state.loading)
        assertTrue(state.devices.isEmpty())
        assertEquals(EffectId.BREATHING.defaultColors, state.palette)
    }

    @Test
    fun `settings clamp speed brightness and colour count`() = runTest {
        val vm = settings()
        vm.setSpeed(100f)
        assertEquals(EffectParams.MAX_SPEED, vm.state.value.config.params.speed)
        vm.setSpeed(-1f)
        assertEquals(EffectParams.MIN_SPEED, vm.state.value.config.params.speed)
        vm.setBrightness(5f)
        assertEquals(1f, vm.state.value.config.params.brightness)
        vm.setBrightness(-5f)
        assertEquals(0f, vm.state.value.config.params.brightness)
        repeat(20) { vm.addColor() }
        assertEquals(EffectParams.MAX_COLORS, vm.state.value.palette.size)
        repeat(20) { vm.removeColor(0) }
        assertEquals(1, vm.state.value.palette.size)
        vm.setColor(5, 0xFF0000)
        assertEquals(1, vm.state.value.palette.size, "out-of-range index is ignored")
    }

    // ServersViewModel

    @Test
    fun `servers list is empty without servers and maps overviews otherwise`() = runTest {
        servers.servers.value = emptyList()
        val vm = serversVm()
        assertEquals(emptyList(), vm.state.value)
        servers.servers.value = listOf(Server(1, "PC", "h"))
        connections.statuses.value = mapOf(1L to ConnectionStatus.Connected(6, null, null))
        val overview = vm.state.value?.single()
        assertNotNull(overview)
        assertEquals("PC", overview.server.name)
        assertTrue(overview.status is ConnectionStatus.Connected)
    }

    @Test
    fun `servers auto connect toggles the connection and delete removes the server`() = runTest {
        val vm = serversVm()
        val server = servers.servers.value.single()
        vm.setAutoConnect(server, true)
        assertEquals(true, servers.servers.value.single().autoConnect)
        vm.setAutoConnect(server, false)
        assertEquals(listOf("connect 1", "disconnect 1"), connections.calls)
        vm.connect(1)
        vm.disconnect(1)
        assertEquals(listOf("connect 1", "disconnect 1", "connect 1", "disconnect 1"), connections.calls)
        credentials.setPassword(1, "secret")
        vm.delete(1)
        assertNull(credentials.password(1))
        assertEquals(emptyList(), servers.servers.value)
        assertEquals(emptyList(), vm.state.value)
    }
}
