package dev.eno2.openrgbremote.sdk.discovery

import dev.eno2.openrgbremote.sdk.protocol.PacketId
import dev.eno2.openrgbremote.sdk.protocol.ProtocolConstants
import dev.eno2.openrgbremote.sdk.protocol.Requests
import dev.eno2.openrgbremote.sdk.protocol.Responses
import dev.eno2.openrgbremote.sdk.transport.PacketTransport
import dev.eno2.openrgbremote.sdk.transport.SocketConnector
import dev.eno2.openrgbremote.sdk.transport.SocketTransport
import dev.eno2.openrgbremote.sdk.transport.TransportFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** A server found by [OpenRgbProbe]. */
public data class ProbeResult(
    val host: String,
    val port: Int,
    /** Server protocol version, or null if the port was open but the server did not answer. */
    val protocolVersion: Int?,
    /** `SET_SERVER_NAME` (protocol 6+). */
    val serverName: String? = null,
    /** `SET_SERVER_HOSTNAME` (protocol 6+), a good default for the connection name. */
    val serverHostname: String? = null,
) {
    /** True if the server answered with valid OpenRGB packets. */
    val isConfirmed: Boolean get() = protocolVersion != null
}

/** Maximum payload size for probe replies (4 KiB). Probe replies are a protocol version plus
 * short name strings; normal connections keep the full 8 MiB protocol limit. */
private const val PROBE_MAX_PAYLOAD_SIZE: Int = 4 * 1024

/**
 * Checks whether an OpenRGB SDK server listens on host:port by performing the first step of the
 * handshake. A plain TCP connect is not enough: many devices have random open ports.
 *
 * @param maxProbePayloadSize maximum payload size for probe replies (default 4 KiB). Smaller
 *   values reduce memory exposure to hostile hosts during subnet scans.
 */
public class OpenRgbProbe(
    private val transportFactory: TransportFactory = SocketTransport.Factory,
    private val clientName: String = "OpenRGB Remote (scan)",
    private val maxProbePayloadSize: Int = PROBE_MAX_PAYLOAD_SIZE,
) {
    /**
     * @return null if nothing accepts connections on the port or something else answered,
     *   a [ProbeResult] otherwise.
     */
    public suspend fun probe(
        host: String,
        port: Int = ProtocolConstants.DEFAULT_PORT,
        connectTimeoutMillis: Int = 400,
        replyTimeoutMillis: Long = 1_500,
    ): ProbeResult? {
        val transport: PacketTransport = try {
            if (transportFactory === SocketTransport.Factory) {
                // Use the default factory: create a transport with a small payload limit
                // so a hostile host cannot force large allocations.
                withContext(Dispatchers.IO) {
                    val socket = SocketConnector.connect(host, port, connectTimeoutMillis)
                    SocketTransport.create(socket, maxPayloadSize = maxProbePayloadSize)
                }
            } else {
                // Custom factory: trust the caller to configure it properly.
                transportFactory.connect(host, port, connectTimeoutMillis)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return null
        }
        return transport.use { t ->
            try {
                t.send(Requests.requestProtocolVersion())
                val reply = withTimeoutOrNull(replyTimeoutMillis) { t.receive() }
                    ?: return@use ProbeResult(host, port, protocolVersion = null) // OpenRGB 0.3/0.4 never answer
                if (reply.packetId != PacketId.REQUEST_PROTOCOL_VERSION) return@use null
                val version = Responses.protocolVersion(reply)
                var name: String? = null
                var hostname: String? = null
                if (version >= 6) {
                    // Protocol 6 servers follow up with SET_SERVER_NAME and answer SET_CLIENT_HOSTNAME
                    // with SET_SERVER_HOSTNAME; collect both briefly for a friendly default name.
                    t.send(Requests.setClientHostname(clientName))
                    withTimeoutOrNull(500) {
                        while (name == null || hostname == null) {
                            val p = t.receive()
                            when (p.packetId) {
                                PacketId.SET_SERVER_NAME -> name = Responses.string(p)
                                PacketId.SET_SERVER_HOSTNAME -> hostname = Responses.string(p)
                            }
                        }
                    }
                }
                ProbeResult(host, port, version, name, hostname)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null // wrong magic or garbage: not an OpenRGB server
            }
        }
    }
}
