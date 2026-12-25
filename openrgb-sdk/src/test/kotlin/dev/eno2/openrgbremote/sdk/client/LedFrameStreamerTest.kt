package dev.eno2.openrgbremote.sdk.client

import dev.eno2.openrgbremote.sdk.testing.FakeOpenRgbServer
import dev.eno2.openrgbremote.sdk.testing.GarbageServer
import dev.eno2.openrgbremote.sdk.testing.closedPort
import dev.eno2.openrgbremote.sdk.protocol.DeviceCodec
import dev.eno2.openrgbremote.sdk.protocol.LittleEndianReader
import dev.eno2.openrgbremote.sdk.protocol.PacketId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

class LedFrameStreamerTest {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val closeables = mutableListOf<AutoCloseable>()

    @AfterEach
    fun tearDown() {
        scope.cancel()
        closeables.forEach { runCatching { it.close() } }
    }

    /** Counts active (non-completed) child jobs under the scope's root job. */
    private fun activeChildCount(): Int =
        scope.coroutineContext[kotlinx.coroutines.Job]?.children?.count { !it.isCompleted }
            ?: 0

    private val config = OpenRgbClientConfig(heartbeatIntervalMillis = 0)

    @Test
    fun `slow server receives fewer frames but always the latest one`() = runBlocking {
        withTimeout(20_000) {
            // Each UpdateLEDs takes the server 30 ms, frames are produced every millisecond.
            val server = FakeOpenRgbServer(6, ackDelayMillis = 30).also { closeables += it }
            val client = OpenRgbClient("127.0.0.1", server.port, config).also { closeables += it }
            client.connect()
            val streamer = LedFrameStreamer(client, scope, maxInFlight = 1, ackTimeoutMillis = 1_000)

            repeat(200) { frame ->
                streamer.submit(100, IntArray(8) { frame })
                delay(1)
            }
            val last = IntArray(8) { 199 }
            var received: IntArray? = null
            for (attempt in 0 until 200) {
                received = server.packets(PacketId.RGBCONTROLLER_UPDATELEDS).lastOrNull()
                    ?.let { DeviceCodec.decodeColors(LittleEndianReader(it.payload, 4)).toIntArray() }
                if (received.contentEquals(last)) break
                delay(25)
            }
            assertTrue(received.contentEquals(last), "latest frame must arrive")
            delay(100) // let the sender update its counters after the final write

            val stats = streamer.stats.value
            assertEquals(200, stats.submitted)
            assertTrue(stats.sent < 100, "conflation should skip most frames, sent=${stats.sent}")
            assertTrue(stats.dropped > 100, "dropped=${stats.dropped}")
            assertEquals(stats.sent.toInt(), server.packets(PacketId.RGBCONTROLLER_UPDATELEDS).size)
            streamer.stop()
        }
    }

    @Test
    fun `streams to several devices independently`() = runBlocking {
        withTimeout(20_000) {
            val server = FakeOpenRgbServer(4).also { closeables += it }
            val client = OpenRgbClient("127.0.0.1", server.port, config.copy(protocolVersionTimeoutMillis = 300)).also { closeables += it }
            client.connect()
            val streamer = LedFrameStreamer(client, scope)
            streamer.submit(0, IntArray(8) { 0x0000FF })
            streamer.submit(1, IntArray(4) { 0x00FF00 })
            for (attempt in 0 until 200) {
                if (server.packets(PacketId.RGBCONTROLLER_UPDATELEDS).size == 2) break
                delay(25)
            }
            assertEquals(setOf(0, 1), server.packets(PacketId.RGBCONTROLLER_UPDATELEDS).map { it.deviceId }.toSet())
            streamer.stop()
        }
    }

    @Test
    fun `submit after stop does not create a new lane or job`() = runBlocking {
        withTimeout(10_000) {
            val server = FakeOpenRgbServer(4).also { closeables += it }
            val client = OpenRgbClient("127.0.0.1", server.port, config).also { closeables += it }
            client.connect()
            val streamer = LedFrameStreamer(client, scope)

            // First submit creates one lane/job
            streamer.submit(1, intArrayOf(0xFF0000))
            assertEquals(1, activeChildCount(), "exactly one lane job should be active after first submit")

            // Stop cancels all lanes
            streamer.stop()
            delay(50)
            assertEquals(0, activeChildCount(), "all lane jobs should be cancelled after stop")

            // Submit after stop must not create a new lane/job
            streamer.submit(1, intArrayOf(0x00FF00))
            delay(50)
            val count = activeChildCount()
            if (count != 0) {
                fail("submit after stop created $count active child job(s); expected 0. " +
                    "This leaks a coroutine in the application scope.")
            }
            // Also verify nothing was sent
            val packets = server.packets(PacketId.RGBCONTROLLER_UPDATELEDS)
            assertEquals(1, packets.size, "only the first frame should have been sent")
        }
    }

    @Test
    fun `concurrent submit and stop leaves no active lane`() = runBlocking {
        withTimeout(10_000) {
            val server = FakeOpenRgbServer(4).also { closeables += it }
            val client = OpenRgbClient("127.0.0.1", server.port, config).also { closeables += it }
            client.connect()
            val streamer = LedFrameStreamer(client, scope)

            // Fire concurrent submits and stop
            val job = scope.launch {
                repeat(100) { i ->
                    streamer.submit(1, intArrayOf(i))
                }
            }

            delay(20) // let the submit loop start
            streamer.stop()

            job.join()
            delay(100) // let cancelled jobs finish

            val count = activeChildCount()
            if (count != 0) {
                fail("concurrent submit/stop left $count active child job(s); expected 0")
            }
        }
    }
}
