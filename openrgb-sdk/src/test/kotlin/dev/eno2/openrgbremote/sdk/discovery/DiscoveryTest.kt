package dev.eno2.openrgbremote.sdk.discovery

import dev.eno2.openrgbremote.sdk.protocol.PacketId
import dev.eno2.openrgbremote.sdk.protocol.ProtocolConstants
import dev.eno2.openrgbremote.sdk.testing.FakeOpenRgbServer
import dev.eno2.openrgbremote.sdk.testing.GarbageServer
import dev.eno2.openrgbremote.sdk.testing.closedPort
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DiscoveryTest {

    @Test
    fun `subnet host enumeration`() {
        val net = Ipv4Subnet.of(Ipv4Subnet.parseIpv4("192.168.1.77")!!, 24)
        assertEquals("192.168.1.0/24", net.toString())
        val hosts = net.hosts()
        assertEquals(254, hosts.size)
        assertEquals("192.168.1.1", hosts.first().hostAddress)
        assertEquals("192.168.1.254", hosts.last().hostAddress)
        assertTrue(Ipv4Subnet.parseIpv4("192.168.1.200")!! in net)
        assertFalse(Ipv4Subnet.parseIpv4("192.168.2.1")!! in net)
        assertEquals(listOf("10.0.0.1", "10.0.0.2"), Ipv4Subnet.parse("10.0.0.0/30")!!.hosts().map { it.hostAddress })
        assertEquals(2, Ipv4Subnet.parse("10.0.0.0/31")!!.hosts().size)
    }

    @Test
    fun `large networks are reduced to the surrounding 24`() {
        val address = Ipv4Subnet.parseIpv4("10.20.30.40")!!
        assertEquals("10.20.30.0/24", Ipv4Subnet.scanRange(address, 16).toString())
        assertEquals("10.20.28.0/22", Ipv4Subnet.scanRange(address, 22).toString())
    }

    @Test
    fun `ipv4 parser rejects host names and malformed input`() {
        assertNull(Ipv4Subnet.parseIpv4("my-pc.local"))
        assertNull(Ipv4Subnet.parseIpv4("256.1.1.1"))
        assertNull(Ipv4Subnet.parseIpv4("1.2.3"))
        assertNull(Ipv4Subnet.parseIpv4("01.2.3.4"))
        assertNull(Ipv4Subnet.parse("10.0.0.0/33"))
    }

    @Test
    fun `probe identifies protocol 6 servers including host name`() = runBlocking {
        FakeOpenRgbServer(6).use { server ->
            val result = assertNotNull(OpenRgbProbe().probe("127.0.0.1", server.port))
            assertTrue(result.isConfirmed)
            assertEquals(6, result.protocolVersion)
            assertEquals("Fake OpenRGB", result.serverName)
            assertEquals("fakehost", result.serverHostname)
        }
    }

    @Test
    fun `probe reports protocol 4 servers without names`() = runBlocking {
        FakeOpenRgbServer(4).use { server ->
            val result = assertNotNull(OpenRgbProbe().probe("127.0.0.1", server.port))
            assertEquals(4, result.protocolVersion)
            assertNull(result.serverName)
        }
    }

    @Test
    fun `silent protocol 0 server is reported as unconfirmed`() = runBlocking {
        FakeOpenRgbServer(0).use { server ->
            val result = assertNotNull(OpenRgbProbe().probe("127.0.0.1", server.port, replyTimeoutMillis = 300))
            assertFalse(result.isConfirmed)
        }
    }

    @Test
    fun `closed ports and other services are not reported`() = runBlocking {
        assertNull(OpenRgbProbe().probe("127.0.0.1", closedPort()))
        GarbageServer().use { assertNull(OpenRgbProbe().probe("127.0.0.1", it.port)) }
    }

    @Test
    fun `scanner reports progress and findings`() = runBlocking {
        withTimeout(20_000) {
            FakeOpenRgbServer(6).use { server ->
                // Only 127.0.0.1 is bound; other loopback addresses refuse the connection.
                val hosts = listOf("127.0.0.1", "127.0.0.2", "127.0.0.3")
                val events = SubnetScanner().scan(hosts, server.port).toList()
                val found = events.filterIsInstance<ScanEvent.Found>().map { it.result.host }
                assertEquals(listOf("127.0.0.1"), found)
                assertEquals(ScanEvent.Progress(3, 3), events.filterIsInstance<ScanEvent.Progress>().maxBy { it.scanned })
            }
        }
    }

    @Test
    fun `probe rejects oversized payload without large allocation`() = runBlocking {
        OversizedPayloadServer().use { server ->
            val result = OpenRgbProbe().probe("127.0.0.1", server.port, replyTimeoutMillis = 500)
            assertNull(result, "probe must return null when payload announces 8 MiB")
        }
    }

    /**
     * Verifies the fix in `probe rejects oversized payload` by disabling the 4 KiB cap.
     *
     * Without the cap the probe allocates 8 MiB and then hangs waiting for payload data
     * (the server keeps the socket open), so `withTimeoutOrNull` fires and the probe returns
     * a ProbeResult with `protocolVersion = null` — a **non-null** object. With the cap
     * (the normal path) the probe rejects the header before allocating and returns null.
     *
     * This test is expected to fail when the fix is reverted, proving the earlier test
     * was not actually checking the fix.
     */
    @Test
    fun `probe with limit disabled returns ProbeResult on oversized payload (proves fix)`() = runBlocking {
        OversizedPayloadServer().use { server ->
            val result = OpenRgbProbe(maxProbePayloadSize = 0).probe(
                "127.0.0.1",
                server.port,
                replyTimeoutMillis = 500,
            )
            assertNotNull(result, "with limit disabled probe must return a ProbeResult (protocolVersion = null)")
            assertFalse(result.isConfirmed, "confirmed must be false because no valid reply arrived")
        }
    }
}

/**
 * A minimal server that accepts connections and replies to [PacketId.REQUEST_PROTOCOL_VERSION]
 * with a packet announcing an 8 MiB payload — but keeps the socket open and sends no payload
 * data. This simulates a hostile or broken host trying to force large allocations.
 *
 * The probe must detect the oversized announcement and reject it before reading any payload,
 * returning `null` without allocating memory or waiting for the nonexistent payload.
 */
class OversizedPayloadServer : AutoCloseable {
    private val serverSocket = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    val port: Int get() = serverSocket.localPort

    init {
        thread(isDaemon = true, name = "oversized-payload-server") {
            while (!serverSocket.isClosed) {
                val socket = runCatching { serverSocket.accept() }.getOrNull() ?: break
                socket.tcpNoDelay = true
                thread(isDaemon = true) { handle(socket) }
            }
        }
    }

    private fun handle(socket: Socket) {
        val input = DataInputStream(socket.getInputStream())
        val out = DataOutputStream(socket.getOutputStream())
        try {
            // Read the incoming REQUEST_PROTOCOL_VERSION packet (16-byte header + 4-byte payload)
            val hdr = ByteArray(ProtocolConstants.HEADER_SIZE)
            input.readFully(hdr)
            // Write back a REQUEST_PROTOCOL_VERSION packet announcing 8 MiB payload but sending
            // no payload data. Uses PacketHeader.encode() for correct little-endian encoding.
            val reply = PacketHeader(0, PacketId.REQUEST_PROTOCOL_VERSION, ProtocolConstants.MAX_PACKET_SIZE).encode()
            out.write(reply)
            out.flush()
            // Keep the socket open so the probe blocks waiting for the payload.
            // The test thread ends when the coroutine times out.
            try { input.readFully(ByteArray(1)) } catch (_: Exception) { /* client closed or test ended */ }
        } catch (_: Exception) {
        } finally {
            runCatching { socket.close() }
        }
    }

    override fun close() {
        runCatching { serverSocket.close() }
    }
}
