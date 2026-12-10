package dev.eno2.openrgbremote.core.data.discovery

import dev.eno2.openrgbremote.core.domain.model.ScanUpdate
import dev.eno2.openrgbremote.sdk.discovery.Ipv4Subnet
import dev.eno2.openrgbremote.sdk.discovery.OpenRgbProbe
import dev.eno2.openrgbremote.sdk.discovery.SubnetScanner
import dev.eno2.openrgbremote.sdk.protocol.Packet
import dev.eno2.openrgbremote.sdk.protocol.PacketId
import dev.eno2.openrgbremote.sdk.transport.PacketTransport
import dev.eno2.openrgbremote.sdk.transport.TransportFactory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import java.net.SocketTimeoutException
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class NetworkScanRepositoryTest {

    /** 10.0.0.2/29: hosts .1 to .6, minus the phone itself = 5 probed hosts. */
    private val local = LocalIpv4(Ipv4Subnet.parseIpv4("10.0.0.2")!!, 29)
    private val allHosts = listOf("10.0.0.1", "10.0.0.3", "10.0.0.4", "10.0.0.5", "10.0.0.6")

    /** Fake transport that answers the version request like a protocol 4 server. */
    private class ServerTransport : PacketTransport {
        override var isOpen = true
        override suspend fun send(packet: Packet) = Unit
        override suspend fun receive() =
            Packet(0, PacketId.REQUEST_PROTOCOL_VERSION, byteArrayOf(4, 0, 0, 0))
        override fun close() {
            isOpen = false
        }
    }

    private fun repository(
        network: LocalIpv4? = local,
        factory: TransportFactory,
    ) = NetworkScanRepository(
        localNetwork = { network },
        scanner = SubnetScanner(OpenRgbProbe(factory), parallelism = 2),
    )

    @Test
    fun `subnet without servers reports start and full progress but no hits`() = runTest {
        val probed = CopyOnWriteArrayList<String>()
        val repo = repository { host, _, _ ->
            probed += host
            throw java.net.ConnectException("refused")
        }

        val updates = repo.scan(port = 6742).toList()

        val started = assertIs<ScanUpdate.Started>(updates.first())
        assertEquals("10.0.0.0/29", started.network)
        assertEquals(5, started.total)
        assertTrue(updates.none { it is ScanUpdate.Found })
        assertEquals(ScanUpdate.Progress(5, 5), updates.last())
        assertEquals(allHosts, probed.sorted())
    }

    @Test
    fun `subnet with one server reports exactly that server`() = runTest {
        val repo = repository { host, _, _ ->
            if (host == "10.0.0.4") ServerTransport() else throw java.net.ConnectException("refused")
        }

        val updates = repo.scan(port = 6742).toList()

        val found = updates.filterIsInstance<ScanUpdate.Found>().single().server
        assertEquals("10.0.0.4", found.host)
        assertEquals(6742, found.port)
        assertEquals(4, found.protocolVersion)
        assertEquals(ScanUpdate.Progress(5, 5), updates.last())
    }

    @Test
    fun `the phone's own address is not probed and the port is passed on`() = runTest {
        val probed = CopyOnWriteArrayList<Pair<String, Int>>()
        val repo = repository { host, port, _ ->
            probed += host to port
            throw java.net.ConnectException("refused")
        }

        repo.scan(port = 7000).toList()

        assertTrue(probed.none { it.first == "10.0.0.2" })
        assertTrue(probed.all { it.second == 7000 })
    }

    @Test
    fun `hosts that time out do not abort the scan or hide other servers`() = runTest {
        val repo = repository { host, _, _ ->
            when (host) {
                "10.0.0.6" -> ServerTransport()
                else -> throw SocketTimeoutException("connect timed out")
            }
        }

        val updates = repo.scan(port = 6742).toList()

        assertEquals(listOf("10.0.0.6"), updates.filterIsInstance<ScanUpdate.Found>().map { it.server.host })
        assertEquals(ScanUpdate.Progress(5, 5), updates.last())
    }

    @Test
    fun `cancelling mid-scan stops probing and reports no hits`() = runTest {
        val started = CompletableDeferred<Unit>()
        var cancelledProbes = 0
        val repo = repository { _, _, _ ->
            started.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                cancelledProbes++
            }
        }
        val updates = CopyOnWriteArrayList<ScanUpdate>()

        val job = launch { repo.scan(port = 6742).collect { updates += it } }
        started.await()
        advanceUntilIdle()
        job.cancel()
        job.join()

        assertTrue(job.isCancelled)
        assertTrue(cancelledProbes >= 1)
        assertTrue(updates.none { it is ScanUpdate.Found })
        assertTrue(updates.none { it is ScanUpdate.Progress && it.scanned > 0 })
    }

    @Test
    fun `missing local network or permission yields NoLocalNetwork without probing`() = runTest {
        var probes = 0
        val repo = repository(network = null) { _, _, _ ->
            probes++
            throw java.net.ConnectException("refused")
        }

        val updates = repo.scan(port = 6742).toList()

        assertEquals(listOf<ScanUpdate>(ScanUpdate.NoLocalNetwork), updates)
        assertEquals(0, probes)
    }
}
