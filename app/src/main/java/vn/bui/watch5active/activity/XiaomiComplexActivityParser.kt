package vn.bui.watch5active.activity

import java.nio.ByteBuffer

/**
 * Parser bit-packed cho file Daily Details — port nguyên văn
 * XiaomiComplexActivityParser.java (Gadgetbridge, AGPL-3.0).
 *
 * Mỗi phút là 1 "sample" gồm nhiều group; header (4-6 byte, tùy version)
 * chứa 2 nibble cho mỗi group: nibble bit 3 (0x8) = group có tồn tại,
 * các bit còn lại cho biết trong group có những trường con nào
 * (hasFirst/hasSecond/hasThird). Mỗi group đọc 8/16/32 bit từ buffer.
 */
class XiaomiComplexActivityParser(
    private val header: ByteArray,
    private val buf: ByteBuffer
) {
    private var currentGroup = -1
    private var currentGroupBits = 0
    private var currentVal = 0

    fun reset() {
        currentGroup = -1
        currentGroupBits = 0
        currentVal = 0
    }

    /** Khởi tạo group tiếp theo (n bit). Trả false nếu group không tồn tại. */
    fun nextGroup(nBits: Int): Boolean {
        currentGroup++
        if (currentGroup >= header.size * 2) {
            // Header quá ngắn: tiêu thụ để buffer tiến lên, tránh lặp vô hạn
            consume(nBits)
            return false
        }
        if ((getCurrentNibble() and 8) == 0) {
            // Group không tồn tại, không đọc gì từ buffer
            return false
        }
        currentGroupBits = nBits
        currentVal = consume(nBits)
        return (getCurrentNibble() and 8) != 0
    }

    private fun consume(nBits: Int): Int = when (nBits) {
        8 -> buf.get().toInt() and 0xFF
        16 -> buf.short.toInt() and 0xFFFF
        32 -> buf.int
        else -> throw IllegalArgumentException("Không hỗ trợ group $nBits bit")
    }

    private fun getCurrentNibble(): Int {
        val headerByte = currentGroup / 2
        return if (currentGroup % 2 == 0) {
            (header[headerByte].toInt() and 0xF0) shr 4
        } else {
            header[headerByte].toInt() and 0x0F
        }
    }

    fun hasFirst(): Boolean = isValid(0)
    fun hasSecond(): Boolean = isValid(1)
    fun hasThird(): Boolean = isValid(2)

    fun isValid(idx: Int): Boolean {
        require(idx in 0..2) { "idx không hợp lệ: $idx" }
        return (getCurrentNibble() and (1 shl (2 - idx))) != 0
    }

    fun get(idx: Int, nBits: Int): Int {
        val shift = currentGroupBits - idx - nBits
        return (currentVal and (((1 shl nBits) - 1) shl shift)) ushr shift
    }
}
