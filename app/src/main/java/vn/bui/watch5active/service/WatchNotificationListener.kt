package vn.bui.watch5active.service

import android.content.Intent
import android.os.Build
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

/**
 * Chuyển thông báo điện thoại -> đồng hồ (XiaomiNotificationService.java
 * trong Gadgetbridge: Command type 7 subtype 0, bọc Notification3).
 *
 * Listener chỉ chuyển tiếp qua Intent tới WatchService — việc build protobuf
 * và kiểm tra "đã xác thực chưa" nằm ở WatchService.sendNotificationToWatch,
 * để không gửi sai định dạng lên đồng hồ.
 *
 * Cần bật "Quyền đọc thông báo" cho app trong Cài đặt Android
 * (Settings > Ứng dụng > Watch 5 Active > Thông báo > cho phép đọc thông báo),
 * nếu không hệ thống sẽ không gọi listener này.
 */
class WatchNotificationListener : NotificationListenerService() {
    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val sbn = sbn ?: return
        if (sbn.packageName == packageName) return
        if (sbn.isOngoing) return // bỏ qua thông báo thường trực (nhạc, VPN...)
        val extras = sbn.notification.extras
        val title = extras.getCharSequence("android.title")?.toString().orEmpty()
        val text = extras.getCharSequence("android.text")?.toString().orEmpty()
        if (title.isEmpty() && text.isEmpty()) return
        val appName = try {
            packageManager.getApplicationLabel(
                packageManager.getApplicationInfo(sbn.packageName, 0)
            ).toString()
        } catch (_: Exception) {
            sbn.packageName
        }
        val intent = Intent(this, WatchService::class.java)
            .setAction(WatchService.ACTION_SEND_NOTIFICATION)
            .putExtra("id", sbn.id)
            .putExtra("package", sbn.packageName)
            .putExtra("appName", appName)
            .putExtra("title", title)
            .putExtra("body", text)
            .putExtra("key", sbn.key)
            .putExtra("when", sbn.postTime)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
        WatchService.log("Thông báo từ $appName: $title")
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        val sbn = sbn ?: return
        if (sbn.packageName == packageName) return
        val intent = Intent(this, WatchService::class.java)
            .setAction(WatchService.ACTION_DELETE_NOTIFICATION)
            .putExtra("id", sbn.id)
            .putExtra("package", sbn.packageName)
            .putExtra("key", sbn.key)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }
}
