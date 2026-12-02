package vn.bui.watch5active.service

import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

/**
 * Chuyển thông báo điện thoại -> đồng hồ.
 *
 * TODO (bước tiếp theo): map StatusBarNotification thành XiaomiProto.Notification
 * (Command type 7 — xem XiaomiNotificationService trong Gadgetbridge để lấy
 * đúng subtype/field cho từng loại app, icon, dismiss...). File này hiện chỉ
 * ghi log để chứng minh listener đã nhận được thông báo, tránh gửi sai định
 * dạng protobuf lên đồng hồ.
 */
class WatchNotificationListener : NotificationListenerService() {
    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val pkg = sbn?.packageName ?: return
        if (pkg == packageName) return
        WatchService.log("Thông báo từ $pkg: ${sbn.notification.extras.getString("android.title")}")
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        // TODO: gửi lệnh dismiss tương ứng sang đồng hồ (Notification type 7)
    }
}
