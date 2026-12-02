package vn.bui.watch5active.service

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.drawable.Drawable
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Chuyển ảnh icon app sang định dạng pixel mà đồng hồ yêu cầu — port của
 * XiaomiBitmapUtils.java (Gadgetbridge, AGPL-3.0).
 *
 * Đồng hồ gửi kèm pixelFormat + size trong NotificationIconRequest
 * (Command type 7 subtype 15); byte[] trả về được tải lên đồng hồ qua
 * DataUpload (type 22) trong XiaomiDataUpload.kt.
 */
object XiaomiBitmapUtils {

    const val PIXEL_FORMAT_RGB_565_LE = 0
    const val PIXEL_FORMAT_RGB_565_BE = 1
    const val PIXEL_FORMAT_XRGB_8888_LE = 2
    const val PIXEL_FORMAT_ARGB_8888_LE = 3
    const val PIXEL_FORMAT_ARGB_8565_LE = 7
    const val PIXEL_FORMAT_ABGR_8565_LE = 8

    fun getPixelFormatString(pixelFormat: Int): String = when (pixelFormat) {
        PIXEL_FORMAT_RGB_565_LE -> "RGB_565_LE"
        PIXEL_FORMAT_RGB_565_BE -> "RGB_565_BE"
        PIXEL_FORMAT_XRGB_8888_LE -> "XRGB_8888_LE"
        PIXEL_FORMAT_ARGB_8888_LE -> "ARGB_8888_LE"
        PIXEL_FORMAT_ARGB_8565_LE -> "ARGB_8565_LE"
        PIXEL_FORMAT_ABGR_8565_LE -> "ABGR_8565_LE"
        else -> "UNKNOWN"
    }

    private fun fit(drawable: Drawable, width: Int, height: Int): Bitmap {
        val originalBounds = drawable.copyBounds()
        val result = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(result)
        drawable.setBounds(0, 0, width, height)
        drawable.draw(canvas)
        drawable.setBounds(originalBounds)
        return result
    }

    fun convertToRgb565(bitmap: Bitmap, littleEndian: Boolean): ByteArray {
        val buffer = ByteBuffer.allocate(bitmap.width * bitmap.height * 2)
        if (littleEndian) buffer.order(ByteOrder.LITTLE_ENDIAN)
        for (y in 0 until bitmap.height) {
            for (x in 0 until bitmap.width) {
                val pixel = bitmap.getPixel(x, y)
                val r = (pixel shr 19) and 0x1f
                val g = (pixel shr 10) and 0x3f
                val b = pixel and 0x1f
                buffer.putShort(((r shl 11) or (g shl 5) or b).toShort())
            }
        }
        return buffer.array()
    }

    fun convertToRgb565L(drawable: Drawable, boundsWidth: Int, boundsHeight: Int): ByteArray {
        val bitmap = fit(drawable, boundsWidth, boundsHeight)
        val rawBitmap = convertToRgb565(bitmap, true)
        bitmap.recycle()
        return rawBitmap
    }

    fun convertToRgb565B(drawable: Drawable, boundsWidth: Int, boundsHeight: Int): ByteArray {
        val bitmap = fit(drawable, boundsWidth, boundsHeight)
        // Y hệt Gadgetbridge (có vẻ là bug gốc: bản BE cũng dùng littleEndian=true).
        // Giữ nguyên để khớp với những gì đồng hồ đã quen nhận từ Gadgetbridge.
        val rawBitmap = convertToRgb565(bitmap, true)
        bitmap.recycle()
        return rawBitmap
    }

    fun convertToArgb8565(bitmap: Bitmap, swapChannels: Boolean): ByteArray {
        val buffer = ByteBuffer.allocate(bitmap.width * bitmap.height * 3)
            .order(ByteOrder.LITTLE_ENDIAN)
        for (y in 0 until bitmap.height) {
            for (x in 0 until bitmap.width) {
                val pixel = bitmap.getPixel(x, y)
                val a = (pixel shr 24) and 0xff
                val r = (pixel shr 19) and 0x1f
                val g = (pixel shr 10) and 0x3f
                val b = (pixel shr 3) and 0x1f
                // emulate int24
                buffer.putShort((((if (swapChannels) b else r) shl 11) or (g shl 5) or (if (swapChannels) r else b)).toShort())
                buffer.put(a.toByte())
            }
        }
        return buffer.array()
    }

    fun convertToArgb8565(drawable: Drawable, boundsWidth: Int, boundsHeight: Int): ByteArray {
        val bitmap = fit(drawable, boundsWidth, boundsHeight)
        val rawBitmap = convertToArgb8565(bitmap, false)
        bitmap.recycle()
        return rawBitmap
    }

    fun convertToAbgr8565(drawable: Drawable, boundsWidth: Int, boundsHeight: Int): ByteArray {
        val bitmap = fit(drawable, boundsWidth, boundsHeight)
        val rawBitmap = convertToArgb8565(bitmap, true)
        bitmap.recycle()
        return rawBitmap
    }

    fun convertToArgb8888(bitmap: Bitmap): ByteArray {
        val buffer = ByteBuffer.allocate(bitmap.width * bitmap.height * 4)
            .order(ByteOrder.LITTLE_ENDIAN)
        for (y in 0 until bitmap.height) {
            for (x in 0 until bitmap.width) {
                buffer.putInt(bitmap.getPixel(x, y))
            }
        }
        return buffer.array()
    }

    fun convertToArgb8888(drawable: Drawable, boundsWidth: Int, boundsHeight: Int): ByteArray {
        val bitmap = fit(drawable, boundsWidth, boundsHeight)
        val rawBitmap = convertToArgb8888(bitmap)
        bitmap.recycle()
        return rawBitmap
    }

    /** Trả null nếu pixelFormat lạ. */
    fun convertToPixelFormat(
        pixelFormat: Int,
        drawable: Drawable,
        boundsWidth: Int,
        boundsHeight: Int
    ): ByteArray? = when (pixelFormat) {
        PIXEL_FORMAT_RGB_565_LE -> convertToRgb565L(drawable, boundsWidth, boundsHeight)
        PIXEL_FORMAT_RGB_565_BE -> convertToRgb565B(drawable, boundsWidth, boundsHeight)
        PIXEL_FORMAT_XRGB_8888_LE,
        PIXEL_FORMAT_ARGB_8888_LE -> convertToArgb8888(drawable, boundsWidth, boundsHeight)
        PIXEL_FORMAT_ARGB_8565_LE -> convertToArgb8565(drawable, boundsWidth, boundsHeight)
        PIXEL_FORMAT_ABGR_8565_LE -> convertToAbgr8565(drawable, boundsWidth, boundsHeight)
        else -> null
    }
}
