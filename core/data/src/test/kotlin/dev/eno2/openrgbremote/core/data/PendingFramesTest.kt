package dev.eno2.openrgbremote.core.data

import dev.eno2.openrgbremote.core.data.lighting.PendingFrames
import dev.eno2.openrgbremote.core.domain.model.DeviceKey
import dev.eno2.openrgbremote.sdk.model.ColorArray
import dev.eno2.openrgbremote.sdk.model.OpenRgbDevice
import dev.eno2.openrgbremote.sdk.testing.FakeOpenRgbServer
import org.junit.Test
import kotlin.test.assertEquals

class PendingFramesTest {

    private val pending = PendingFrames(timeoutNanos = 60_000_000_000)
    private val initial = FakeOpenRgbServer.device(0, "Strip", 2)
    private val key = DeviceKey.of(1, initial)
    private val red = colors(0xFF0000)
    private val blue = colors(0x0000FF)

    private fun colors(rgb: Int, count: Int = 2) = ColorArray.of(IntArray(count) { rgb })
    private fun showing(colors: ColorArray): OpenRgbDevice = initial.copy(colors = colors)

    @Test
    fun `the echo of an earlier equal frame does not confirm the latest one`() {
        listOf(red, blue, red).forEach { pending.submitted(key, initial, it) }
        pending.confirm(listOf(showing(colors(0xFF0000))))
        pending.confirm(listOf(showing(blue)))
        assertEquals(red, pending.baseFor(key, showing(blue)))
        pending.confirm(listOf(showing(red)))
        assertEquals(blue, pending.baseFor(key, showing(blue)), "all frames confirmed")
    }

    @Test
    fun `unchanged client colors confirm nothing`() {
        pending.submitted(key, initial, red)
        pending.submitted(key, initial, colors(0))
        pending.confirm(listOf(initial))
        assertEquals(colors(0), pending.baseFor(key, showing(red)))
    }

    @Test
    fun `a frame stays with its device when the list index changes`() {
        val other = FakeOpenRgbServer.device(0, "Other", 2)
        pending.submitted(key, initial, red)
        pending.confirm(emptyList()) // list reload before protocol 6
        pending.confirm(listOf(other, initial.copy(id = 1)))
        assertEquals(red, pending.baseFor(key, initial.copy(id = 1)))
        assertEquals(other.colors, pending.baseFor(DeviceKey.of(1, other), other))
    }

    @Test
    fun `a new LED count and an explicit drop discard the frame`() {
        pending.submitted(key, initial, red)
        assertEquals(colors(0, count = 3), pending.baseFor(key, showing(colors(0, count = 3))))
        pending.submitted(key, initial, red)
        pending.drop(key)
        assertEquals(initial.colors, pending.baseFor(key, initial))
    }
}
