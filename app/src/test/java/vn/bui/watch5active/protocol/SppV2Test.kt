package vn.bui.watch5active.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Unit test cho framing SPPv2 — chạy được bằng `./gradlew testDebugUnitTest`.
 * Đã chạy thử local bằng kotlinc standalone ngày 02/12/2026: PASS.
 */
class SppV2Test {
    @Test
    fun sessionConfigRoundtrip() {
        val packet = SppV2.sessionConfigPacket(0)
        assertEquals(29, packet.size)
        assertEquals(0xA5.toByte(), packet[0])
        assertEquals(0xA5.toByte(), packet[1])
        val decoded = SppV2.decode(packet) as SppV2.Decoded.SessionConfig
        assertEquals(1, decoded.opcode)
        assertEquals(packet.size, SppV2.fullPacketLength(packet))
    }

    @Test
    fun dataPacketRoundtrip() {
        val payload = "hello-watch".toByteArray()
        val packet = SppV2.dataPacket(SppV2.Channel.Data, 7, payload) { it }
        val decoded = SppV2.decode(packet) as SppV2.Decoded.Data
        assertEquals(SppV2.Channel.Data, decoded.channel)
        assertEquals(7, decoded.sequenceNumber)
        assertArrayEquals(payload, decoded.payload)
    }

    @Test
    fun corruptByteFailsCrc() {
        val packet = SppV2.dataPacket(SppV2.Channel.Data, 7, "hello".toByteArray()) { it }
        val bad = packet.copyOf()
        bad[bad.size - 1] = (bad[bad.size - 1].toInt() xor 0xFF).toByte()
        assertNull(SppV2.decode(bad))
    }

    @Test
    fun ackRoundtrip() {
        val packet = SppV2.ackPacket(3)
        val decoded = SppV2.decode(packet) as SppV2.Decoded.Ack
        assertEquals(3, decoded.sequenceNumber)
    }

    @Test
    fun emptyPayloadCrcIsZero() {
        assertEquals(0, SppV2.crc16Arc(ByteArray(0)))
    }
}
