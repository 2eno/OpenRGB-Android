package dev.eno2.openrgbremote.sdk.client

import dev.eno2.openrgbremote.sdk.testing.FakeOpenRgbServer
import dev.eno2.openrgbremote.sdk.testing.GarbageServer
import dev.eno2.openrgbremote.sdk.testing.closedPort
import dev.eno2.openrgbremote.sdk.model.ColorArray
import dev.eno2.openrgbremote.sdk.model.DeviceMode
import dev.eno2.openrgbremote.sdk.model.OpenRgbDevice
import dev.eno2.openrgbremote.sdk.protocol.DeviceCodec
import dev.eno2.openrgbremote.sdk.protocol.LittleEndianReader
import dev.eno2.openrgbremote.sdk.protocol.PacketId
import dev.eno2.openrgbremote.sdk.protocol.ServerFlags
import dev.eno2.openrgbremote.sdk.protocol.Packet
import dev.eno2.openrgbremote.sdk.transport.PacketTransport
import dev.eno2.openrgbremote.sdk.transport.SocketTransport
import dev.eno2.openrgbremote.sdk.transport.TransportFactory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Client tests over real TCP sockets against [FakeOpenRgbServer]. */
class OpenRgbClientTest {

    private val resources = mutableListOf<AutoCloseable>()
    private fun <T : AutoCloseable> T.closeLater(): T = also { resources += it }

    @AfterEach
    fun tearDown() = resources.reversed().forEach { runCatching { it.close() } }

    private val fastConfig = OpenRgbClientConfig(
        clientName = "Test Client",
        clientHostname = "test-phone",
        protocolVersionTimeoutMillis = 300,
        requestTimeoutMillis = 2_000,
        heartbeatIntervalMillis = 0,
        deviceListDebounceMillis = 20,
    )

    private fun server(version: Int, ackDelay: Long = 0, versionDelay: Long = 0) =
        FakeOpenRgbServer(version, ackDelayMillis = ackDelay, versionReplyDelayMillis = versionDelay).closeLater()

    private fun client(port: Int, config: OpenRgbClientConfig = fastConfig) =
        OpenRgbClient("127.0.0.1", port, config).closeLater()

    private fun test(block: suspend CoroutineScope.() -> Unit) = runBlocking { withTimeout(20_000) { block() } }

    private suspend fun eventually(message: String, condition: () -> Boolean) {
        repeat(200) {
            if (condition()) return
            delay(25)
        }
        throw AssertionError("Condition not met: $message")
    }

    @ParameterizedTest
    @ValueSource(ints = [0, 1, 2, 3, 4, 5, 6])
    fun `handshake and device list for every protocol version`(version: Int) = test {
        val server = server(version)
        val client = client(server.port)
        val info = client.connect()

        assertEquals(version, info.protocolVersion)
        assertEquals(version, client.protocolVersion)
        val devices = client.devices.value
        assertEquals(listOf("Fake Strip", "Fake Keyboard"), devices.map { it.name })
        assertEquals(if (version >= 6) listOf(100, 200) else listOf(0, 1), devices.map { it.id })
        assertEquals(if (version >= 1) "Fake" else "", devices[0].vendor)
        eventually("client name received") { server.clientNames == listOf("Test Client") }

        // Controller data requests carry the negotiated version, except for protocol 0.
        val dataRequests = server.packets(PacketId.REQUEST_CONTROLLER_DATA)
        assertTrue(dataRequests.all { it.payload.size == if (version == 0) 0 else 4 })
        if (version in 1..5) assertTrue(dataRequests.all { LittleEndianReader(it.payload).i32() == version })

        if (version >= 6) {
            eventually("server info") { client.serverInfo.value?.serverHostname == "fakehost" }
            assertEquals("Fake OpenRGB", client.serverInfo.value?.serverName)
            assertEquals(1, client.serverInfo.value?.serverFlags)
        } else {
            assertNull(client.serverInfo.value?.serverName)
            assertTrue(server.packets(PacketId.SET_CLIENT_FLAGS).isEmpty(), "flags are protocol 6 only")
        }
    }

    @Test
    fun `client offering an older version is served in that version`() = test {
        val server = server(6)
        val client = client(server.port, fastConfig.copy(maxProtocolVersion = 4))
        val info = client.connect()
        assertEquals(6, info.serverProtocolVersion)
        assertEquals(4, info.protocolVersion)
        assertEquals(listOf(0, 1), client.devices.value.map { it.id })
        assertFalse(client.supportsAcks)
    }

    @Test
    fun `UpdateLEDs fits colors to the LED count`() = test {
        val server = server(4)
        val client = client(server.port)
        client.connect()

        assertTrue(client.updateLeds(0, IntArray(20) { 0x010203 }))
        assertTrue(client.updateLeds(0, intArrayOf(0xFF0000)))
        eventually("two frames") { server.packets(PacketId.RGBCONTROLLER_UPDATELEDS).size == 2 }

        val (long, short) = server.packets(PacketId.RGBCONTROLLER_UPDATELEDS)
        val longColors = DeviceCodec.decodeColors(LittleEndianReader(long.payload, 4))
        assertEquals(8, longColors.size, "surplus colors must never reach old servers")
        val shortColors = DeviceCodec.decodeColors(LittleEndianReader(short.payload, 4))
        assertEquals(8, shortColors.size)
        assertEquals(0xFF0000, shortColors.rgbAt(0))
        assertEquals(0x010203, shortColors.rgbAt(1), "missing entries keep the current color")
        assertEquals(0xFF0000, client.devices.value[0].colors.rgbAt(0), "protocol < 6 updates local state")
        assertFalse(client.updateLeds(42, intArrayOf(1)), "unknown device")
    }

    @Test
    fun `protocol 6 colors are taken from the SIGNALUPDATE echo`() = test {
        val server = server(6)
        val observer = client(server.port)
        val sender = client(server.port)
        observer.connect()
        sender.connect()

        sender.updateLeds(200, intArrayOf(0x112233, 0x445566, 0x778899, 0xAABBCC))
        val updated = withTimeout(5_000) {
            observer.devices.first { list -> list.firstOrNull { it.id == 200 }?.colors?.rgbAt(0) == 0x112233 }
        }
        assertEquals(0xAABBCC, updated.first { it.id == 200 }.colors.rgbAt(3))
    }

    @Test
    fun `protocol 6 ACKs open the LED window`() = test {
        val server = server(6, ackDelay = 150)
        val client = client(server.port)
        client.connect()
        assertTrue(client.supportsAcks)
        client.updateLeds(100, IntArray(8))
        client.updateLeds(100, IntArray(8))
        // Two frames in flight: the window (max 2) is closed until the first ACK arrives.
        val started = System.nanoTime()
        assertTrue(client.awaitLedWindow(100, maxInFlight = 2, timeoutMillis = 3_000))
        assertTrue((System.nanoTime() - started) / 1_000_000 >= 50, "window must wait for an ACK")
    }

    @Test
    fun `ACK window times out and resets instead of blocking forever`() = test {
        val server = server(6)
        val client = client(server.port)
        client.connect()
        server.unresponsive = true
        client.updateLeds(100, IntArray(8))
        assertFalse(client.awaitLedWindow(100, maxInFlight = 1, timeoutMillis = 200))
        assertTrue(client.awaitLedWindow(100, maxInFlight = 1, timeoutMillis = 200), "window was reset")
    }

    @Test
    fun `protocol below 6 reloads everything after DEVICE_LIST_UPDATED`() = test {
        val server = server(5)
        val client = client(server.port)
        client.connect()
        val requestsBefore = server.packets(PacketId.REQUEST_CONTROLLER_DATA).size

        server.devices = server.devices + FakeOpenRgbServer.device(300, "Hot-plugged", 2)
        server.broadcastDeviceListUpdated()

        eventually("three devices") { client.devices.value.size == 3 }
        assertEquals("Hot-plugged", client.devices.value[2].name)
        assertEquals(requestsBefore + 3, server.packets(PacketId.REQUEST_CONTROLLER_DATA).size, "indices are reloaded completely")
    }

    @Test
    fun `protocol 6 only fetches new unique ids after DEVICE_LIST_UPDATED`() = test {
        val server = server(6)
        val client = client(server.port)
        client.connect()
        val requestsBefore = server.packets(PacketId.REQUEST_CONTROLLER_DATA).size

        server.devices = listOf(server.devices[1], FakeOpenRgbServer.device(300, "Hot-plugged", 2))
        server.broadcastDeviceListUpdated()

        eventually("new list") { client.devices.value.map { it.id } == listOf(200, 300) }
        assertEquals(requestsBefore + 1, server.packets(PacketId.REQUEST_CONTROLLER_DATA).size)
        assertEquals(listOf(0, 1), client.devices.value.map { it.index })
    }

    @Test
    fun `server going away ends the client with CONNECTION_LOST`() = test {
        val server = server(6)
        val client = client(server.port)
        client.connect()
        server.dropAllConnections()
        val error = client.awaitClosed()
        assertEquals(ConnectionErrorReason.CONNECTION_LOST, error?.reason)
        assertFalse(client.isConnected)
        assertFailsWith<OpenRgbException> { client.updateLeds(100, IntArray(8)) }
    }

    @Test
    fun `heartbeat detects a server that stopped answering`() = test {
        val server = server(6)
        val client = client(server.port, fastConfig.copy(heartbeatIntervalMillis = 100, requestTimeoutMillis = 300))
        client.connect()
        server.unresponsive = true
        assertEquals(ConnectionErrorReason.CONNECTION_LOST, client.awaitClosed()?.reason)
    }

    @Test
    fun `a write that blocks times out and ends the client`() = test {
        val server = server(6)
        var blockWrites = false
        val factory = TransportFactory { host, port, timeout ->
            val real = SocketTransport.connect(host, port, timeout)
            object : PacketTransport by real {
                override suspend fun send(packet: Packet) {
                    if (blockWrites) {
                        try {
                            awaitCancellation()
                        } finally {
                            real.close() // like StreamTransport: cancelling a stuck write closes the connection
                        }
                    }
                    real.send(packet)
                }
            }
        }
        val client = OpenRgbClient("127.0.0.1", server.port, fastConfig.copy(requestTimeoutMillis = 300), factory).closeLater()
        client.connect()
        blockWrites = true
        val started = System.nanoTime()
        assertFailsWith<OpenRgbException> { client.updateLeds(100, IntArray(8)) }
        assertTrue((System.nanoTime() - started) / 1_000_000 < 3_000)
        assertEquals(ConnectionErrorReason.CONNECTION_LOST, client.awaitClosed()?.reason)
        assertFalse(client.isConnected)
    }

    @Test
    fun `closed port is reported as CONNECTION_REFUSED`() = test {
        val e = assertFailsWith<OpenRgbException> { client(closedPort()).connect() }
        assertEquals(ConnectionErrorReason.CONNECTION_REFUSED, e.error.reason)
    }

    @Test
    fun `a different service on the port is reported as NOT_OPENRGB`() = test {
        val garbage = GarbageServer().closeLater()
        val e = assertFailsWith<OpenRgbException> { client(garbage.port).connect() }
        assertEquals(ConnectionErrorReason.NOT_OPENRGB, e.error.reason)
    }

    @Test
    fun `unknown host is classified`() = test {
        val e = assertFailsWith<OpenRgbException> { OpenRgbClient("does-not-exist.invalid", 6742, fastConfig).closeLater().connect() }
        assertEquals(ConnectionErrorReason.UNKNOWN_HOST, e.error.reason)
    }

    @Test
    fun `late protocol version reply restarts the connection instead of guessing`() = test {
        val server = server(6, versionDelay = 600)
        val client = client(server.port)
        // The reply arrives after the 300 ms timeout: the client first assumes protocol 0 ...
        runCatching { client.connect() }
        // ... and must then give up once the late reply shows up.
        assertEquals(ConnectionErrorReason.PROTOCOL_ERROR, client.awaitClosed()?.reason)
    }

    @Test
    fun `SetCustomMode reloads the device to learn the new active mode`() = test {
        val server = server(3)
        val client = client(server.port)
        client.connect()
        val before = server.packets(PacketId.REQUEST_CONTROLLER_DATA).size
        assertTrue(client.setCustomMode(0))
        assertEquals(before + 1, server.packets(PacketId.REQUEST_CONTROLLER_DATA).size)
    }

    @Test
    fun `UpdateMode sends the mode and updates local state`() = test {
        val server = server(3)
        val client = client(server.port)
        client.connect()
        val rainbow = client.devices.value[0].modes[1].copy(speed = 9)
        assertTrue(client.updateMode(0, 1, rainbow))
        eventually("mode packet") { server.packets(PacketId.RGBCONTROLLER_UPDATEMODE).isNotEmpty() }
        val payload = server.packets(PacketId.RGBCONTROLLER_UPDATEMODE).single().payload
        assertEquals(1, LittleEndianReader(payload, 4).i32())
        assertEquals(rainbow, DeviceCodec.decodeMode(LittleEndianReader(payload, 8), 3))
        assertEquals(9L, client.devices.value[0].modes[1].speed)
        assertFalse(client.saveMode(0, 5, rainbow), "invalid index")
    }

    @Test
    fun `features missing in old protocols are refused locally`() = test {
        val server = server(2)
        val client = client(server.port)
        client.connect()
        val mode = client.devices.value[0].modes[0]
        assertFalse(client.saveMode(0, 0, mode), "SaveMode needs protocol 3")
        assertFalse(client.rescanDevices(), "rescan needs protocol 5")
        assertFalse(client.updateZoneMode(0, 0, -1, null), "zone modes need protocol 6")
        assertTrue(server.packets(PacketId.RGBCONTROLLER_SAVEMODE).isEmpty())
    }

    @Test
    fun `resizeZone validates bounds`() = test {
        val server = server(4)
        val client = client(server.port)
        client.connect()
        assertFalse(client.resizeZone(0, 0, 9), "above leds_max")
        assertTrue(client.resizeZone(0, 0, 4))
        eventually("resize packet") { server.packets(PacketId.RGBCONTROLLER_RESIZEZONE).size == 1 }
    }

    @Test
    fun `connect can only be called once`() = test {
        val server = server(6)
        val client = client(server.port)
        client.connect()
        assertFailsWith<IllegalStateException> { client.connect() }
    }

    /** Holds back the next packet with [packetId] (and [deviceId], if set) until [release] completes. */
    private class HeldSend(val packetId: Int, val deviceId: Int?) {
        val reached = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
    }

    private val heldSend = AtomicReference<HeldSend?>(null)

    private fun holdingClient(port: Int): OpenRgbClient {
        val factory = TransportFactory { host, p, timeout ->
            val real = SocketTransport.connect(host, p, timeout)
            object : PacketTransport by real {
                override suspend fun send(packet: Packet) {
                    val held = heldSend.get()
                    if (held != null && held.packetId == packet.packetId &&
                        (held.deviceId == null || held.deviceId == packet.deviceId) && heldSend.compareAndSet(held, null)
                    ) {
                        held.reached.complete(Unit)
                        held.release.await()
                    }
                    real.send(packet)
                }
            }
        }
        return OpenRgbClient("127.0.0.1", port, fastConfig.copy(requestTimeoutMillis = 10_000), factory).closeLater()
    }

    /** Runs [command], keeps its [packetId] packet from being sent until [meanwhile] finished, and expects success. */
    private suspend fun overlap(
        packetId: Int,
        command: suspend () -> Boolean,
        deviceId: Int? = null,
        meanwhile: suspend () -> Unit,
    ) = coroutineScope {
        val held = HeldSend(packetId, deviceId)
        heldSend.set(held)
        val result = async { command() }
        held.reached.await()
        try {
            meanwhile()
        } finally {
            held.release.complete(Unit)
        }
        assertTrue(result.await())
    }

    @Test
    fun `updateLeds overlapping updateMode keeps the new colors and the new mode`() = test {
        val client = holdingClient(server(5).port)
        client.connect()
        val direct = client.devices.value[0].modes[0].copy(speed = 7)

        overlap(PacketId.RGBCONTROLLER_UPDATELEDS, { client.updateLeds(0, IntArray(8) { 0x112233 }) }) {
            assertTrue(client.updateMode(0, 0, direct))
        }

        val device = client.devices.value[0]
        assertEquals(List(8) { 0x112233 }, device.colors.toIntArray().toList())
        assertEquals(0, device.activeModeIndex)
        assertEquals(direct, device.modes[0])
    }

    @Test
    fun `overlapping updateZoneLeds calls for different zones keep both changes`() = test {
        val server = server(5)
        val strip = server.devices[0]
        val zone = strip.zones[0].copy(ledsMax = 4, ledsCount = 4)
        server.devices = listOf(strip.copy(zones = listOf(zone, zone.copy(name = "Second", startIndex = 4))))
        val client = holdingClient(server.port)
        client.connect()

        overlap(PacketId.RGBCONTROLLER_UPDATEZONELEDS, { client.updateZoneLeds(0, 0, IntArray(4) { 0xAA0000 }) }) {
            assertTrue(client.updateZoneLeds(0, 1, IntArray(4) { 0x0000BB }))
        }

        assertEquals(List(4) { 0xAA0000 } + List(4) { 0x0000BB }, client.devices.value[0].colors.toIntArray().toList())
    }

    @Test
    fun `overlapping updateSingleLed calls keep both changes`() = test {
        val client = holdingClient(server(5).port)
        client.connect()

        overlap(PacketId.RGBCONTROLLER_UPDATESINGLELED, { client.updateSingleLed(1, 0, 0xAA0000) }) {
            assertTrue(client.updateSingleLed(1, 3, 0x0000BB))
        }

        assertEquals(listOf(0xAA0000, 0, 0, 0x0000BB), client.devices.value[1].colors.toIntArray().toList())
    }

    /** Every command that changes local device state, by the packet it sends. */
    private fun stateCommands(client: OpenRgbClient, mode: DeviceMode): Map<Int, suspend () -> Boolean> = mapOf(
        PacketId.RGBCONTROLLER_UPDATELEDS to { client.updateLeds(0, IntArray(8) { 0x112233 }) },
        PacketId.RGBCONTROLLER_UPDATEZONELEDS to { client.updateZoneLeds(0, 0, IntArray(8) { 0x112233 }) },
        PacketId.RGBCONTROLLER_UPDATESINGLELED to { client.updateSingleLed(0, 7, 0x112233) },
        PacketId.RGBCONTROLLER_UPDATEMODE to { client.updateMode(0, 0, mode) },
        PacketId.RGBCONTROLLER_SAVEMODE to { client.saveMode(0, 0, mode) },
    )

    @ParameterizedTest
    @ValueSource(
        ints = [
            PacketId.RGBCONTROLLER_UPDATELEDS, PacketId.RGBCONTROLLER_UPDATEZONELEDS, PacketId.RGBCONTROLLER_UPDATESINGLELED,
            PacketId.RGBCONTROLLER_UPDATEMODE, PacketId.RGBCONTROLLER_SAVEMODE,
        ],
    )
    fun `list reload during a send is not overwritten`(packetId: Int) = test {
        val server = server(5)
        val client = holdingClient(server.port)
        client.connect()
        val command = stateCommands(client, client.devices.value[0].modes[0]).getValue(packetId)
        var reloaded = emptyList<OpenRgbDevice>()

        overlap(packetId, command) {
            // Same shape, so only the identity tells that index 0 is a different device now.
            server.devices = listOf(FakeOpenRgbServer.device(300, "Hot-plugged", 8)) + server.devices
            reloaded = client.refreshDevices()
        }

        assertEquals(listOf("Hot-plugged", "Fake Strip", "Fake Keyboard"), reloaded.map { it.name })
        assertEquals(reloaded, client.devices.value)
    }

    @ParameterizedTest
    @ValueSource(
        ints = [
            PacketId.RGBCONTROLLER_UPDATELEDS, PacketId.RGBCONTROLLER_UPDATEZONELEDS, PacketId.RGBCONTROLLER_UPDATESINGLELED,
            PacketId.RGBCONTROLLER_UPDATEMODE, PacketId.RGBCONTROLLER_SAVEMODE,
        ],
    )
    fun `command is not applied to a device whose layout changed during the send`(packetId: Int) = test {
        val server = server(5)
        val client = holdingClient(server.port)
        client.connect()
        val command = stateCommands(client, client.devices.value[0].modes[0]).getValue(packetId)
        var reloaded = emptyList<OpenRgbDevice>()

        overlap(packetId, command) {
            val shrunk = FakeOpenRgbServer.device(100, "Fake Strip", 2)
            server.devices = listOf(shrunk.copy(modes = shrunk.modes.drop(1), activeModeIndex = 0))
            reloaded = client.refreshDevices()
        }

        assertEquals(2, reloaded.single().ledCount)
        assertEquals(reloaded, client.devices.value)
    }

    @ParameterizedTest
    @ValueSource(ints = [PacketId.RGBCONTROLLER_UPDATEMODE, PacketId.RGBCONTROLLER_SAVEMODE])
    fun `mode commands keep colors that arrived during the send on protocol 6`(packetId: Int) = test {
        val client = holdingClient(server(6).port)
        client.connect()
        val mode = client.devices.value[0].modes[0]
        val command: suspend () -> Boolean =
            if (packetId == PacketId.RGBCONTROLLER_UPDATEMODE) ({ client.updateMode(100, 0, mode) }) else ({ client.saveMode(100, 0, mode) })

        overlap(packetId, command) {
            client.updateLeds(100, IntArray(8) { 0x112233 })
            eventually("color echo") { client.devices.value[0].colors.rgbAt(0) == 0x112233 }
        }

        assertEquals(0x112233, client.devices.value[0].colors.rgbAt(0))
        assertEquals(0, client.devices.value[0].activeModeIndex)
    }

    /** Changes all colors of a device on the server without notifying the clients. */
    private fun FakeOpenRgbServer.changeSilently(deviceId: Int, color: Int) {
        devices = devices.map { device ->
            if (device.id != deviceId) device else device.copy(colors = ColorArray.of(IntArray(device.ledCount) { color }))
        }
    }

    private fun FakeOpenRgbServer.dataRequestIds() = packets(PacketId.REQUEST_CONTROLLER_DATA).map { it.deviceId }

    @Test
    fun `malformed SIGNALUPDATE re-fetches only the affected device`() = test {
        val server = server(6)
        val client = client(server.port)
        client.connect()
        val requestsBefore = server.dataRequestIds().size

        server.changeSilently(200, 0x112233)
        server.broadcast(Packet(200, PacketId.RGBCONTROLLER_SIGNALUPDATE, ByteArray(3)))

        eventually("corrected colors") { client.device(200)?.colors?.rgbAt(0) == 0x112233 }
        assertEquals(listOf(200), server.dataRequestIds().drop(requestsBefore))

        // The device is in sync again, so later list changes use the cheap path.
        server.devices = server.devices + FakeOpenRgbServer.device(300, "Hot-plugged", 2)
        server.broadcastDeviceListUpdated()
        eventually("new device") { client.device(300) != null }
        assertEquals(listOf(200, 300), server.dataRequestIds().drop(requestsBefore))
    }

    @Test
    fun `a burst of malformed SIGNALUPDATEs is debounced`() = test {
        val server = server(6)
        val client = client(server.port, fastConfig.copy(deviceListDebounceMillis = 500))
        client.connect()
        val requestsBefore = server.dataRequestIds().size

        server.changeSilently(200, 0x112233)
        repeat(20) { server.broadcast(Packet(200, PacketId.RGBCONTROLLER_SIGNALUPDATE, ByteArray(3))) }

        eventually("corrected colors") { client.device(200)?.colors?.rgbAt(0) == 0x112233 }
        delay(700)
        assertEquals(listOf(200), server.dataRequestIds().drop(requestsBefore))
    }

    @Test
    fun `refreshDevices re-fetches known devices on protocol 6`() = test {
        val server = server(6)
        val client = client(server.port)
        client.connect()

        server.changeSilently(100, 0x112233)
        server.changeSilently(200, 0x445566)
        val refreshed = client.refreshDevices()

        assertEquals(listOf(0x112233, 0x445566), refreshed.map { it.colors.rgbAt(0) })
        assertEquals(refreshed, client.devices.value)
    }

    @Test
    fun `refreshDevices keeps a listed device whose data request is not answered`() = test {
        val server = server(6)
        val client = client(server.port, fastConfig.copy(requestTimeoutMillis = 500))
        client.connect()
        server.silentDeviceId = 100

        assertEquals(listOf(100, 200), client.refreshDevices().map { it.id })

        // The device could not be synchronized, so the next reload tries again.
        server.silentDeviceId = null
        server.changeSilently(100, 0x112233)
        server.broadcastDeviceListUpdated()
        eventually("late resync") { client.device(100)?.colors?.rgbAt(0) == 0x112233 }
    }

    @Test
    fun `SIGNALUPDATE for a known device survives fetching a new device`() = test {
        val server = server(6)
        val client = holdingClient(server.port)
        client.connect()
        server.devices = server.devices + FakeOpenRgbServer.device(300, "Hot-plugged", 2)

        val reload: suspend () -> Boolean = {
            server.broadcastDeviceListUpdated()
            client.devices.first { it.size == 3 }
            true
        }
        overlap(PacketId.REQUEST_CONTROLLER_DATA, reload, deviceId = 300) {
            client.updateLeds(100, IntArray(8) { 0x112233 })
            eventually("color echo") { client.device(100)?.colors?.rgbAt(0) == 0x112233 }
        }

        assertEquals(listOf(100, 200, 300), client.devices.value.map { it.id })
        assertEquals(0x112233, client.device(100)?.colors?.rgbAt(0))
    }

    @Test
    fun `SIGNALUPDATE for a re-fetched device survives fetching the remaining devices`() = test {
        val server = server(6)
        val client = holdingClient(server.port)
        client.connect()

        overlap(PacketId.REQUEST_CONTROLLER_DATA, { client.refreshDevices().size == 2 }, deviceId = 200) {
            client.updateLeds(100, IntArray(8) { 0x112233 })
            eventually("color echo") { client.device(100)?.colors?.rgbAt(0) == 0x112233 }
        }

        assertEquals(0x112233, client.device(100)?.colors?.rgbAt(0))
    }

    /** A device whose description the client rejects: its zone exceeds the LED limit. */
    private fun undecodable(id: Int): OpenRgbDevice {
        val device = FakeOpenRgbServer.device(id, "Broken", 2)
        return device.copy(zones = listOf(device.zones.single().copy(ledsCount = 70_000)))
    }

    private val first = FakeOpenRgbServer.device(100, "First", 8)
    private val last = FakeOpenRgbServer.device(300, "Last", 4)

    /** Id of the device at [index] of the server list: the index itself below protocol 6. */
    private fun FakeOpenRgbServer.idAt(index: Int) = if (serverProtocolVersion >= 6) devices[index].id else index

    @ParameterizedTest
    @ValueSource(ints = [0, 4, 6])
    fun `connect skips a device that cannot be decoded`(version: Int) = test {
        val server = server(version)
        server.devices = listOf(first, undecodable(200), last)
        val client = client(server.port)
        val skipped = async(start = CoroutineStart.UNDISPATCHED) { client.events.filterIsInstance<ClientEvent.DeviceSkipped>().first() }

        client.connect()

        assertEquals(listOf("First", "Last"), client.devices.value.map { it.name })
        assertEquals(listOf(server.idAt(0), server.idAt(2)), client.devices.value.map { it.id })
        assertEquals(server.idAt(1), skipped.await().deviceId)
        assertTrue("70000" in skipped.await().reason, skipped.await().reason)

        assertTrue(client.updateLeds(server.idAt(2), IntArray(4) { 0x112233 }))
        eventually("LED update") { server.devices[2].colors.rgbAt(0) == 0x112233 }
    }

    @ParameterizedTest
    @ValueSource(ints = [4, 6])
    fun `an undecodable device after DEVICE_LIST_UPDATED does not close the client`(version: Int) = test {
        val server = server(version)
        server.devices = listOf(first, last)
        val client = client(server.port)
        client.connect()

        server.devices = listOf(first, undecodable(200), last)
        val refreshed = async(start = CoroutineStart.UNDISPATCHED) { client.events.first { it is ClientEvent.DevicesRefreshed } }
        server.broadcastDeviceListUpdated()
        refreshed.await()

        assertTrue(client.isConnected)
        assertEquals(listOf(server.idAt(0), server.idAt(2)), client.devices.value.map { it.id })
        assertTrue(client.updateLeds(server.idAt(2), IntArray(4) { 0x112233 }))
    }

    @Test
    fun `a known device that cannot be decoded on a re-fetch keeps its last entry`() = test {
        val server = server(6)
        server.devices = listOf(first, last)
        val client = client(server.port)
        client.connect()
        val before = client.device(100)

        server.devices = listOf(undecodable(100), last)

        assertEquals(listOf(100, 300), client.refreshDevices().map { it.id })
        assertEquals(before, client.device(100))
        assertNull(client.refreshDevice(100))
        assertEquals(before, client.device(100))
        assertTrue(client.isConnected)
    }

    @ParameterizedTest
    @ValueSource(ints = [4, 6])
    fun `heartbeats do not re-request a skipped device`(version: Int) = test {
        val server = server(version)
        server.devices = listOf(first, undecodable(200), last)
        val client = client(server.port, fastConfig.copy(heartbeatIntervalMillis = 50))
        client.connect()

        eventually("several heartbeats") { server.packets(PacketId.REQUEST_CONTROLLER_COUNT).size >= 6 }

        assertEquals(listOf(0, 1, 2).map { server.idAt(it) }, server.dataRequestIds())
    }

    @Test
    fun `heartbeat notices that a skipped device left the list`() = test {
        val server = server(6)
        server.devices = listOf(first, undecodable(200), last)
        val client = client(server.port, fastConfig.copy(heartbeatIntervalMillis = 50))
        client.connect()

        val refreshed = async(start = CoroutineStart.UNDISPATCHED) { client.events.first { it is ClientEvent.DevicesRefreshed } }
        server.devices = listOf(first, last)

        refreshed.await()
    }

    @Test
    fun `heartbeat retries a listed device whose data request was not answered`() = test {
        val server = server(6)
        server.silentDeviceId = 200
        val client = client(server.port, fastConfig.copy(requestTimeoutMillis = 500, heartbeatIntervalMillis = 50))
        client.connect()
        assertEquals(listOf(100), client.devices.value.map { it.id })

        server.silentDeviceId = null

        eventually("late device") { client.devices.value.map { it.id } == listOf(100, 200) }
    }

    private fun profileServer(version: Int, flags: Int = PROFILE_FLAGS, loadDelay: Long = 0): FakeOpenRgbServer {
        val server = FakeOpenRgbServer(version, serverFlags = flags, profileLoadDelayMillis = loadDelay).closeLater()
        val red = server.devices.map { it.copy(activeModeIndex = 0, colors = ColorArray.of(IntArray(it.ledCount) { 0xFF0000 })) }
        server.profiles = mapOf("Night" to red, "Gr\u00fcn" to server.devices)
        return server
    }

    @ParameterizedTest
    @ValueSource(ints = [2, 3, 4, 5, 6])
    fun `profiles are listed and loaded`(version: Int) = test {
        val server = profileServer(version, loadDelay = 100)
        val client = client(server.port)
        client.connect()

        assertEquals(listOf("Night", "Gr\u00fcn"), client.listProfiles())
        assertTrue(client.loadProfile("Night"))

        assertEquals(listOf(0, 0), client.devices.value.map { it.activeModeIndex })
        assertTrue(client.devices.value.all { it.colors.rgbAt(0) == 0xFF0000 })
        // The SDK docs require UpdateMode for every controller to apply the loaded state.
        eventually("modes applied") { server.packets(PacketId.RGBCONTROLLER_UPDATEMODE).size == 2 }
        val updates = server.packets(PacketId.RGBCONTROLLER_UPDATEMODE)
        assertEquals(client.devices.value.map { it.id }, updates.map { it.deviceId })
        assertTrue(updates.all { LittleEndianReader(it.payload, 4).i32() == 0 })
    }

    @ParameterizedTest
    @ValueSource(ints = [0, 1, 6])
    fun `profiles are not requested from servers without support`(version: Int) = test {
        val server = profileServer(version, flags = ServerFlags.SUPPORTS_RGBCONTROLLER)
        val client = client(server.port)
        client.connect()

        assertNull(client.listProfiles())
        assertFalse(client.loadProfile("Night"))
        client.refreshDevices() // anything sent before this has reached the server by now

        assertTrue(server.packets(PacketId.PROFILEMANAGER_GET_PROFILE_LIST).isEmpty())
        assertTrue(server.packets(PacketId.PROFILEMANAGER_LOAD_PROFILE).isEmpty())
    }

    @Test
    fun `a profile rejected by a protocol 6 server is reported and nothing is applied`() = test {
        val server = profileServer(6)
        val client = client(server.port)
        client.connect()
        val rejected = async(start = CoroutineStart.UNDISPATCHED) {
            client.events.filterIsInstance<ClientEvent.CommandRejected>().first()
        }

        assertFalse(client.loadProfile("Missing"))

        assertEquals(PacketId.PROFILEMANAGER_LOAD_PROFILE, rejected.await().ack.ackedPacketId)
        client.refreshDevices()
        assertTrue(server.packets(PacketId.RGBCONTROLLER_UPDATEMODE).isEmpty())
    }

    @Test
    fun `loading a profile is not completed by the ACK of another command`() = test {
        val server = profileServer(6, loadDelay = 500)
        server.devices = listOf(FakeOpenRgbServer.device(0, "Zero", 4))
        server.profiles = mapOf("Night" to server.devices.map { it.copy(activeModeIndex = 0) })
        val client = client(server.port)
        client.connect()

        val load = async { client.loadProfile("Night") }
        eventually("load sent") { server.packets(PacketId.PROFILEMANAGER_LOAD_PROFILE).size == 1 }
        client.updateLeds(0, intArrayOf(0x00FF00)) // its ACK has device id 0 like the one of the load

        assertTrue(load.await())
        assertEquals(0, client.devices.value.single().activeModeIndex)
    }

    @Test
    fun `a device that could not be re-read is not overwritten with its old mode`() = test {
        val server = profileServer(6)
        val client = client(server.port, fastConfig.copy(requestTimeoutMillis = 500))
        client.connect()
        server.silentDeviceId = 200

        assertTrue(client.loadProfile("Night"))

        eventually("mode applied") { server.packets(PacketId.RGBCONTROLLER_UPDATEMODE).isNotEmpty() }
        client.refreshDevices()
        assertEquals(listOf(100), server.packets(PacketId.RGBCONTROLLER_UPDATEMODE).map { it.deviceId })
    }

    private companion object {
        const val PROFILE_FLAGS = ServerFlags.SUPPORTS_RGBCONTROLLER or ServerFlags.SUPPORTS_PROFILEMANAGER
    }
}
