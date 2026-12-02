package vn.bui.watch5active.service

import android.content.Context
import android.content.pm.LauncherApps
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.os.Process
import java.util.ArrayDeque
import nodomain.freeyourgadget.gadgetbridge.proto.xiaomi.XiaomiProto

/**
 * Icon thông báo trên đồng hồ — theo XiaomiNotificationService.java
 * (Gadgetbridge, AGPL-3.0).
 *
 * Luồng đầy đủ:
 *   1. Đồng hồ hỏi (type 7 subtype 16, NotificationIconPackage{package}):
 *      chỉ trả lời "có icon" (subtype 15, NotificationIconReply) khi thật sự
 *      lấy được icon của app đó. Trước đây app trả lời "có" cho mọi package
 *      nhưng không bao giờ tải bitmap lên, nên đồng hồ hiện icon lúc có lúc
 *      không (chỉ những app nào đồng hồ còn giữ icon cũ từ thời Mi Fitness
 *      thì hiện, còn lại icon mặc định).
 *   2. Đồng hồ xin bitmap (type 7 subtype 15, NotificationIconRequest
 *      {status, pixelFormat, size}): lấy icon launcher của app, chuyển sang
 *      pixel format đồng hồ yêu cầu (XiaomiBitmapUtils) rồi tải lên qua
 *      DataUpload type 22 (XiaomiDataUpload).
 *
 * Tên package đồng hồ gửi có thể bị cắt ngắn — khớp bằng tiền tố với danh
 * sách 32 package gửi thông báo gần nhất, y hệt Gadgetbridge (mPackages).
 * Bitmap đã chuyển đổi được cache theo "package|format|size" để khỏi chuyển
 * lại nhiều lần; lần nào đồng hồ hỏi thì vẫn tải lên lại, vì đồng hồ hỏi
 * nghĩa là nó đang thiếu icon đó.
 */
class NotificationIconHandler(
    private val context: Context,
    private val sendCommand: (XiaomiProto.Command) -> Unit,
    private val uploader: XiaomiDataUpload,
    private val onLog: (String) -> Unit
) {

    companion object {
        const val COMMAND_TYPE = 7
        const val CMD_NOTIFICATION_ICON_REQUEST = 15
        const val CMD_NOTIFICATION_ICON_QUERY = 16
        private const val MAX_RECENT_PACKAGES = 32
        private const val MAX_CONVERTED_CACHE = 32
    }

    /** Package đầy đủ của lần hỏi icon gần nhất (để xử lý lệnh xin bitmap sau đó). */
    private var iconPackageName: String? = null

    /** Các package vừa gửi thông báo (để khớp tên bị cắt ngắn). */
    private val recentPackages = ArrayDeque<String>()

    /** Bitmap đã chuyển đổi, key "package|pixelFormat|size". */
    private val convertedCache = mutableMapOf<String, ByteArray>()

    fun onNotificationSent(pkg: String) {
        if (pkg.isEmpty()) return
        recentPackages.remove(pkg)
        recentPackages.addLast(pkg)
        while (recentPackages.size > MAX_RECENT_PACKAGES) recentPackages.removeFirst()
    }

    /** Đồng hồ hỏi có icon cho package nào không (subtype 16). */
    fun handleIconQuery(pkgFromWatch: String) {
        val fullPkg = resolveFullPackage(pkgFromWatch)
        if (fullPkg == null) {
            // Không trả lời gì — đồng hồ sẽ dùng icon mặc định cho app này.
            onLog("Đồng hồ hỏi icon của $pkgFromWatch — không tìm thấy app/icon, để đồng hồ dùng icon mặc định")
            return
        }
        iconPackageName = fullPkg
        onLog("Đồng hồ hỏi icon của $pkgFromWatch — có icon ($fullPkg), đã trả lời")
        sendCommand(
            XiaomiProto.Command.newBuilder()
                .setType(COMMAND_TYPE)
                .setSubtype(CMD_NOTIFICATION_ICON_REQUEST)
                .setNotification(
                    XiaomiProto.Notification.newBuilder()
                        .setNotificationIconReply(
                            XiaomiProto.NotificationIconPackage.newBuilder()
                                .setPackage(pkgFromWatch)
                        )
                )
                .build()
        )
    }

    /** Đồng hồ xin bitmap icon (subtype 15). */
    fun handleIconRequest(request: XiaomiProto.NotificationIconRequest) {
        val pkg = iconPackageName
        if (pkg == null) {
            onLog("Đồng hồ xin ảnh icon nhưng chưa hỏi package nào trước đó")
            return
        }
        val status = request.status
        val pixelFormat = request.pixelFormat
        val size = request.size
        onLog(
            "Đồng hồ xin ảnh icon $pkg: cỡ ${size}x$size, " +
                "định dạng ${XiaomiBitmapUtils.getPixelFormatString(pixelFormat)}, status=$status"
        )
        if (status != 0) {
            onLog("Đồng hồ báo không nhận icon được (status=$status)")
            return
        }
        if (size <= 0 || size > 512) {
            onLog("Cỡ icon lạ ($size) — bỏ qua")
            return
        }
        val cacheKey = "$pkg|$pixelFormat|$size"
        val bitmap = convertedCache[cacheKey] ?: run {
            val icon = getAppIcon(pkg)
            if (icon == null) {
                onLog("Không lấy được icon của $pkg")
                return
            }
            val converted = XiaomiBitmapUtils.convertToPixelFormat(pixelFormat, icon, size, size)
            if (converted == null || converted.isEmpty()) {
                onLog("Không chuyển được icon của $pkg sang định dạng $pixelFormat")
                return
            }
            if (convertedCache.size >= MAX_CONVERTED_CACHE) convertedCache.clear()
            convertedCache[cacheKey] = converted
            converted
        }
        onLog("Đang tải icon $pkg lên đồng hồ (${bitmap.size} byte)…")
        uploader.requestUpload(XiaomiDataUpload.TYPE_NOTIFICATION_ICON, bitmap)
    }

    /**
     * Tìm package đầy đủ từ tên đồng hồ gửi (có thể bị cắt ngắn): thử lấy
     * icon trực tiếp, nếu không được thì khớp tiền tố với package gần đây.
     */
    private fun resolveFullPackage(pkgFromWatch: String): String? {
        if (pkgFromWatch.isEmpty()) return null
        if (getAppIcon(pkgFromWatch) != null) return pkgFromWatch
        for (fullPkg in recentPackages) {
            if (fullPkg.startsWith(pkgFromWatch) && getAppIcon(fullPkg) != null) {
                return fullPkg
            }
        }
        return null
    }

    /**
     * Lấy icon launcher của app — theo NotificationUtils.getAppIcon
     * (Gadgetbridge): getApplicationIcon trước, không được thì thử
     * LauncherApps (icon của activity chính).
     */
    private fun getAppIcon(pkg: String): Drawable? {
        try {
            return context.packageManager.getApplicationIcon(pkg)
        } catch (_: PackageManager.NameNotFoundException) {
            // Thử fallback giống Gadgetbridge
        }
        return try {
            val launcherApps = context.getSystemService(LauncherApps::class.java) ?: return null
            launcherApps.getActivityList(pkg, Process.myUserHandle())
                .firstOrNull()?.getIcon(0)
        } catch (_: Exception) {
            null
        }
    }
}
