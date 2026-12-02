package vn.bui.watch5active.activity

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Date

/**
 * ID của 1 file hoạt động trên đồng hồ — port của XiaomiActivityFileId.java
 * (Gadgetbridge, AGPL-3.0).
 *
 * 7 byte little-endian:
 *   [0..4)  timestamp (giây từ epoch)
 *   [4]     timezone (khối 15 phút)
 *   [5]     version
 *   [6]     flags: bit 7 = type (0 activity, 1 sports),
 *           bit 2..6 = subtype, bit 0..1 = detailType
 *           (0 = details, 1 = summary, 2 = gps track)
 */
data class XiaomiActivityFileId(
    val timestamp: Date,
    val timezone: Int,
    val type: Int,
    val subtype: Int,
    val detailType: Int,
    val version: Int
) {
    enum class Type(val code: Int) {
        UNKNOWN(-1), ACTIVITY(0), SPORTS(1);

        companion object {
            fun fromCode(code: Int): Type = values().firstOrNull { it.code == code } ?: UNKNOWN
        }
    }

    enum class Subtype(val type: Type, val code: Int) {
        UNKNOWN(Type.UNKNOWN, -1),
        ACTIVITY_DAILY(Type.ACTIVITY, 0x00),
        ACTIVITY_SLEEP_STAGES(Type.ACTIVITY, 0x03),
        ACTIVITY_MANUAL_SAMPLES(Type.ACTIVITY, 0x06),
        ACTIVITY_SLEEP(Type.ACTIVITY, 0x08),
        SPORTS_OUTDOOR_RUNNING(Type.SPORTS, 0x01),
        SPORTS_OUTDOOR_WALKING_V1(Type.SPORTS, 0x02),
        SPORTS_TREADMILL(Type.SPORTS, 0x03),
        SPORTS_OUTDOOR_CYCLING_V2(Type.SPORTS, 0x06),
        SPORTS_INDOOR_CYCLING(Type.SPORTS, 0x07),
        SPORTS_FREESTYLE(Type.SPORTS, 0x08),
        SPORTS_POOL_SWIMMING(Type.SPORTS, 0x09),
        SPORTS_HIIT(Type.SPORTS, 0x10),
        SPORTS_ELLIPTICAL(Type.SPORTS, 0x0B),
        SPORTS_ROWING(Type.SPORTS, 0x0D),
        SPORTS_JUMP_ROPING(Type.SPORTS, 0x0E),
        SPORTS_OUTDOOR_WALKING_V2(Type.SPORTS, 0x16),
        SPORTS_OUTDOOR_CYCLING(Type.SPORTS, 0x17);

        companion object {
            fun fromCode(type: Type, code: Int): Subtype =
                values().firstOrNull { it.type == type && it.code == code } ?: UNKNOWN
        }
    }

    enum class DetailType(val code: Int) {
        UNKNOWN(-1), DETAILS(0), SUMMARY(0x01), GPS_TRACK(0x02);

        companion object {
            fun fromCode(code: Int): DetailType =
                values().firstOrNull { it.code == code } ?: UNKNOWN
        }
    }

    val typeEnum: Type get() = Type.fromCode(type)
    val subtypeEnum: Subtype get() = Subtype.fromCode(typeEnum, subtype)
    val detailTypeEnum: DetailType get() = DetailType.fromCode(detailType)

    fun toBytes(): ByteArray {
        val buf = ByteBuffer.allocate(7).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt((timestamp.time / 1000).toInt())
        buf.put(timezone.toByte())
        buf.put(version.toByte())
        buf.put((type shl 7 or (subtype shl 2) or detailType).toByte())
        return buf.array()
    }

    override fun toString(): String =
        "file{ts=$timestamp, type=$typeEnum(0x${type.toString(16)}), " +
            "subtype=$subtypeEnum(0x${subtype.toString(16)}), " +
            "detail=$detailTypeEnum(0x${detailType.toString(16)}), v$version}"

    companion object {
        fun from(bytes: ByteArray): XiaomiActivityFileId {
            require(bytes.size == 7) { "FileId phải đúng 7 byte, nhận ${bytes.size}" }
            return from(ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN))
        }

        fun from(buf: ByteBuffer): XiaomiActivityFileId {
            val ts = buf.int
            val tz = buf.get().toInt()
            val version = buf.get().toInt()
            val flags = buf.get().toInt() and 0xFF
            val type = (flags shr 7) and 1
            val subtype = (flags and 127) shr 2
            val detailType = flags and 3
            return XiaomiActivityFileId(Date(ts * 1000L), tz, type, subtype, detailType, version)
        }
    }
}
