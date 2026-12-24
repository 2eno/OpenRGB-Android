package dev.eno2.openrgbremote.sdk.transport

import dev.eno2.openrgbremote.sdk.protocol.Packet
import dev.eno2.openrgbremote.sdk.protocol.PacketHeader
import dev.eno2.openrgbremote.sdk.protocol.PacketId
import dev.eno2.openrgbremote.sdk.protocol.ProtocolConstants
import dev.eno2.openrgbremote.sdk.protocol.ProtocolException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.OutputStream
import java.io.SequenceInputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** An [OutputStream] that silently accepts every byte. */
private class NullOutputStream : OutputStream() {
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
     * Build a [SequenceInputStream] from [data] followed by an empty stream.
     * This guarantees that after [data] is exhausted the reader gets EOF,
     * so [java.io.DataInputStream.readFully] throws [EOFException].
     */
    private fun eofStream(data: ByteArray) = SequenceInputStream(
        ByteArrayInputStream(data),
        ByteArrayInputStream(ByteArray(0)),
    )

    /**
     * Test (a) — stream that ends in the middle of a header.
     *
     * Only 8 of 16 header bytes arrive. `readFully` on the header throws EOFException.
     */
    @Test
    fun `truncated header throws EOFException on receive`() = runBlocking {
        val partialHeader = buildPacketBytes(0, PacketId.ACK, 0).sliceToByteArray(0, 8)

        val tr = StreamTransport(
            eofStream(partialHeader),
            NullOutputStream(),
            onClose = {},
            isAlive = { true },
        )

        withTimeout(3_000) {
            try {
                tr.receive()
                assertTrue(false, "receive() should have thrown")
            } catch (_: EOFException) {
                // expected — stream ended before a full 16-byte header arrived
            }
        }
    }

    /**
     * Test (b) — stream that ends in the middle of a payload.
     *
     * Header declares 4 bytes payload, but only 2 are available. `readFully` on the payload
     * throws EOFException.
     */
    @Test
    fun `truncated payload throws EOFException on receive`() = runBlocking {
        // 16-byte header + 2 payload bytes (declared 4 in header)
        val partial = buildPacketBytes(0, PacketId.ACK, 4).sliceToByteArray(0, 18)

        val tr = StreamTransport(
            eofStream(partial),
            NullOutputStream(),
            onClose = {},
            isAlive = { true },
        )

        withTimeout(3_000) {
            try {
                tr.receive()
                assertTrue(false, "receive() should have thrown")
            } catch (_: EOFException) {
                // expected — stream ended before the declared payload arrived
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
        // craftHeader writes only the 16-byte header, avoiding an 8 MiB allocation
        val raw = craftHeader(0, PacketId.ACK, ProtocolConstants.MAX_PACKET_SIZE + 1)

        val tr = StreamTransport(
            eofStream(raw),
            NullOutputStream(),
            onClose = {},
            isAlive = { true },
        )

        withTimeout(3_000) {
            try {
                tr.receive()
                assertTrue(false, "receive() should have thrown ProtocolException")
            } catch (_: ProtocolException) {
                // expected — decode rejected payload size exceeding MAX_PACKET_SIZE
            }
        }
    }

    /**
     * Test (c.1) — custom maxPayloadSize rejects payloads within the 8 MiB range.
     *
     * A transport configured with a 4 KiB limit must reject a 1 MiB announcement before allocating.
     */
    @Test
    fun `transport with small maxPayloadSize rejects mid-range payloads before allocation`() = runBlocking {
        // craftHeader writes only the 16-byte header — no payload buffer
        val raw = craftHeader(0, PacketId.ACK, 1024 * 1024)

        val tr = StreamTransport(
            eofStream(raw),
            NullOutputStream(),
            onClose = {},
            isAlive = { true },
            maxPayloadSize = 4096,
        )

        withTimeout(3_000) {
            try {
                tr.receive()
                assertTrue(false, "receive() should have thrown ProtocolException")
            } catch (_: ProtocolException) {
                // expected — payload size exceeds the transport's 4 KiB limit
            }
        }
    }

    /**
     * Test (c.2) — payloads within the custom maxPayloadSize still round-trip normally.
     */
    @Test
    fun `transport with small maxPayloadSize still accepts payloads up to the limit`() = runBlocking {
        val payload = ByteArray(2048) { it.toByte() }
        val pkt = Packet(42, PacketId.ACK, payload)
        val bytes = pkt.encode()

        val tr = StreamTransport(
            eofStream(bytes),
            NullOutputStream(),
            onClose = {},
            isAlive = { true },
            maxPayloadSize = 4096,
        )

        val received = receiveWithTimeout(tr, 3_000)
        assertEquals(42, received.deviceId)
        assertEquals(PacketId.ACK, received.packetId)
        assertTrue(received.payload contentEquals payload)
    }

    /**
     * Build a raw 16-byte header with given (deviceId, packetId, payloadSize) without allocating
     * any payload buffer.
     */
    private fun craftHeader(deviceId: Int, packetId: Int, payloadSize: Int): ByteArray {
        val out = ByteArrayOutputStream(16)
        val stream = java.io.DataOutputStream(out)
        // Write magic "ORGB"
        for (i in 0..3) stream.writeByte(ProtocolConstants.MAGIC[i].toInt())
        stream.writeInt(deviceId)
        stream.writeInt(packetId)
        stream.writeInt(payloadSize)
        stream.flush()
        return out.toByteArray()
    }

    /**
     * Test (d) — wrong magic value.
     *
     * A header whose first 4 bytes are not "ORGB" must be rejected by PacketHeader.decode()
     * with a ProtocolException.
     */
    @Test
    fun `wrong magic value throws ProtocolException on receive`() = runBlocking {
        val validHeader = PacketHeader(0, PacketId.ACK, 0).encode()
        val badHeader = ByteArray(16).apply {
            this[0] = 'X'.code.toByte()
            this[1] = 'X'.code.toByte()
            this[2] = 'X'.code.toByte()
            this[3] = 'X'.code.toByte()
            // Copy remaining 12 bytes of the valid header (offset 4..16) into position 4
            validHeader.copyInto(this, 4, 4, 16)
        }

        val tr = StreamTransport(
            eofStream(badHeader),
            NullOutputStream(),
            onClose = {},
            isAlive = { true },
        )

        withTimeout(3_000) {
            try {
                tr.receive()
                assertTrue(false, "receive() should have thrown ProtocolException")
            } catch (_: ProtocolException) {
                // expected — decode rejected wrong magic value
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

    /**
     * Helper: assert that [assertNotNull] on the result of [withTimeoutOrNull] succeeds,
     * meaning the transport delivered a complete packet within the timeout.
     */
    private suspend fun receiveWithTimeout(tr: StreamTransport, ms: Long): Packet =
        withTimeout(ms) { tr.receive() }

    /**
     * Sanity check: a complete valid packet round-trips through the transport without error.
     */
    @Test
    fun `valid packet round-trips`() = runBlocking {
        val payload = byteArrayOf(1, 2, 3, 4)
        val pkt = Packet(42, PacketId.ACK, payload)
        val bytes = pkt.encode()

        val tr = StreamTransport(
            eofStream(bytes),
            NullOutputStream(),
            onClose = {},
            isAlive = { true },
        )

        val received = receiveWithTimeout(tr, 3_000)
        assertEquals(42, received.deviceId)
        assertEquals(PacketId.ACK, received.packetId)
        assertEquals(payload.contentToString(), received.payload.contentToString())
    }
}
