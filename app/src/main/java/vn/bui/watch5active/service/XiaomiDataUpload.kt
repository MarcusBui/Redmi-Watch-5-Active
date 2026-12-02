package vn.bui.watch5active.service

import com.google.protobuf.ByteString
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.zip.CRC32
import nodomain.freeyourgadget.gadgetbridge.proto.xiaomi.XiaomiProto

/**
 * Tải dữ liệu lên đồng hồ qua Command type 22 — port của
 * XiaomiDataUploadService.java (Gadgetbridge, AGPL-3.0).
 *
 * Luồng (dùng cho icon thông báo, type 50):
 *   1. Điện thoại gửi Command type 22 subtype 0, bọc DataUploadRequest
 *      {type, md5sum, size}.
 *   2. Đồng hồ trả Command type 22 subtype 0, bọc DataUploadAck
 *      {unknown2, resumePosition, chunkSize?} — chunkSize mặc định 2048.
 *   3. Điện thoại gửi payload lên kênh Data (SPPv2 channel 2, plaintext):
 *      [0x00, type, md5(16), size u32 LE, bytes..., crc32 LE của phần trước],
 *      cắt thành từng phần [totalParts u16 LE][currentPart u16 LE][slice],
 *      mỗi phần tối đa chunkSize - 4 byte.
 *   4. Gửi xong phần cuối là xong — đồng hồ tự dùng dữ liệu (hiện icon).
 *
 * Chỉ cho 1 upload chạy tại 1 thời điểm (như Gadgetbridge). Upload kẹt quá
 * 60 giây không thấy ack thì tự hủy để lần sau thử lại được.
 */
class XiaomiDataUpload(
    private val sendCommand: (XiaomiProto.Command) -> Unit,
    private val sendChunk: (ByteArray) -> Unit,
    private val onLog: (String) -> Unit
) {

    companion object {
        const val COMMAND_TYPE = 22
        const val CMD_UPLOAD_START = 0
        const val TYPE_NOTIFICATION_ICON = 50

        private const val DEFAULT_CHUNK_SIZE = 2048
        private const val STUCK_TIMEOUT_MS = 60_000L
    }

    private var currentType: Int = 0
    private var currentBytes: ByteArray? = null
    private var uploadStartedAtMs: Long = 0

    /** Đồng hồ trả ack bắt đầu upload (type 22 subtype 0). */
    fun handleCommand(cmd: XiaomiProto.Command) {
        if (cmd.subtype != CMD_UPLOAD_START) {
            onLog("Lệnh tải dữ liệu subtype=${cmd.subtype} — chưa xử lý")
            return
        }
        val ack = cmd.dataUpload.dataUploadAck
        if (ack.unknown2 != 0 || ack.resumePosition != 0) {
            onLog("Đồng hồ từ chối tải dữ liệu (unknown2=${ack.unknown2}, resume=${ack.resumePosition})")
            finishUpload(false)
            return
        }
        val bytes = currentBytes
        if (bytes == null) {
            onLog("Đồng hồ trả ack tải dữ liệu nhưng không có upload nào đang chạy")
            return
        }
        val chunkSize = if (ack.hasChunkSize()) ack.chunkSize else DEFAULT_CHUNK_SIZE
        onLog("Đồng hồ đồng ý nhận dữ liệu — mỗi phần $chunkSize byte")
        doUpload(currentType, bytes, chunkSize)
    }

    /** Bắt đầu xin tải 1 blob lên đồng hồ (vd icon đã chuyển pixel format). */
    fun requestUpload(type: Int, bytes: ByteArray) {
        val pending = currentBytes
        if (pending != null) {
            if (System.currentTimeMillis() - uploadStartedAtMs > STUCK_TIMEOUT_MS) {
                onLog("Upload cũ kẹt quá 60 giây — hủy để thử lại")
                finishUpload(false)
            } else {
                onLog("Đang tải dữ liệu khác rồi — bỏ qua yêu cầu tải type $type")
                return
            }
        }
        currentType = type
        currentBytes = bytes
        uploadStartedAtMs = System.currentTimeMillis()
        val md5 = md5(bytes) ?: run {
            onLog("Tính MD5 cho dữ liệu tải lên lỗi")
            finishUpload(false)
            return
        }
        onLog("Xin tải $type lên đồng hồ (${bytes.size} byte)…")
        sendCommand(
            XiaomiProto.Command.newBuilder()
                .setType(COMMAND_TYPE)
                .setSubtype(CMD_UPLOAD_START)
                .setDataUpload(
                    XiaomiProto.DataUpload.newBuilder().setDataUploadRequest(
                        XiaomiProto.DataUploadRequest.newBuilder()
                            .setType(type)
                            .setMd5Sum(ByteString.copyFrom(md5))
                            .setSize(bytes.size)
                    )
                )
                .build()
        )
    }

    private fun doUpload(type: Int, bytes: ByteArray, chunkSize: Int) {
        val md5 = md5(bytes) ?: run {
            onLog("Tính MD5 cho dữ liệu tải lên lỗi")
            finishUpload(false)
            return
        }
        // type + md5 + size + bytes + crc32 — y hệt Gadgetbridge
        val buf1 = ByteBuffer.allocate(2 + 16 + 4 + bytes.size).order(ByteOrder.LITTLE_ENDIAN)
        buf1.put(0)
        buf1.put(type.toByte())
        buf1.put(md5)
        buf1.putInt(bytes.size)
        buf1.put(bytes)
        val payload = ByteBuffer.allocate(buf1.capacity() + 4).order(ByteOrder.LITTLE_ENDIAN)
        payload.put(buf1.array())
        payload.putInt(CRC32().also { it.update(buf1.array()) }.value.toInt())
        val payloadBytes = payload.array()

        val partSize = chunkSize - 4 // 2 + 2 ở đầu mỗi phần: total + current
        val totalParts = (payloadBytes.size + partSize - 1) / partSize
        onLog("Đang tải dữ liệu lên đồng hồ: ${payloadBytes.size} byte, $totalParts phần…")
        for (i in 0 until totalParts) {
            val currentPart = i + 1
            val startIndex = i * partSize
            val endIndex = minOf(currentPart * partSize, payloadBytes.size)
            val chunk = ByteArray(4 + endIndex - startIndex)
            writeUint16(chunk, 0, totalParts)
            writeUint16(chunk, 2, currentPart)
            payloadBytes.copyInto(chunk, 4, startIndex, endIndex)
            sendChunk(chunk)
        }
        onLog("Đã tải xong dữ liệu lên đồng hồ ($totalParts phần)")
        finishUpload(true)
    }

    private fun finishUpload(success: Boolean) {
        currentType = 0
        currentBytes = null
        onLog(if (success) "Tải dữ liệu lên đồng hồ thành công" else "Tải dữ liệu lên đồng hồ thất bại")
    }

    private fun writeUint16(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = (value and 0xFF).toByte()
        buf[offset + 1] = ((value shr 8) and 0xFF).toByte()
    }

    private fun md5(bytes: ByteArray): ByteArray? = try {
        MessageDigest.getInstance("MD5").digest(bytes)
    } catch (_: Exception) {
        null
    }
}
