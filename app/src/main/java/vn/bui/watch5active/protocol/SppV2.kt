package vn.bui.watch5active.protocol

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * SPPv2 — khung gói tin Bluetooth Classic dùng cho Redmi Watch 5 Active.
 *
 * Nguồn: Gadgetbridge, XiaomiSppPacketV2.java / XiaomiSppProtocolV2.java
 * (AGPL-3.0, xem README). Chỉ port lại định dạng gói tin, không copy nguyên app.
 *
 * Khung gói (little-endian):
 *   [0..1]  preamble 0xA5 0xA5
 *   [2]     packet type (nibble thấp): 1 = ACK, 2 = SESSION_CONFIG, 3 = DATA
 *   [3]     sequence number
 *   [4..5]  độ dài payload (u16 LE)
 *   [6..7]  CRC-16/ARC của payload (poly 0x8005, init 0)
 *   [8..]   payload
 *
 * Session config (gói mở phiên, opcode 1) — lấy đúng byte dump của app chính thức
 * mà Gadgetbridge ghi lại: version 01.00.00, max packet 64512 (0xFC00),
 * TX window 32, send timeout 10000 ms.
 */
object SppV2 {
    val PREAMBLE = byteArrayOf(0xA5.toByte(), 0xA5.toByte())

    const val TYPE_ACK = 1
    const val TYPE_SESSION_CONFIG = 2
    const val TYPE_DATA = 3

    const val OPCODE_START_SESSION_REQUEST = 1
    const val OPCODE_START_SESSION_RESPONSE = 2

    /** Kênh trong DataPacket: protobuf = 1 (mã hoá sau auth), data = 2 (plain), activity = 5 (mã hoá). */
    enum class Channel { Unknown, ProtobufCommand, Activity, Data, Authentication }

    const val OPCODE_SEND_PLAINTEXT = 1
    const val OPCODE_SEND_ENCRYPTED = 2

    fun opcodeForChannel(channel: Channel): Int = when (channel) {
        Channel.Authentication, Channel.Data -> OPCODE_SEND_PLAINTEXT
        Channel.ProtobufCommand, Channel.Activity -> OPCODE_SEND_ENCRYPTED
        else -> -1
    }

    fun rawChannel(channel: Channel): Int = when (channel) {
        Channel.Authentication, Channel.ProtobufCommand -> 1
        Channel.Data -> 2
        Channel.Activity -> 5
        else -> -1
    }

    fun channelFromRaw(raw: Int): Channel = when (raw) {
        1 -> Channel.ProtobufCommand
        2 -> Channel.Data
        5 -> Channel.Activity
        else -> Channel.Unknown
    }

    /** CRC-16/ARC, y hệt Gadgetbridge (poly 0x8005, init 0, refin/refout). */
    fun crc16Arc(payload: ByteArray): Int {
        var crc = 0
        for (b in payload) {
            for (j in 0 until 8) {
                crc = crc shl 1
                if ((((crc shr 16) and 1) xor ((b.toInt() shr j) and 1)) == 1) {
                    crc = crc xor 0x8005
                }
            }
        }
        return Integer.reverse(crc) ushr 16
    }

    fun encode(packetType: Int, sequenceNumber: Int, payload: ByteArray): ByteArray {
        val buf = ByteBuffer.allocate(8 + payload.size).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(PREAMBLE)
        buf.put((packetType and 0x0F).toByte())
        buf.put((sequenceNumber and 0xFF).toByte())
        buf.putShort(payload.size.toShort())
        buf.putShort(crc16Arc(payload).toShort())
        buf.put(payload)
        return buf.array()
    }

    fun sessionConfigPayload(opcode: Int): ByteArray = byteArrayOf(
        opcode.toByte(),
        // VERSION (type 1) = 01.00.00
        1, 0x03, 0x00, 0x01, 0x00, 0x00,
        // MAX_PACKET_SIZE (type 2) = 0xfc00 -> 64512
        2, 0x02, 0x00, 0x00, 0xFC.toByte(),
        // TX_WIN (type 3) = 0x0020 -> 32
        3, 0x02, 0x00, 0x20, 0x00,
        // SEND_TIMEOUT (type 4) = 0x2710 -> 10000 ms
        4, 0x02, 0x10, 0x27
    )

    fun ackPacket(sequenceNumber: Int): ByteArray =
        encode(TYPE_ACK, sequenceNumber, ByteArray(0))

    fun sessionConfigPacket(sequenceNumber: Int): ByteArray =
        encode(TYPE_SESSION_CONFIG, sequenceNumber, sessionConfigPayload(OPCODE_START_SESSION_REQUEST))

    fun dataPacket(
        channel: Channel,
        sequenceNumber: Int,
        payload: ByteArray,
        encrypt: (ByteArray) -> ByteArray
    ): ByteArray {
        val opcode = opcodeForChannel(channel)
        val body = if (opcode == OPCODE_SEND_ENCRYPTED) encrypt(payload) else payload
        val packetPayload = ByteBuffer.allocate(2 + body.size)
            .put((rawChannel(channel) and 0x0F).toByte())
            .put((opcode and 0xFF).toByte())
            .put(body)
            .array()
        return encode(TYPE_DATA, sequenceNumber, packetPayload)
    }

    sealed class Decoded {
        data class Ack(val sequenceNumber: Int) : Decoded()
        data class SessionConfig(val sequenceNumber: Int, val opcode: Int) : Decoded()
        data class Data(
            val sequenceNumber: Int,
            val channel: Channel,
            val opcode: Int,
            val payload: ByteArray
        ) : Decoded()
    }

    /** Giải mã 1 gói đầy đủ. Trả null nếu thiếu byte / sai preamble / sai CRC. */
    fun decode(bytes: ByteArray): Decoded? {
        if (bytes.size < 8) return null
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val magic = ByteArray(2).also { buf.get(it) }
        if (!magic.contentEquals(PREAMBLE)) return null
        val packetType = buf.get().toInt() and 0x0F
        val sequenceNumber = buf.get().toInt() and 0xFF
        val payloadLength = buf.getShort().toInt() and 0xFFFF
        val givenChecksum = buf.getShort().toInt() and 0xFFFF
        if (buf.remaining() < payloadLength) return null
        val payload = ByteArray(payloadLength).also { buf.get(it) }
        if (crc16Arc(payload) != givenChecksum) return null

        return when (packetType) {
            TYPE_ACK -> Decoded.Ack(sequenceNumber)
            TYPE_SESSION_CONFIG -> {
                val opcode = if (payload.isNotEmpty()) payload[0].toInt() and 0xFF else -1
                Decoded.SessionConfig(sequenceNumber, opcode)
            }
            TYPE_DATA -> {
                if (payload.size < 2) return null
                val channel = channelFromRaw(payload[0].toInt() and 0x0F)
                val opcode = payload[1].toInt() and 0xFF
                Decoded.Data(sequenceNumber, channel, opcode, payload.copyOfRange(2, payload.size))
            }
            else -> null
        }
    }

    /** Độ dài gói đầy đủ từ header, để tách stream SPP thành từng gói. -1 nếu chưa đủ header. */
    fun fullPacketLength(buffer: ByteArray): Int {
        if (buffer.size < 8) return -1
        val len = ByteBuffer.wrap(buffer, 4, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xFFFF
        return 8 + len
    }
}
