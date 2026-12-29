package dev.eno2.openrgbremote.core.data

import dev.eno2.openrgbremote.core.data.connection.ConnectionManager
import dev.eno2.openrgbremote.core.data.connection.NetworkMonitor
import dev.eno2.openrgbremote.core.data.lighting.LightingController
import dev.eno2.openrgbremote.core.domain.model.ColorTarget
import dev.eno2.openrgbremote.core.domain.model.ConnectionStatus
import dev.eno2.openrgbremote.core.domain.model.DeviceKey
import dev.eno2.openrgbremote.core.domain.model.Server
import dev.eno2.openrgbremote.core.domain.repository.ServerRepository
import dev.eno2.openrgbremote.sdk.client.OpenRgbClient
import dev.eno2.openrgbremote.sdk.client.OpenRgbClientConfig
import dev.eno2.openrgbremote.sdk.model.ColorArray
import dev.eno2.openrgbremote.sdk.model.DeviceMode
import dev.eno2.openrgbremote.sdk.model.DeviceType
import dev.eno2.openrgbremote.sdk.model.Led
import dev.eno2.openrgbremote.sdk.model.ModeFlags
import dev.eno2.openrgbremote.sdk.model.OpenRgbDevice
import dev.eno2.openrgbremote.sdk.model.Zone
import dev.eno2.openrgbremote.sdk.model.ZoneType
import dev.eno2.openrgbremote.sdk.protocol.Packet
import dev.eno2.openrgbremote.sdk.protocol.PacketId
import dev.eno2.openrgbremote.sdk.protocol.Requests
import dev.eno2.openrgbremote.sdk.testing.FakeOpenRgbServer
import dev.eno2.openrgbremote.sdk.transport.PacketTransport
import dev.eno2.openrgbremote.sdk.transport.SocketTransport
import dev.eno2.openrgbremote.sdk.transport.TransportFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LightingControllerTest {

    private class Servers(val server: Server) : ServerRepository {
        override fun observeServers(): Flow<List<Server>> = MutableStateFlow(listOf(server))
        override suspend fun getServer(id: Long) = server
        override suspend fun findByAddress(host: String, port: Int, jumpHost: String?) = server
        override suspend fun save(server: Server) = server.id
        override suspend fun delete(id: Long) = Unit
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var fake: FakeOpenRgbServer? = null
    private lateinit var manager: ConnectionManager

    @After
    fun tearDown() {
        scope.cancel()
        fake?.close()
    }

    /** Strip with two zones (3 + 5 LEDs) in "Rainbow" mode, plus a device without per-LED mode. */
    private fun devices(): List<OpenRgbDevice> {
        val strip = FakeOpenRgbServer.device(100, "Strip", 8).copy(
            zones = listOf(
                Zone("Front", ZoneType.LINEAR, 1, 3, 3, 3, startIndex = 0),
                Zone("Back", ZoneType.LINEAR, 1, 5, 5, 5, startIndex = 3),
            ),
            location = "usb1", serial = "A",
        )
        val ram = OpenRgbDevice(
            id = 200, index = 1, type = DeviceType.DRAM, rawType = 1, name = "RAM", location = "smbus", serial = "B",
            modes = listOf(
                DeviceMode("Static", value = 1, flags = ModeFlags.HAS_MODE_SPECIFIC_COLOR, colorsMin = 1, colorsMax = 2, colorMode = 2, colors = ColorArray.of(intArrayOf(0x111111))),
            ),
            zones = listOf(Zone("Stick", ZoneType.LINEAR, 1, 4, 4, 4)),
            leds = List(4) { Led("LED $it") },
            colors = ColorArray.of(IntArray(4)),
        )
        return listOf(strip, ram)
    }

    private val stripKey = DeviceKey(1, "Strip", "usb1", "A")
    private val ramKey = DeviceKey(1, "RAM", "smbus", "B")

    private fun test(
        version: Int,
        devices: List<OpenRgbDevice> = devices(),
        transportFactory: TransportFactory = SocketTransport.Factory,
        pendingFrameTimeoutMillis: Long = 2_000,
        block: suspend (LightingController, FakeOpenRgbServer) -> Unit,
    ) = runBlocking {
        withTimeout(20_000) {
            val server = FakeOpenRgbServer(version, devices).also { fake = it }
            val network = object : NetworkMonitor { override val isOnline = MutableStateFlow(true) }
            val config = OpenRgbClientConfig(protocolVersionTimeoutMillis = 300, heartbeatIntervalMillis = 0)
            manager = ConnectionManager(Servers(Server(1, "PC", "127.0.0.1", server.port)), network, scope, config, transportFactory = transportFactory)
            manager.statuses.first { it[1L] is ConnectionStatus.Connected }
            manager.devices.first { it[1L]?.size == 2 }
            block(LightingController(manager, scope, pendingFrameTimeoutMillis), server)
        }
    }

    private suspend fun FakeOpenRgbServer.awaitColors(name: String, expected: List<Int>) {
        repeat(200) {
            if (devices.first { it.name == name }.colors.toIntArray().toList() == expected) return
            delay(25)
        }
        throw AssertionError("$name colors are ${devices.first { it.name == name }.colors}, expected $expected")
    }

    /** Before protocol 6 the client updates its own colors only after sending, so the server can be ahead. */
    private suspend fun awaitClientColors(name: String, expected: List<Int>) {
        manager.devices.first { all -> all[1L]?.first { it.name == name }?.colors?.toIntArray()?.toList() == expected }
    }

    /** A slow link: LED frames leave late and, with protocol 6, their echo arrives late as well. */
    private val slowLink = TransportFactory { host, port, timeout ->
        val socket = SocketTransport.Factory.connect(host, port, timeout)
        object : PacketTransport by socket {
            override suspend fun send(packet: Packet) {
                if (packet.packetId == PacketId.RGBCONTROLLER_UPDATELEDS) delay(150)
                socket.send(packet)
            }

            override suspend fun receive(): Packet = socket.receive().also {
                if (it.packetId == PacketId.RGBCONTROLLER_SIGNALUPDATE) delay(150)
            }
        }
    }

    @Test
    fun `whole device color switches to the direct mode first`() = test(6) { lighting, server ->
        assertEquals(1, lighting.setColor(listOf(ColorTarget.Device(stripKey)), 0xFF0000, preview = false))
        server.awaitColors("Strip", List(8) { 0xFF0000 })
        assertEquals(0, server.devices[0].activeModeIndex, "Direct mode active")
        // A second color must not send another mode change.
        lighting.setColor(listOf(ColorTarget.Device(stripKey)), 0x00FF00, preview = true)
        server.awaitColors("Strip", List(8) { 0x00FF00 })
        assertEquals(1, server.packets(PacketId.RGBCONTROLLER_UPDATEMODE).size)
    }

    @Test
    fun `zones and single LEDs keep the other colors`() = test(4) { lighting, server ->
        lighting.setColor(listOf(ColorTarget.Device(stripKey)), 0x000011, preview = false)
        server.awaitColors("Strip", List(8) { 0x000011 })
        awaitClientColors("Strip", List(8) { 0x000011 })
        lighting.setColor(listOf(ColorTarget.Zones(stripKey, setOf(1))), 0xAA0000, preview = false)
        server.awaitColors("Strip", List(3) { 0x000011 } + List(5) { 0xAA0000 })
        awaitClientColors("Strip", List(3) { 0x000011 } + List(5) { 0xAA0000 })
        lighting.setColor(listOf(ColorTarget.Led(stripKey, 0)), 0x00BB00, preview = false)
        server.awaitColors("Strip", listOf(0x00BB00, 0x000011, 0x000011) + List(5) { 0xAA0000 })
        assertEquals(0, lighting.setColor(listOf(ColorTarget.Led(stripKey, 99)), 1, preview = false))
    }

    @Test
    fun `devices without per-LED mode get the color through their mode, but never for previews`() = test(5) { lighting, server ->
        assertEquals(0, lighting.setColor(listOf(ColorTarget.Device(ramKey)), 0x123456, preview = true))
        assertTrue(server.packets(PacketId.RGBCONTROLLER_UPDATEMODE).isEmpty())
        assertEquals(1, lighting.setColor(listOf(ColorTarget.Device(ramKey)), 0x123456, preview = false))
        repeat(200) { if (server.devices[1].modes[0].colors.rgbAt(0) == 0x123456) return@test; delay(25) }
        throw AssertionError("mode color not applied")
    }

    @Test
    fun `an oversized colors_min is clamped to the wire limit of the color list`() = test(
        version = 5,
        devices = devices().map { device ->
            if (device.name == "RAM") device.copy(modes = device.modes.map { it.copy(colorsMin = 0x7FFFFFFF) }) else device
        },
    ) { lighting, server ->
        assertEquals(1, lighting.setColor(listOf(ColorTarget.Device(ramKey)), 0x123456, preview = false))
        repeat(200) { if (server.devices[1].modes[0].colors.size == 0xFFFF) return@test; delay(25) }
        throw AssertionError("mode has ${server.devices[1].modes[0].colors.size} colors")
    }

    @Test
    fun `frames restore a snapshot and modes are forwarded`() = test(6) { lighting, server ->
        val frame = IntArray(8) { it * 0x010101 }
        assertTrue(lighting.setFrame(stripKey, frame))
        server.awaitColors("Strip", frame.toList())
        assertFalse(lighting.setFrame(ramKey, IntArray(4)), "no per-LED mode")

        val rainbow = server.devices[0].modes[1].copy(speed = 9)
        assertTrue(lighting.setMode(stripKey, 1, rainbow))
        repeat(200) { if (server.devices[0].activeModeIndex == 1 && server.devices[0].modes[1].speed == 9L) return@test; delay(25) }
        throw AssertionError("mode not applied")
    }

    /** The strip's second zone is resizable, with a maximum the server did not bound sensibly. */
    private fun resizableDevices() = devices().map { device ->
        if (device.name != "Strip") device
        else device.copy(zones = listOf(device.zones[0], device.zones[1].copy(ledsMin = 1, ledsMax = 0xFFFFFFFFL)))
    }

    @Test
    fun `a valid zone size is sent exactly once`() = test(4, resizableDevices()) { lighting, server ->
        assertTrue(lighting.resizeZone(stripKey, 1, 30))
        // The reload after the resize is answered after the server has read the resize packet.
        val sent = server.packets(PacketId.RGBCONTROLLER_RESIZEZONE).single()
        val expected = Requests.resizeZone(0, 1, 30)
        assertEquals(expected.deviceId, sent.deviceId)
        assertContentEquals(expected.payload, sent.payload)
    }

    @Test
    fun `out-of-range zone sizes are not sent`() = test(4, resizableDevices()) { lighting, server ->
        assertFalse(lighting.resizeZone(stripKey, 1, 0), "below leds_min")
        assertFalse(lighting.resizeZone(stripKey, 1, -1), "negative")
        assertFalse(lighting.resizeZone(stripKey, 1, 0x10000), "above the cap")
        assertFalse(lighting.resizeZone(stripKey, 0, 3), "fixed-size zone")
        assertFalse(lighting.resizeZone(stripKey, 2, 3), "no such zone")
        assertFalse(lighting.resizeZone(stripKey.copy(name = "Nope"), 1, 3), "no such device")
        // A valid resize afterwards flushes the connection, so earlier packets would have arrived.
        assertTrue(lighting.resizeZone(stripKey, 1, 0xFFFF))
        assertEquals(1, server.packets(PacketId.RGBCONTROLLER_RESIZEZONE).size)
    }

    /** Two controllers that report the same name, location and serial. */
    private fun twins() = List(2) { FakeOpenRgbServer.device(100 + it, "Twin", 8) }

    private suspend fun FakeOpenRgbServer.awaitSecondOnly(expected: List<Int>, untouched: List<Int>) {
        repeat(200) {
            if (devices[1].colors.toIntArray().toList() == expected) {
                assertEquals(untouched, devices[0].colors.toIntArray().toList(), "first device changed")
                return
            }
            delay(25)
        }
        throw AssertionError("second device colors are ${devices[1].colors}, expected $expected")
    }

    @Test
    fun `the second of two identical devices is controlled on its own`() = test(6, twins()) { lighting, server ->
        val second = DeviceKey.of(1, server.devices[1]).copy(occurrence = 1)
        val untouched = server.devices[0].colors.toIntArray().toList()

        assertEquals(1, lighting.setColor(listOf(ColorTarget.Device(second)), 0xFF0000, preview = false))
        server.awaitSecondOnly(List(8) { 0xFF0000 }, untouched)

        val frame = IntArray(8) { it * 0x010101 }
        assertTrue(lighting.setFrame(second, frame))
        server.awaitSecondOnly(frame.toList(), untouched)

        assertFalse(lighting.setFrame(second.copy(occurrence = 2), frame), "there is no third one")
    }

    @Test
    fun `unknown devices and servers are reported as not reached`() = test(6) { lighting, _ ->
        assertEquals(0, lighting.setColor(listOf(ColorTarget.Device(DeviceKey(1, "Nope", "", ""))), 1, false))
        assertEquals(0, lighting.setColor(listOf(ColorTarget.Device(stripKey.copy(serverId = 7))), 1, false))
        assertFalse(lighting.setMode(DeviceKey(9, "x", "", ""), 0, DeviceMode("x")))
    }

    /** Zone 0, zone 1, then two LEDs; [pauseMillis] moves the next change to a different phase of the slow link. */
    private fun partialChangesSurvive(version: Int, pauseMillis: Long) = test(version, transportFactory = slowLink) { lighting, server ->
        assertEquals(1, lighting.setColor(listOf(ColorTarget.Zones(stripKey, setOf(0))), 0xAA0000, preview = false))
        delay(pauseMillis)
        assertEquals(1, lighting.setColor(listOf(ColorTarget.Zones(stripKey, setOf(1))), 0x00BB00, preview = false))
        server.awaitColors("Strip", List(3) { 0xAA0000 } + List(5) { 0x00BB00 })

        assertEquals(1, lighting.setColor(listOf(ColorTarget.Led(stripKey, 1)), 0x0000CC, preview = false))
        delay(pauseMillis)
        assertEquals(1, lighting.setColor(listOf(ColorTarget.Led(stripKey, 6)), 0x0000DD, preview = false))
        server.awaitColors("Strip", listOf(0xAA0000, 0x0000CC, 0xAA0000, 0x00BB00, 0x00BB00, 0x00BB00, 0x0000DD, 0x00BB00))
    }

    @Test
    fun `partial changes survive a delayed send before protocol 6`() = partialChangesSurvive(4, pauseMillis = 0)

    @Test
    fun `partial changes survive a delayed send with protocol 6`() = partialChangesSurvive(6, pauseMillis = 0)

    @Test
    fun `partial changes survive a delayed echo with protocol 6`() = partialChangesSurvive(6, pauseMillis = 200)

    @Test
    fun `overlapping changes of single LEDs all survive`() = test(6, transportFactory = slowLink) { lighting, server ->
        coroutineScope {
            repeat(8) { led ->
                launch(Dispatchers.IO) { lighting.setColor(listOf(ColorTarget.Led(stripKey, led)), led + 1, preview = false) }
            }
        }
        server.awaitColors("Strip", List(8) { it + 1 })
    }

    @Test
    fun `a zone change builds on a restored frame`() = test(6, transportFactory = slowLink) { lighting, server ->
        assertTrue(lighting.setFrame(stripKey, IntArray(8) { it + 1 }))
        lighting.setColor(listOf(ColorTarget.Zones(stripKey, setOf(0))), 0xAA0000, preview = false)
        server.awaitColors("Strip", List(3) { 0xAA0000 } + listOf(4, 5, 6, 7, 8))
    }

    @Test
    fun `colors of a second client are the base once the pending frame has expired`() = test(
        version = 6,
        // The echo of the own frame never arrives, so only the timeout can release the frame.
        transportFactory = { host, port, timeout ->
            val socket = SocketTransport.Factory.connect(host, port, timeout)
            object : PacketTransport by socket {
                private var echoes = 0

                override suspend fun receive(): Packet {
                    val packet = socket.receive()
                    val lost = packet.packetId == PacketId.RGBCONTROLLER_SIGNALUPDATE && echoes++ == 0
                    return if (lost) socket.receive() else packet
                }
            }
        },
        pendingFrameTimeoutMillis = 500,
    ) { lighting, server ->
        lighting.setColor(listOf(ColorTarget.Zones(stripKey, setOf(0))), 0xAA0000, preview = false)
        server.awaitColors("Strip", List(3) { 0xAA0000 } + List(5) { 0 })

        setAllFromSecondClient(server, 0x000077)
        delay(600)
        lighting.setColor(listOf(ColorTarget.Led(stripKey, 7)), 0x00BB00, preview = false)
        server.awaitColors("Strip", List(7) { 0x000077 } + 0x00BB00)
    }

    @Test
    fun `colors of a second client are the base as soon as the own frame is confirmed`() =
        test(6, pendingFrameTimeoutMillis = 60_000) { lighting, server ->
            val own = List(3) { 0xAA0000 } + List(5) { 0 }
            lighting.setColor(listOf(ColorTarget.Zones(stripKey, setOf(0))), 0xAA0000, preview = false)
            awaitClientColors("Strip", own)
            delay(200) // the controller observes the client's colors concurrently

            setAllFromSecondClient(server, 0x000077)
            lighting.setColor(listOf(ColorTarget.Led(stripKey, 7)), 0x00BB00, preview = false)
            server.awaitColors("Strip", List(7) { 0x000077 } + 0x00BB00)
        }

    /** Returns when the app's client has received the new colors. */
    private suspend fun setAllFromSecondClient(server: FakeOpenRgbServer, rgb: Int) {
        OpenRgbClient("127.0.0.1", server.port, OpenRgbClientConfig(heartbeatIntervalMillis = 0)).use { other ->
            other.connect()
            assertTrue(other.updateLeds(server.devices.first { it.name == "Strip" }.id, IntArray(8) { rgb }))
            awaitClientColors("Strip", List(8) { rgb })
        }
    }
}
