package vn.bui.watch5active.activity

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Date
import java.util.zip.CRC32

/**
 * Nhận + parse file hoạt động từ kênh Activity (SPPv2 channel 5).
 *
 * Luồng (theo Gadgetbridge XiaomiActivityFileFetcher.java + XiaomiHealthService.java):
 *   chunk = [total u16 LE][num u16 LE][payload...] — gom đủ total chunk thì
 *   được 1 file: [0..7) fileId, [7] padding 0, [...] dữ liệu, 4 byte cuối
 *   là CRC32 (LE) của toàn bộ phần trước.
 *
 * Đã parse được:
 *   - Daily Summary v5 (DailySummaryParser.java): bước, calo, nhịp tim
 *     (nghỉ/TB/cao/thấp), stress, SpO2.
 *   - Daily Details v1-4 (DailyDetailsParser.java): từng phút — bước + nhịp
 *     tim (+ SpO2/stress từ v3), cộng dồn thành tổng ngày.
 * Chưa parse: file giấc ngủ, manual samples, workout/sports — chỉ ghi log
 * đã nhận file (để lần sau bổ sung parser theo đúng file đó).
 */
sealed class ActivityResult {
    abstract val fileId: XiaomiActivityFileId

    /** Tóm tắt 1 ngày (file summary). */
    data class DailySummary(
        override val fileId: XiaomiActivityFileId,
        val date: Date,
        val steps: Int,
        val calories: Int,
        val hrResting: Int,
        val hrAvg: Int,
        val hrMax: Int,
        val hrMin: Int,
        val spo2Avg: Int,
        val stressAvg: Int
    ) : ActivityResult()

    /** Chi tiết từng phút của 1 ngày (file details). */
    data class DailyDetails(
        override val fileId: XiaomiActivityFileId,
        val date: Date,
        val minutes: Int,
        val totalSteps: Int,
        val avgHr: Int?,
        val maxHr: Int?
    ) : ActivityResult()

    /** File đã nhận nhưng chưa có parser. */
    data class Unsupported(
        override val fileId: XiaomiActivityFileId,
        val size: Int
    ) : ActivityResult()
}

class XiaomiActivityFetcher(
    private val onLog: (String) -> Unit,
    private val onResult: (ActivityResult) -> Unit
) {
    private val buffer = ByteArrayOutputStream()

    /** 1 chunk từ kênh Activity (đã giải mã nếu opcode = ENCRYPTED). */
    fun addChunk(chunk: ByteArray) {
        if (chunk.size < 4) {
            onLog("Chunk hoạt động quá ngắn (${chunk.size} byte), bỏ qua")
            return
        }
        val header = ByteBuffer.wrap(chunk).order(ByteOrder.LITTLE_ENDIAN)
        val total = header.short.toInt() and 0xFFFF
        val num = header.short.toInt() and 0xFFFF
        if (total <= 0 || num <= 0 || num > total) {
            onLog("Chunk hoạt động sai số thứ tự: $num/$total, bỏ qua")
            return
        }
        if (num == 1) buffer.reset()
        buffer.write(chunk, 4, chunk.size - 4)
        if (num != total) return

        val data = buffer.toByteArray()
        buffer.reset()
        handleCompleteFile(data)
    }

    private fun handleCompleteFile(data: ByteArray) {
        if (data.size < 13) {
            onLog("File hoạt động quá ngắn (${data.size} byte), bỏ qua")
            return
        }
        val crc = CRC32().also { it.update(data, 0, data.size - 4) }
        val expected = ByteBuffer.wrap(data, data.size - 4, 4)
            .order(ByteOrder.LITTLE_ENDIAN).int
        if (crc.value.toInt() != expected) {
            onLog("CRC file hoạt động sai, bỏ qua file ${data.size} byte")
            return
        }
        val fileId = XiaomiActivityFileId.from(data.copyOfRange(0, 7))
        if (data[7] != 0.toByte()) {
            onLog("Cảnh báo: byte 7 của file hoạt động = ${data[7]} (mong đợi 0)")
        }
        onLog("Nhận file hoạt động: $fileId (${data.size} byte)")
        val result = try {
            parse(fileId, data)
        } catch (e: Exception) {
            onLog("Lỗi parse file hoạt động: ${e.javaClass.simpleName}: ${e.message}")
            null
        }
        if (result != null) onResult(result)
    }

    private fun parse(fileId: XiaomiActivityFileId, data: ByteArray): ActivityResult {
        if (fileId.typeEnum == XiaomiActivityFileId.Type.ACTIVITY &&
            fileId.subtypeEnum == XiaomiActivityFileId.Subtype.ACTIVITY_DAILY
        ) {
            when (fileId.detailTypeEnum) {
                XiaomiActivityFileId.DetailType.SUMMARY -> return parseDailySummary(fileId, data)
                XiaomiActivityFileId.DetailType.DETAILS -> return parseDailyDetails(fileId, data)
                else -> Unit
            }
        }
        return ActivityResult.Unsupported(fileId, data.size)
    }

    /** Port DailySummaryParser.java — chỉ hỗ trợ version 5. */
    private fun parseDailySummary(
        fileId: XiaomiActivityFileId,
        data: ByteArray
    ): ActivityResult {
        if (fileId.version != 5) {
            onLog("Chưa hỗ trợ daily summary v${fileId.version} — chỉ ghi nhận file")
            return ActivityResult.Unsupported(fileId, data.size)
        }
        val buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        buf.position(7)
        val padding = buf.get()
        if (padding != 0.toByte()) onLog("Cảnh báo: padding sau fileId = $padding (mong đợi 0)")
        val header = ByteArray(4).also { buf.get(it) } // header, chỉ để log khi cần

        val steps = buf.int
        repeat(3) { buf.get() } // unk1..3 (0)
        val hrResting = buf.get().toInt() and 0xFF
        val hrMax = buf.get().toInt() and 0xFF
        buf.int // hrMaxTs
        val hrMin = buf.get().toInt() and 0xFF
        buf.int // hrMinTs
        val hrAvg = buf.get().toInt() and 0xFF
        val stressAvg = buf.get().toInt() and 0xFF
        buf.get() // stressMax
        buf.get() // stressMin
        val standingArr = ByteArray(3).also { buf.get(it) } // bitmask đứng theo giờ, chưa dùng
        val calories = buf.short.toInt()
        repeat(3) { buf.get() } // unk7..9 (0)
        buf.get() // spo2Max
        buf.int // spo2MaxTs
        buf.get() // spo2Min
        buf.int // spo2MinTs
        val spo2Avg = buf.get().toInt() and 0xFF
        buf.short // trainingLoadDay
        buf.short // trainingLoadWeek
        buf.get() // trainingLoadLevel
        buf.get() // vitalityIncreaseLight
        buf.get() // vitalityIncreaseModerate
        buf.get() // vitalityIncreaseHigh
        buf.short // vitalityCurrent

        return ActivityResult.DailySummary(
            fileId = fileId,
            date = fileId.timestamp,
            steps = steps,
            calories = calories,
            hrResting = hrResting,
            hrAvg = hrAvg,
            hrMax = hrMax,
            hrMin = hrMin,
            spo2Avg = spo2Avg,
            stressAvg = stressAvg
        )
    }

    /** Port DailyDetailsParser.java — version 1-4, từng phút 1 sample. */
    private fun parseDailyDetails(
        fileId: XiaomiActivityFileId,
        data: ByteArray
    ): ActivityResult {
        val headerSize = when (fileId.version) {
            1, 2 -> 4
            3 -> 5
            4 -> 6
            else -> {
                onLog("Chưa hỗ trợ daily details v${fileId.version} — chỉ ghi nhận file")
                return ActivityResult.Unsupported(fileId, data.size)
            }
        }
        val buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        buf.limit(buf.limit() - 4) // bỏ CRC cuối
        buf.position(7)
        val padding = buf.get()
        if (padding != 0.toByte()) onLog("Cảnh báo: padding sau fileId = $padding (mong đợi 0)")
        val header = ByteArray(headerSize).also { buf.get(it) }

        val parser = XiaomiComplexActivityParser(header, buf)
        var minutes = 0
        var totalSteps = 0
        var hrSum = 0
        var hrCount = 0
        var maxHr = 0
        while (buf.position() < buf.limit()) {
            val posBefore = buf.position()
            parser.reset()

            var includeExtraEntry = 0
            var steps = 0
            var hr: Int? = null
            if (parser.nextGroup(16)) {
                if (parser.hasSecond()) includeExtraEntry = parser.get(1, 1)
                if (parser.hasThird()) steps = parser.get(2, 14)
            }
            if (parser.nextGroup(8)) { /* calories */ }
            if (parser.nextGroup(8)) { /* chưa rõ */ }
            if (parser.nextGroup(16)) { /* distance */ }
            if (parser.nextGroup(8)) {
                if (parser.hasFirst()) hr = parser.get(0, 8) // nhịp tim, 8 bit
            }
            if (parser.nextGroup(8)) { /* energy */ }
            if (parser.nextGroup(16)) { /* chưa rõ */ }
            if (fileId.version >= 3) {
                if (parser.nextGroup(8)) { /* spo2 */ }
                if (parser.nextGroup(8)) {
                    if (parser.hasFirst()) {
                        val stress = parser.get(0, 8)
                        if (stress == 255) { /* không có số liệu */ }
                    }
                }
            }
            if (includeExtraEntry == 1) parser.nextGroup(8)
            if (fileId.version >= 4) {
                parser.nextGroup(16) // light value
                parser.nextGroup(16) // body momentum
            }

            totalSteps += steps
            if (hr != null && hr > 0) {
                hrSum += hr
                hrCount++
                if (hr > maxHr) maxHr = hr
            }
            minutes++
            if (buf.position() == posBefore) {
                // File lỗi: không đọc được byte nào — dừng để khỏi lặp vô hạn
                onLog("File details dừng ở phút $minutes (dữ liệu còn lại không đọc được)")
                break
            }
        }
        return ActivityResult.DailyDetails(
            fileId = fileId,
            date = fileId.timestamp,
            minutes = minutes,
            totalSteps = totalSteps,
            avgHr = if (hrCount > 0) hrSum / hrCount else null,
            maxHr = if (hrCount > 0) maxHr else null
        )
    }
}
