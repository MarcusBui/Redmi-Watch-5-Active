package vn.bui.watch5active.service

import android.app.PendingIntent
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
 * để không gửi sai định dạng lên đồng hồ. Kèm theo mỗi thông báo là
 * contentIntent gốc (để đồng hồ bấm "Mở trên điện thoại" thì mở đúng
 * thông báo đó, không phải chỉ mở app chung chung).
 *
 * Cần bật "Quyền đọc thông báo" cho app trong Cài đặt Android
 * (Settings > Ứng dụng > Watch 5 Active > Thông báo > cho phép đọc thông báo),
 * nếu không hệ thống sẽ không gọi listener này.
 */
class WatchNotificationListener : NotificationListenerService() {

    companion object {
        @Volatile
        private var instance: WatchNotificationListener? = null

        /**
         * Lấy contentIntent gốc của thông báo đang hoạt động (để mở đúng
         * thông báo đó). Trả null nếu không tìm thấy hoặc intent đã hết hạn.
         */
        fun getLiveContentIntent(pkg: String, id: Int): PendingIntent? {
            val listener = instance ?: return null
            val sbns = try {
                listener.activeNotifications
            } catch (_: Exception) {
                return null
            } ?: return null
            val sbn = sbns.firstOrNull { it.packageName == pkg && it.id == id } ?: return null
            return sbn.notification?.contentIntent
        }

        /**
         * Mở thông báo đang hoạt động theo đúng cách Gadgetbridge làm
         * (NotificationListener.ACTION_OPEN): tìm StatusBarNotification khớp
         * package + id trong danh sách đang hoạt động rồi gọi
         * contentIntent.send(). Cách này không cần lưu trữ gì trước nên vẫn
         * chạy được dù WatchService đã khởi động lại. Trả false nếu không
         * tìm thấy thông báo hoặc intent đã hết hạn.
         */
        fun openLiveNotification(pkg: String, id: Int): Boolean {
            val pi = getLiveContentIntent(pkg, id) ?: return false
            return try {
                pi.send()
                true
            } catch (_: PendingIntent.CanceledException) {
                false
            } catch (_: Exception) {
                false
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onDestroy() {
        if (instance == this) instance = null
        super.onDestroy()
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
    }

    override fun onListenerDisconnected() {
        if (instance == this) instance = null
        super.onListenerDisconnected()
    }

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
            // contentIntent gốc của thông báo (Parcelable) — để khi đồng hồ
            // bấm "Mở trên điện thoại" thì mở đúng thông báo đó.
            .putExtra("contentIntent", sbn.notification.contentIntent)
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
