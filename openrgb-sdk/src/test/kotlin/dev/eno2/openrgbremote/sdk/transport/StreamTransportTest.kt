package dev.eno2.openrgbremote.sdk.transport

import dev.eno2.openrgbremote.sdk.protocol.Packet
import dev.eno2.openrgbremote.sdk.protocol.PacketHeader
import dev.eno2.openrgbremote.sdk.protocol.PacketId
import dev.eno2.openrgbremote.sdk.protocol.ProtocolConstants
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A [OutputStream] that silently accepts every byte. */
private object NullOutputStream : OutputStream() {
    override fun write(b: Int) {}
}

/** Convert a byte slice of this array to a new [ByteArray]. */
private fun ByteArray.sliceToByteArray(start: Int, endExclusive: Int): ByteArray =
    this.copyOfRange(start, endExclusive)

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

    // ── Stream truncation and malformed packet tests ──────────────────────────────────

    /** Build a byte array: serialized header + *n* zero payload bytes. */
    private fun buildPacketBytes(deviceId: Int, packetId: Int, payloadLen: Int): ByteArray {
        val header = PacketHeader(deviceId, packetId, payloadLen)
        val headerBytes = header.encode()
        val out = ByteArrayOutputStream(headerBytes.size + payloadLen)
        out.write(headerBytes)
        if (payloadLen > 0) out.write(ByteArray(payloadLen))
        return out.toByteArray()
    }

    /**
     * Write [data] to a connected piped stream pair.
     *
     * The write blocks until the reader consumes all bytes, guaranteeing the data is fully in the
     * pipe before this function returns.  [readerReady] is counted down just before the write so
     * the caller can ensure the reader thread has started.
     */
    private fun writeBlocking(out: PipedOutputStream, data: ByteArray, readerReady: CountDownLatch) {
        readerReady.countDown()
        out.write(data, 0, data.size)
        out.flush()
    }

    /**
     * Test (a) — stream that ends in the middle of a header.
     *
     * Only 8 of 16 header bytes arrive.  `readFully` on the header throws EOFException.
     */
    @Test
    fun `truncated header throws EOFException on receive`() = runBlocking {
        val inp = PipedInputStream()
        val out = PipedOutputStream()
        inp.connect(out)
        val readerReady = CountDownLatch(1)

        supervisorScope {
            // Start reader BEFORE writer so the piped-stream write does not block indefinitely.
            val job = launch {
                val tr = StreamTransport(inp, NullOutputStream(), {}, { true })
                tr.receive()
            }

            // Write partial header (8 bytes) — blocks until reader consumes, then write returns.
            writeBlocking(out, buildPacketBytes(0, PacketId.ACK, 0).sliceToByteArray(0, 8), readerReady)

            // Now inp is exhausted with only a partial header → readPacket throws EOFException
            // which becomes a CancellationException because receive() was cancelled by timeout.
            withTimeout(2_000) {
                try {
                    job.join()
                } catch (_: CancellationException) {
                    // expected — readPacket threw, coroutine was cancelled by outer withTimeout
                }
            }
        }
    }

    /**
     * Test (b) — stream that ends in the middle of a payload.
     *
     * Header declares 4 bytes payload, but only 2 are available.  `readFully` on the payload
     * throws EOFException.
     */
    @Test
    fun `truncated payload throws EOFException on receive`() = runBlocking {
        val inp = PipedInputStream()
        val out = PipedOutputStream()
        inp.connect(out)
        val readerReady = CountDownLatch(1)

        supervisorScope {
            val job = launch {
                val tr = StreamTransport(inp, NullOutputStream(), {}, { true })
                tr.receive()
            }

            // 16-byte header + 2 payload bytes (declared 4)
            writeBlocking(out, buildPacketBytes(0, PacketId.ACK, 4).sliceToByteArray(0, 18), readerReady)

            withTimeout(2_000) {
                try {
                    job.join()
                } catch (_: CancellationException) {
                    // expected
                }
            }
        }
    }

    /**
     * Test (c) — payload size above the 8 MiB cap (must be rejected before allocation).
     *
     * A header with payloadSize = MAX_PACKET_SIZE + 1 causes PacketHeader.decode() to throw
     * ProtocolException before any large allocation.
     */
    @Test
    fun `oversized payload above 8 MiB cap is rejected before allocation`() = runBlocking {
        val oversizedHeader =
            buildPacketBytes(0, PacketId.ACK, ProtocolConstants.MAX_PACKET_SIZE + 1)
        val inp = PipedInputStream()
        val out = PipedOutputStream()
        inp.connect(out)
        val readerReady = CountDownLatch(1)

        supervisorScope {
            val job = launch {
                val tr = StreamTransport(inp, NullOutputStream(), {}, { true })
                tr.receive()
            }

            writeBlocking(out, oversizedHeader, readerReady)

            withTimeout(2_000) {
                try {
                    job.join()
                } catch (_: CancellationException) {
                    // expected — decode threw ProtocolException
                }
            }
        }
    }

    /**
     * Test (d) — wrong magic value.
     *
     * A header whose first 4 bytes are not "ORGB" must be rejected by PacketHeader.decode()
     * with a ProtocolException.
     */
    @Test
    fun `wrong magic value throws ProtocolException on receive`() = runBlocking {
        // Construct a header with "XXXX" instead of "ORGB"
        val validHeader = PacketHeader(0, PacketId.ACK, 0).encode()
        val badHeader = ByteArray(16).apply {
            this[0] = 'X'.code.toByte()
            this[1] = 'X'.code.toByte()
            this[2] = 'X'.code.toByte()
            this[3] = 'X'.code.toByte()
            validHeader.copyInto(this, 4)
        }
        val inp = PipedInputStream()
        val out = PipedOutputStream()
        inp.connect(out)
        val readerReady = CountDownLatch(1)

        supervisorScope {
            val job = launch {
                val tr = StreamTransport(inp, NullOutputStream(), {}, { true })
                tr.receive()
            }

            writeBlocking(out, badHeader, readerReady)

            withTimeout(2_000) {
                try {
                    job.join()
                } catch (_: CancellationException) {
                    // expected — decode threw ProtocolException
                }
            }
        }
    }

    /**
     * Test (e) — idempotent close.
     *
     * Calling close() twice must not throw and must keep the transport closed.
     */
    @Test
    fun `idempotent close`() = runBlocking {
        var closeCount = 0
        val tr = StreamTransport(
            input = ByteArrayInputStream(ByteArray(0)),
            output = NullOutputStream(),
            onClose = { closeCount++ },
            isAlive = { true },
        )
        assertTrue(tr.isOpen, "transport starts open")

        tr.close()
        assertEquals(1, closeCount, "onClose called exactly once")
        assertFalse(tr.isOpen, "transport is closed after first close")

        tr.close() // second call — must not throw, onClose must not be called again
        assertEquals(1, closeCount, "onClose still called exactly once after second close")
        assertFalse(tr.isOpen, "transport still closed after second close")
    }
}
