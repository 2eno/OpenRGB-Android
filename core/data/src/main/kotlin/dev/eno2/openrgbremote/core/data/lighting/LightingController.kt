package dev.eno2.openrgbremote.core.data.lighting

import dev.eno2.openrgbremote.core.data.connection.ConnectionManager
import dev.eno2.openrgbremote.core.domain.model.ColorTarget
import dev.eno2.openrgbremote.core.domain.model.DeviceKey
import dev.eno2.openrgbremote.core.domain.model.sizeRange
import dev.eno2.openrgbremote.core.domain.repository.LightingRepository
import dev.eno2.openrgbremote.sdk.client.LedFrameStreamer
import dev.eno2.openrgbremote.sdk.client.OpenRgbClient
import dev.eno2.openrgbremote.sdk.client.OpenRgbException
import dev.eno2.openrgbremote.sdk.model.ColorArray
import dev.eno2.openrgbremote.sdk.model.ColorMode
import dev.eno2.openrgbremote.sdk.model.DeviceMode
import dev.eno2.openrgbremote.sdk.model.OpenRgbDevice
import dev.eno2.openrgbremote.sdk.protocol.ProtocolException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/**
 * Applies colors and modes through the connections of [ConnectionManager].
 *
 * LED colors always travel as complete device frames through a [LedFrameStreamer]: frames are
 * conflated per device, so dragging in the color picker can call [setColor] as often as it likes
 * without building up a backlog on a slow server. Zone and single-LED changes are merged into the
 * last submitted frame while it is on its way ([PendingFrames]) and into the device's current colors
 * otherwise, which keeps one code path and one ordering guarantee for everything.
 */
class LightingController(
    private val connections: ConnectionManager,
    private val scope: CoroutineScope,
    /** A frame the server has not confirmed by then no longer hides the colors set by other clients. */
    private val pendingFrameTimeoutMillis: Long = 2_000,
) : LightingRepository {

    private inner class Session(val client: OpenRgbClient) {
        private val streamer = LedFrameStreamer(client, scope)
        private val pending = PendingFrames(pendingFrameTimeoutMillis * 1_000_000)
        private val confirmations = scope.launch {
            client.devices.collect { devices -> synchronized(pending) { pending.confirm(devices) } }
        }

        /**
         * Submits the frame that [change] makes of the device's latest colors. Reading, changing and
         * submitting is one step, so overlapping calls cannot revert each other.
         *
         * @param change edits the frame in place; returns false if there is nothing to submit.
         */
        fun submit(key: DeviceKey, change: (IntArray) -> Boolean): Boolean = synchronized(pending) {
            // Read again: the caller's device may be older than the last confirmation.
            val device = client.devices.value.firstOrNull { key.matches(it) } ?: return false
            val frame = pending.baseFor(key, device).toIntArray()
            if (!change(frame)) return false
            pending.submitted(key, device, ColorArray.of(frame))
            streamer.submit(device.id, frame)
            true
        }

        fun dropPending(key: DeviceKey) = synchronized(pending) { pending.drop(key) }

        fun stop() {
            confirmations.cancel()
            streamer.stop()
        }
    }

    private val sessions = ConcurrentHashMap<Long, Session>()

    private companion object {
        const val MAX_MODE_COLORS = 0xFFFFL
    }

    override suspend fun setColor(targets: List<ColorTarget>, rgb: Int, preview: Boolean): Int {
        var reached = 0
        for ((serverId, group) in targets.groupBy { it.key.serverId }) {
            val session = session(serverId) ?: continue
            for (target in group) {
                val device = session.client.devices.value.firstOrNull { target.key.matches(it) } ?: continue
                if (guarded { applyColor(session, device, target, rgb, preview) }) reached++
            }
        }
        return reached
    }

    override suspend fun setFrame(key: DeviceKey, colors: IntArray): Boolean {
        val session = session(key.serverId) ?: return false
        val device = session.client.devices.value.firstOrNull { key.matches(it) } ?: return false
        if (device.ledCount == 0 || device.directModeIndex() == null) return false
        return guarded {
            ensurePerLedMode(session.client, device)
            session.submit(key) { frame ->
                colors.copyInto(frame, endIndex = minOf(colors.size, frame.size))
                true
            }
        }
    }

    override suspend fun setMode(key: DeviceKey, modeIndex: Int, mode: DeviceMode): Boolean =
        withDevice(key) { session, device ->
            session.dropPending(key)
            session.client.updateMode(device.id, modeIndex, mode)
        }

    override suspend fun saveMode(key: DeviceKey, modeIndex: Int, mode: DeviceMode): Boolean =
        withDevice(key) { session, device -> session.client.saveMode(device.id, modeIndex, mode) }

    override suspend fun resizeZone(key: DeviceKey, zoneIndex: Int, newSize: Int): Boolean =
        withDevice(key) { client, device ->
            val zone = device.zones.getOrNull(zoneIndex)
            zone != null && zone.isResizable && newSize.toLong() in zone.sizeRange &&
                client.resizeZone(device.id, zoneIndex, newSize)
        }

    private suspend fun applyColor(session: Session, device: OpenRgbDevice, target: ColorTarget, rgb: Int, preview: Boolean): Boolean {
        if (device.directModeIndex() == null) {
            // No per-LED mode at all (e.g. some RAM or GPU controllers): the only way to set a color
            // is the color list of a mode. That is a mode change, which may write to the device's
            // flash, so it is never done for preview frames.
            if (preview || target is ColorTarget.Led) return false
            val mode = device.activeMode?.takeIf { it.hasModeSpecificColor } ?: return false
            // colorsMin is an unchecked u32 from the server; the color list has a u16 count on the wire.
            val count = maxOf(mode.colors.size.toLong(), mode.colorsMin, 1L).coerceAtMost(MAX_MODE_COLORS).toInt()
            val updated = mode.copy(colorMode = ColorMode.MODE_SPECIFIC, colors = ColorArray.of(IntArray(count) { rgb }))
            return session.client.updateMode(device.id, device.activeModeIndex, updated)
        }
        if (device.ledCount == 0) return false
        ensurePerLedMode(session.client, device)
        return session.submit(target.key) { frame ->
            when (target) {
                is ColorTarget.Device -> frame.fill(rgb)
                is ColorTarget.Zones -> for (index in target.zones) {
                    val zone = device.zones.getOrNull(index) ?: continue
                    val from = zone.startIndex.coerceIn(0, frame.size)
                    val to = (zone.startIndex + zone.ledsCount).coerceIn(from, frame.size)
                    frame.fill(rgb, from, to)
                }
                is ColorTarget.Led -> if (target.index in frame.indices) frame[target.index] = rgb else return@submit false
            }
            true
        }
    }

    /** Hardware effects ignore LED updates, so switch to the per-LED mode before the first frame. */
    private suspend fun ensurePerLedMode(client: OpenRgbClient, device: OpenRgbDevice) {
        val current = client.device(device.id) ?: device
        if (current.activeMode?.hasPerLedColor == true) return
        val index = current.directModeIndex() ?: return
        client.updateMode(current.id, index, current.modes[index].copy(colorMode = ColorMode.PER_LED))
    }

    private suspend fun withDevice(key: DeviceKey, block: suspend (Session, OpenRgbDevice) -> Boolean): Boolean {
        val session = session(key.serverId) ?: return false
        val device = session.client.devices.value.firstOrNull { key.matches(it) } ?: return false
        return guarded { block(session, device) }
    }

    /** A dropped connection is reported through the connection status, not as a crash here. */
    private suspend fun guarded(block: suspend () -> Boolean): Boolean = try {
        block()
    } catch (_: OpenRgbException) {
        false
    } catch (_: ProtocolException) {
        // Commands that reload the device (zone resize) must not crash the app on an unreadable reply.
        false
    }

    /**
     * One streamer per live client; a reconnect creates a new client and therefore a new session.
     * Synchronized: the effect engine and the UI call this concurrently, and two streamers for one
     * client would let an older frame overtake a newer one.
     */
    @Synchronized
    private fun session(serverId: Long): Session? {
        val client = connections.client(serverId)
        val existing = sessions[serverId]
        if (client == null) {
            sessions.remove(serverId)?.stop()
            return null
        }
        if (existing?.client === client) return existing
        existing?.stop()
        return Session(client).also { sessions[serverId] = it }
    }
}
