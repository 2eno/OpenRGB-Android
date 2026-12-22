package dev.eno2.openrgbremote.sdk.transport

import dev.eno2.openrgbremote.sdk.protocol.Packet
import dev.eno2.openrgbremote.sdk.protocol.PacketId
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StreamTransportTest {

    /** An output stream whose write blocks until [release] is called, like a peer that stopped reading. */
    private class BlockingOutput : OutputStream() {
        val entered = CountDownLatch(1)
        val unblocked = CountDownLatch(1)
        private val gate = CountDownLatch(1)

        fun release() = gate.countDown()

        override fun write(b: Int) = write(byteArrayOf(b.toByte()))

        override fun write(b: ByteArray, off: Int, len: Int) {
            entered.countDown()
            gate.await()
            unblocked.countDown()
            throw IOException("stream closed")
        }
    }

    private val packet = Packet(0, PacketId.REQUEST_CONTROLLER_COUNT, ByteArray(0))

    @Test
    fun `a timed-out send closes the transport and frees the blocked writer`() = runBlocking {
        val output = BlockingOutput()
        val transport = StreamTransport(ByteArrayInputStream(ByteArray(0)), output, onClose = { output.release() })

        val result = withTimeoutOrNull(200) { transport.send(packet) }

        assertNull(result, "send must be abandoned by the timeout")
        assertTrue(output.entered.await(1, TimeUnit.SECONDS), "the write was started")
        assertTrue(output.unblocked.await(2, TimeUnit.SECONDS), "closing the transport released the writer thread")
        assertFalse(transport.isOpen)
    }

    @Test
    fun `after a timed-out send the write lock is free and later sends fail fast`() = runBlocking {
        val output = BlockingOutput()
        val transport = StreamTransport(ByteArrayInputStream(ByteArray(0)), output, onClose = { output.release() })
        withTimeoutOrNull(200) { transport.send(packet) }

        // If the lock were still held this would hang and trip the outer timeout instead.
        val error = withTimeout(2_000) { assertFailsWith<IOException> { transport.send(packet) } }
        assertEquals("Connection closed", error.message)
    }
}
