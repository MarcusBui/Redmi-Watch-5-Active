package vn.bui.watch5active.service

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.ContactsContract
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat

/**
 * Nghe trạng thái cuộc gọi của điện thoại để hiện lên đồng hồ.
 *
 * Luồng: hệ thống phát broadcast android.intent.action.PHONE_STATE khi có
 * cuộc gọi đến / nghe máy / kết thúc. WatchService đăng ký receiver này
 * động (chỉ khi service chạy) và tự xử lý từng trạng thái.
 *
 * Cần quyền READ_PHONE_STATE (để nhận broadcast) + READ_CALL_LOG (để đọc
 * số gọi đến trong EXTRA_INCOMING_NUMBER). Tra tên người gọi cần thêm
 * READ_CONTACTS. Không cần SEND_SMS (bản này chưa hỗ trợ trả lời nhanh).
 */
class CallHandler(
    private val onPhoneState: (state: String, number: String?) -> Unit
) : BroadcastReceiver() {

    override fun onReceive(context: Context?, intent: Intent?) {
        if (intent?.action != TelephonyManager.ACTION_PHONE_STATE_CHANGED) return
        val state = intent.getStringExtra(TelephonyManager.EXTRA_STATE) ?: return
        val number = intent.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER)
        onPhoneState(state, number)
    }

    companion object {
        /** Đủ quyền để biết cuộc gọi đến + số gọi đến hay chưa. */
        fun hasCallPermission(context: Context): Boolean {
            val phoneState = ContextCompat.checkSelfPermission(
                context, Manifest.permission.READ_PHONE_STATE
            ) == PackageManager.PERMISSION_GRANTED
            val callLog = ContextCompat.checkSelfPermission(
                context, Manifest.permission.READ_CALL_LOG
            ) == PackageManager.PERMISSION_GRANTED
            return phoneState && callLog
        }

        /** Tra tên người gọi trong danh bạ theo số điện thoại, trả null nếu không có. */
        fun lookupCallerName(context: Context, number: String): String? {
            if (ContextCompat.checkSelfPermission(
                    context, Manifest.permission.READ_CONTACTS
                ) != PackageManager.PERMISSION_GRANTED
            ) return null
            return try {
                val uri = Uri.withAppendedPath(
                    ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
                    Uri.encode(number)
                )
                context.contentResolver.query(
                    uri,
                    arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME),
                    null, null, null
                )?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                }
            } catch (_: Exception) {
                null
            }
        }
    }
}
