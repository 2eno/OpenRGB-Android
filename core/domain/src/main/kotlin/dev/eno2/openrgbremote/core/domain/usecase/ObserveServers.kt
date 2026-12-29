package dev.eno2.openrgbremote.core.domain.usecase

import dev.eno2.openrgbremote.core.domain.model.ConnectionStatus
import dev.eno2.openrgbremote.core.domain.model.DeviceKey
import dev.eno2.openrgbremote.core.domain.model.RemoteDevice
import dev.eno2.openrgbremote.core.domain.model.Server
import dev.eno2.openrgbremote.core.domain.model.ServerOverview
import dev.eno2.openrgbremote.core.domain.model.remoteDevices
import dev.eno2.openrgbremote.core.domain.repository.ConnectionRepository
import dev.eno2.openrgbremote.core.domain.repository.ServerRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/** Saved servers with their live status and devices, sorted by name. */
class ObserveServerOverviews(
    private val servers: ServerRepository,
    private val connections: ConnectionRepository,
) {
    operator fun invoke(): Flow<List<ServerOverview>> =
        combine(servers.observeServers(), connections.statuses, connections.devices) { list, statuses, devices ->
            list.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER, Server::name).thenBy { it.id }).map { server ->
                ServerOverview(
                    server = server,
                    status = statuses[server.id] ?: ConnectionStatus.Offline,
                    devices = remoteDevices(server.id, devices[server.id].orEmpty()),
                )
            }
        }.distinctUntilChanged()
}

/** A single device plus its server, or null while it is unavailable. */
data class DeviceWithServer(val device: RemoteDevice?, val server: Server?, val status: ConnectionStatus)

class ObserveDevice(private val overviews: ObserveServerOverviews) {
    operator fun invoke(key: DeviceKey): Flow<DeviceWithServer> = overviews().map { list ->
        val overview = list.firstOrNull { it.server.id == key.serverId }
        DeviceWithServer(
            device = overview?.devices?.firstOrNull { it.key == key },
            server = overview?.server,
            status = overview?.status ?: ConnectionStatus.Offline,
        )
    }.distinctUntilChanged()
}
