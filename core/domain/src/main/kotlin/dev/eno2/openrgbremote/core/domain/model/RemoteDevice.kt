package dev.eno2.openrgbremote.core.domain.model

import dev.eno2.openrgbremote.sdk.model.OpenRgbDevice
import dev.eno2.openrgbremote.sdk.model.Zone
import java.util.Base64

/**
 * Identifies a device across connections.
 *
 * The protocol's device id is not stable: indices (protocol < 6) shift when devices are added and
 * unique ids (protocol 6) are reassigned when the server restarts. Name, location and serial are
 * what OpenRGB itself uses to match devices in its profiles.
 *
 * Nothing guarantees that these three are unique within a server, so identical devices are told
 * apart by their [occurrence]: 0 for the first one in the server's device list, 1 for the next and
 * so on. The order of truly identical devices can change after a server restart, in which case
 * their keys change places.
 */
data class DeviceKey(
    val serverId: Long,
    val name: String,
    val location: String,
    val serial: String,
    val occurrence: Int = 0,
) {
    /** Compact, URL-safe representation for navigation arguments and storage. */
    fun encode(): String = listOfNotNull(serverId.toString(), name, location, serial, occurrence.takeIf { it > 0 }?.toString())
        .joinToString(SEPARATOR) { ENCODER.encodeToString(it.toByteArray(Charsets.UTF_8)) }

    companion object {
        // Each part is Base64url-encoded on its own, so no device name can collide with the separator.
        private const val SEPARATOR = "."
        private val ENCODER = Base64.getUrlEncoder().withoutPadding()

        fun of(serverId: Long, device: OpenRgbDevice): DeviceKey =
            DeviceKey(serverId, device.name, device.location, device.serial)

        fun decode(encoded: String): DeviceKey? = runCatching {
            val parts = encoded.split(SEPARATOR).map { String(Base64.getUrlDecoder().decode(it), Charsets.UTF_8) }
            if (parts.size !in 4..5) return null
            DeviceKey(parts[0].toLong(), parts[1], parts[2], parts[3], parts.getOrNull(4)?.toInt() ?: 0)
        }.getOrNull()
    }
}

/** Largest zone size the app offers; `ledsMin` and `ledsMax` are unchecked u32 values from the server. */
private const val MAX_ZONE_SIZE = 0xFFFFL

/** LED counts a resizable zone can be set to; empty if the server's limits make no sense. */
val Zone.sizeRange: LongRange get() = ledsMin..ledsMax.coerceAtMost(MAX_ZONE_SIZE)

/** A device together with the server it belongs to. [occurrence] is explained at [DeviceKey]. */
data class RemoteDevice(val serverId: Long, val device: OpenRgbDevice, val occurrence: Int = 0) {
    val key: DeviceKey get() = DeviceKey.of(serverId, device).copy(occurrence = occurrence)
}

/** The devices of one server, given as its complete list so that identical ones can be numbered. */
fun remoteDevices(serverId: Long, devices: List<OpenRgbDevice>): List<RemoteDevice> {
    val seen = HashMap<DeviceKey, Int>()
    return devices.map { device ->
        val occurrence = seen.merge(DeviceKey.of(serverId, device), 1, Int::plus)!! - 1
        RemoteDevice(serverId, device, occurrence)
    }
}

/** The device [key] refers to within the complete device list of its server. */
fun List<OpenRgbDevice>.find(key: DeviceKey): OpenRgbDevice? =
    remoteDevices(key.serverId, this).firstOrNull { it.key == key }?.device

/** One saved server with its live state, as shown on the devices screen. */
data class ServerOverview(
    val server: Server,
    val status: ConnectionStatus,
    val devices: List<RemoteDevice>,
)
