package dev.eno2.openrgbremote.sdk.protocol

import dev.eno2.openrgbremote.sdk.Fixtures
import dev.eno2.openrgbremote.sdk.Fixtures.hex
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

class ResponsesTest {

    @Test
    fun `ack carries acked packet id and status`() {
        // Captured from OpenRGB 1.0: ACK for REQUEST_PROTOCOL_VERSION (40) with status OK.
        val ack = Responses.ack(Packet(0, PacketId.ACK, hex("28000000 00000000")))
        assertEquals(Ack(0, PacketId.REQUEST_PROTOCOL_VERSION, AckStatus.OK), ack)
        val rejected = Responses.ack(Packet(9, PacketId.ACK, hex("1a040000 04000000")))
        assertEquals(AckStatus.ERROR_INVALID_ID, rejected.status)
        assertEquals(9, rejected.deviceId)
        assertEquals(AckStatus.UNKNOWN, Responses.ack(Packet(0, PacketId.ACK, hex("00000000 63000000"))).status)
    }

    @Test
    fun `server name string as sent by OpenRGB 1_0`() {
        val payload = "OpenRGB 1.0".toByteArray() + 0
        assertEquals("OpenRGB 1.0", Responses.string(Packet(0, PacketId.SET_SERVER_NAME, payload)))
    }

    @Test
    fun `controller id list size must match the count for protocol 6`() {
        assertFailsWith<ProtocolException> {
            Responses.controllerIds(Packet(0, PacketId.REQUEST_CONTROLLER_COUNT, hex("02000000 05000000")), 6)
        }
        assertEquals(listOf(5, 9), Responses.controllerIds(Packet(0, PacketId.REQUEST_CONTROLLER_COUNT, hex("02000000 05000000 09000000")), 6))
    }

    @Test
    fun `huge controller count in a tiny protocol 5 packet is rejected`() {
        assertFailsWith<ProtocolException> {
            Responses.controllerIds(Packet(0, PacketId.REQUEST_CONTROLLER_COUNT, hex("ffffff7f")), 5)
        }
    }

    @Test
    fun `signal update with device description`() {
        val deviceData = Fixtures.bytes("v6_device2.bin")
        // SIGNALUPDATE = data_size + reason + device data without its own data_size field.
        val body = deviceData.copyOfRange(4, deviceData.size)
        val w = LittleEndianWriter().i32(8 + body.size).i32(UpdateReason.UPDATE_MODE).bytes(body)
        val update = Responses.signalUpdate(Packet(2, PacketId.RGBCONTROLLER_SIGNALUPDATE, w.toByteArray()), 6, 4)
        assertIs<SignalUpdate.Description>(update)
        assertEquals("Debug ARGB Controller", update.device.name)
        assertEquals(2, update.device.id)
        assertEquals(4, update.device.index)
    }

    @Test
    fun `signal update with wrong data_size is rejected`() {
        assertFailsWith<ProtocolException> {
            Responses.signalUpdate(Packet(0, PacketId.RGBCONTROLLER_SIGNALUPDATE, hex("ff000000 00000000 0000")), 6, 0)
        }
    }

    @Test
    fun `wrong packet type is rejected`() {
        assertFailsWith<ProtocolException> { Responses.protocolVersion(Packet(0, PacketId.ACK, hex("06000000"))) }
    }

    private fun profileList(payload: ByteArray) = Responses.profileList(Packet(0, PacketId.PROFILEMANAGER_GET_PROFILE_LIST, payload))

    @Test
    fun `empty profile list`() {
        assertEquals(emptyList(), profileList(hex("06000000 0000")))
    }

    @Test
    fun `profile list with several names including non-ASCII ones`() {
        // data_size=28, 3 names: "Night", "Gr\u00fcn", "\u5915"; lengths include the NUL.
        val payload = hex("1c000000 0300  0600 4e69676874 00  0600 4772c3bc6e 00  0400 e5a495 00")
        assertEquals(listOf("Night", "Gr\u00fcn", "\u5915"), profileList(payload))
    }

    @Test
    fun `every truncated profile list fails with ProtocolException`() {
        val payload = hex("15000000 0200  0600 4e69676874 00  0500 4772c3bc 00")
        assertEquals(2, profileList(payload).size)
        for (size in 0 until payload.size) {
            assertFailsWith<ProtocolException>("cut to $size bytes") { profileList(payload.copyOf(size)) }
            // Also when data_size agrees with the cut packet, so the entry checks have to catch it.
            if (size >= 4) {
                val consistent = payload.copyOf(size).also { it[0] = size.toByte() }
                assertFailsWith<ProtocolException>("consistently cut to $size bytes") { profileList(consistent) }
            }
        }
    }

    @Test
    fun `oversized counts and lengths in a profile list fail with ProtocolException`() {
        listOf(
            "06000000 ffff", // count without entries
            "09000000 0100 ffff 00", // name longer than the packet
            "08000000 0100 0000", // length 0 has no room for the NUL
            "0a000000 0100 0200 4142", // not NUL-terminated
            "07000000 0000 00", // trailing bytes
            "ffffffff 0000", // data_size does not match
        ).forEach { assertFailsWith<ProtocolException>(it) { profileList(hex(it)) } }
    }
}
