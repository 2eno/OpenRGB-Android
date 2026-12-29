package dev.eno2.openrgbremote.core.data.lighting

import dev.eno2.openrgbremote.core.domain.model.DeviceKey
import dev.eno2.openrgbremote.core.domain.model.find
import dev.eno2.openrgbremote.sdk.model.ColorArray
import dev.eno2.openrgbremote.sdk.model.OpenRgbDevice

/**
 * Remembers the frames submitted to the devices of one client until the client's own colors show
 * them, so that the next partial change can build on them.
 *
 * Devices are identified by [DeviceKey], because ids are only list indices before protocol 6.
 * Not thread-safe: the owner guards all calls with one lock.
 */
internal class PendingFrames(private val timeoutNanos: Long) {

    private class Entry(var clientColors: ColorArray) {
        /** Unconfirmed frames, oldest first. */
        val frames = ArrayDeque<ColorArray>()
        var submittedAt = 0L
    }

    private val entries = HashMap<DeviceKey, Entry>()

    /** The colors [device] has once everything submitted so far has arrived. */
    fun baseFor(key: DeviceKey, device: OpenRgbDevice): ColorArray {
        val entry = entries[key] ?: return device.colors
        val last = entry.frames.last()
        if (System.nanoTime() - entry.submittedAt < timeoutNanos && last.size == device.ledCount) return last
        entries.remove(key)
        return device.colors
    }

    fun submitted(key: DeviceKey, device: OpenRgbDevice, frame: ColorArray) {
        val entry = entries.getOrPut(key) { Entry(device.colors) }
        if (entry.frames.size == MAX_FRAMES) entry.frames.removeFirst()
        entry.frames.addLast(frame)
        entry.submittedAt = System.nanoTime()
    }

    /**
     * Drops the frames that the client's colors confirm. The oldest match counts: if the same colors
     * were submitted twice, the later frame and those in between may still be on their way.
     */
    fun confirm(devices: List<OpenRgbDevice>) {
        if (entries.isEmpty()) return
        entries.entries.removeAll { (key, entry) ->
            val colors = devices.find(key)?.colors
            // The same instance is no news, only another device or property has changed.
            if (colors == null || colors === entry.clientColors) return@removeAll false
            entry.clientColors = colors
            val confirmed = entry.frames.indexOf(colors)
            repeat(confirmed + 1) { entry.frames.removeFirst() }
            entry.frames.isEmpty()
        }
    }

    fun drop(key: DeviceKey) {
        entries.remove(key)
    }

    private companion object {
        /** Bounds the memory when effect frames are never confirmed. */
        const val MAX_FRAMES = 64
    }
}
