package vn.bui.watch5active

import android.Manifest
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import vn.bui.watch5active.data.AuthKeyStore
import vn.bui.watch5active.service.BleGattScanner
import vn.bui.watch5active.service.WatchNotificationListener
import vn.bui.watch5active.service.WatchService

class MainActivity : ComponentActivity() {

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { }

    // Quét BLE + đọc GATT service (DLVP) — độc lập với kết nối Classic SPP.
    private lateinit var bleScanner: BleGattScanner

    private var notifAccessEnabled by mutableStateOf(false)
    private var fullScreenAllowed by mutableStateOf(true)

    // Auth key + thông báo lưu — để ở mức activity vì callback nhập key từ
    // file (registerForActivityResult) cần cập nhật được chúng từ ngoài Composable.
    private var authKeyState by mutableStateOf("")
    private var savedMsgState by mutableStateOf("")

    // Nhập auth key từ file (log Mi Fitness / JSON / file text có key 32 hex).
    private val keyFileLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) importAuthKeyFromFile(uri) // user hủy picker thì im lặng
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestPermissions()
        authKeyState = AuthKeyStore(this).getAuthKeyHex() ?: ""
        bleScanner = BleGattScanner(this)
        setContent { WatchScreen() }
    }

    override fun onDestroy() {
        if (::bleScanner.isInitialized) bleScanner.stop()
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        WatchService.isAppInForeground = true
        // Quyền đọc thông báo do user bật trong Cài đặt hệ thống — kiểm tra
        // lại mỗi lần quay về app để cập nhật dòng trạng thái.
        notifAccessEnabled = isNotificationAccessEnabled()
        // Android 14+: mở app từ đồng hồ lúc máy đang khóa cần quyền
        // "Thông báo toàn màn hình" (dưới 14 thì luôn được phép).
        fullScreenAllowed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            getSystemService(NotificationManager::class.java)?.canUseFullScreenIntent() ?: false
        } else {
            true
        }
    }

    override fun onPause() {
        WatchService.isAppInForeground = false
        super.onPause()
    }

    private fun isNotificationAccessEnabled(): Boolean {
        val enabled = Settings.Secure.getString(contentResolver, "enabled_notification_listeners")
            ?: return false
        val component = ComponentName(this, WatchNotificationListener::class.java)
            .flattenToString()
        return enabled.contains(component)
    }

    private fun requestPermissions() {
        val perms = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            perms += Manifest.permission.BLUETOOTH_SCAN
            perms += Manifest.permission.BLUETOOTH_CONNECT
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms += Manifest.permission.POST_NOTIFICATIONS
        }
        // Vị trí (vị trí gần đúng cũng đủ) để lấy thời tiết gửi lên đồng hồ
        perms += Manifest.permission.ACCESS_FINE_LOCATION
        perms += Manifest.permission.ACCESS_COARSE_LOCATION
        // Cuộc gọi đến hiện lên đồng hồ: trạng thái cuộc gọi + số gọi đến + tên trong danh bạ
        perms += Manifest.permission.READ_PHONE_STATE
        perms += Manifest.permission.READ_CALL_LOG
        perms += Manifest.permission.READ_CONTACTS
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            perms += Manifest.permission.ANSWER_PHONE_CALLS
        }
        val missing = perms.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) permissionLauncher.launch(missing.toTypedArray())
    }

    private fun startServiceAction(action: String) {
        val intent = Intent(this, WatchService::class.java).setAction(action)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }

    /**
     * Nhập auth key từ file user chọn (log Mi Fitness, file JSON, file text).
     * Đọc tối đa 8 MB qua Storage Access Framework nên không cần quyền đọc bộ nhớ.
     */
    private fun importAuthKeyFromFile(uri: Uri) {
        val displayName = try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        } catch (_: Exception) {
            null
        } ?: uri.lastPathSegment ?: "file"
        val text = try {
            contentResolver.openInputStream(uri)?.bufferedReader()?.use { reader ->
                val sb = StringBuilder()
                val buf = CharArray(8192)
                var total = 0
                while (total < MAX_KEY_FILE_BYTES) {
                    val n = reader.read(buf, 0, minOf(buf.size, MAX_KEY_FILE_BYTES - total))
                    if (n <= 0) break
                    sb.append(buf, 0, n)
                    total += n
                }
                sb.toString()
            }
        } catch (e: Exception) {
            savedMsgState = "Đọc file lỗi: ${e.message}"
            WatchService.log("Nhập key từ file lỗi: ${e.message}")
            return
        }
        if (text == null) {
            savedMsgState = "Đọc file lỗi: không mở được file"
            WatchService.log("Nhập key từ file lỗi: không mở được $displayName")
            return
        }
        val key = extractAuthKey(text)
        if (key == null) {
            savedMsgState = "Không tìm thấy key 32 ký tự hex trong file $displayName"
            WatchService.log("Nhập key từ file: không tìm thấy key 32 ký tự hex trong $displayName")
            return
        }
        // Lưu đúng đường EncryptedSharedPreferences mà nút "Lưu key" dùng.
        AuthKeyStore(this).saveAuthKey(key)
        authKeyState = key
        savedMsgState = "Đã nhập auth key từ file $displayName"
        WatchService.log("Đã nhập auth key từ file $displayName")
    }

    /**
     * Tìm key 32 hex trong nội dung file, theo thứ tự ưu tiên:
     * (a) JSON "encryptKey":"<32 hex>" ; (b) JSON "token":"<32 hex>" ;
     * (c) 32 hex đứng một mình trên 1 dòng.
     * KHÔNG bao giờ khớp "beaconKey" (khác key, cũng 32 hex): (a)/(b) chỉ
     * khớp đúng tên trường encryptKey/token, (c) chỉ khớp dòng chỉ có đúng
     * 32 hex nên dòng "beaconKey": "..." không lọt được.
     */
    private fun extractAuthKey(text: String): String? {
        Regex("\"encryptKey\"\\s*:\\s*\"([0-9a-fA-F]{32})\"").find(text)?.let {
            return it.groupValues[1].lowercase()
        }
        Regex("\"token\"\\s*:\\s*\"([0-9a-fA-F]{32})\"").find(text)?.let {
            return it.groupValues[1].lowercase()
        }
        Regex("(?m)^[ \\t]*([0-9a-fA-F]{32})[ \\t]*\\r?$").find(text)?.let {
            return it.groupValues[1].lowercase()
        }
        return null
    }

    /** Ghi nhật ký hiện trên màn hình ra file rồi chia sẻ (để xem/gửi đi khi log chạy nhanh). */
    private fun exportLog() {
        val timestamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val filename = "watch5-log-$timestamp.txt"
        val header = "Redmi Watch 5 Active Companion ${appVersion()} — log xuất lúc " +
            SimpleDateFormat("dd/MM/yyyy HH:mm:ss", Locale.getDefault()).format(Date())
        try {
            val file = File(cacheDir, filename)
            file.bufferedWriter().use { w ->
                w.write(header)
                w.newLine()
                for (line in WatchService.logLines.value) {
                    w.write(line)
                    w.newLine()
                }
            }
            val uri = FileProvider.getUriForFile(this, FILE_PROVIDER_AUTHORITY, file)
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, filename)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(send, "Xuất log"))
            WatchService.log("Đã xuất log: $filename")
        } catch (e: Exception) {
            WatchService.log("Xuất log lỗi: ${e.message}")
        }
    }

    private fun appVersion(): String {
        return try {
            val pi = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                packageManager.getPackageInfo(packageName, 0)
            }
            pi.versionName ?: "?"
        } catch (_: Exception) {
            "?"
        }
    }

    companion object {
        private const val MAX_KEY_FILE_BYTES = 8 * 1024 * 1024 // 8 MB
        private const val FILE_PROVIDER_AUTHORITY = "vn.bui.watch5active.fileprovider"
    }

    @Composable
    fun WatchScreen() {
        val status by WatchService.status.collectAsState()
        val logs by WatchService.logLines.collectAsState()
        val battery by WatchService.batteryLevel.collectAsState()
        val info by WatchService.deviceInfo.collectAsState()
        val steps by WatchService.steps.collectAsState()
        val hr by WatchService.heartRate.collectAsState()
        val authed by WatchService.isAuthenticated.collectAsState()
        val activity by WatchService.activitySummary.collectAsState()
        val activitySync by WatchService.lastActivitySync.collectAsState()
        val weather by WatchService.weatherStatus.collectAsState()

        Column(
            modifier = Modifier.fillMaxSize().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text("Redmi Watch 5 Active — Companion (Gadgetbridge protobuf)")
            Text("Trạng thái: $status")
            Text("Pin: ${battery?.let { "$it%" } ?: "—"}    Bước: ${steps ?: "—"}    Nhịp tim: ${hr ?: "—"}")
            Text(info ?: "Chưa có thông tin máy")
            Text(if (authed) "Đã xác thực" else "Chưa xác thực")

            OutlinedTextField(
                value = authKeyState,
                onValueChange = { authKeyState = it },
                label = { Text("Auth key (32 ký tự hex, từ Mi Fitness)") },
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                modifier = Modifier.fillMaxWidth()
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = {
                    if (authKeyState.trim().length == 32) {
                        AuthKeyStore(this@MainActivity).saveAuthKey(authKeyState.trim())
                        savedMsgState = "Đã lưu auth key (mã hoá trên máy)."
                    } else {
                        savedMsgState = "Auth key phải đúng 32 ký tự hex."
                    }
                }) { Text("Lưu key") }
                Button(onClick = { startServiceAction(WatchService.ACTION_CONNECT) }) { Text("Kết nối") }
                OutlinedButton(onClick = { startServiceAction(WatchService.ACTION_DISCONNECT) }) { Text("Ngắt") }
                OutlinedButton(onClick = { startServiceAction(WatchService.ACTION_FIND_WATCH) }) { Text("Tìm đồng hồ") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { keyFileLauncher.launch(arrayOf("*/*")) }) {
                    Text("Nhập key từ file")
                }
            }
            if (savedMsgState.isNotEmpty()) Text(savedMsgState)

            // Thông báo điện thoại -> đồng hồ: cần quyền đọc thông báo
            Text(
                if (notifAccessEnabled) "Quyền đọc thông báo: ĐÃ BẬT — thông báo sẽ hiện lên đồng hồ"
                else "Quyền đọc thông báo: CHƯA BẬT — bấm nút dưới để bật"
            )
            if (!notifAccessEnabled) {
                OutlinedButton(onClick = {
                    startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                }) { Text("Bật quyền đọc thông báo") }
            }

            // Mở app từ đồng hồ lúc máy đang khóa cần quyền này (Android 14+)
            if (!fullScreenAllowed) {
                Text("Thông báo toàn màn hình: CHƯA BẬT — bấm trên đồng hồ lúc máy khóa sẽ không mở được app, bấm nút dưới để bật")
                OutlinedButton(onClick = {
                    startActivity(
                        Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT).apply {
                            data = android.net.Uri.parse("package:$packageName")
                        }
                    )
                }) { Text("Bật thông báo toàn màn hình") }
            }

            // Hoạt động đã đồng bộ từ đồng hồ
            Text(activity ?: "Chưa đồng bộ hoạt động hôm nay")
            activitySync?.let { Text(it) }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { startServiceAction(WatchService.ACTION_FETCH_ACTIVITY) }) {
                    Text("Đồng bộ hoạt động")
                }
                OutlinedButton(onClick = { startServiceAction(WatchService.ACTION_SEND_WEATHER) }) {
                    Text("Gửi thời tiết lên đồng hồ")
                }
                OutlinedButton(onClick = { bleScanner.startScan() }) {
                    Text("Quét GATT (BLE)")
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { exportLog() }) {
                    Text("Xuất log")
                }
            }
            Text(weather ?: "Chưa có thời tiết")

            Text("Nhật ký:")
            LazyColumn(modifier = Modifier.fillMaxWidth().weight(1f)) {
                items(logs) { line -> Text(line) }
            }
        }
    }
}
