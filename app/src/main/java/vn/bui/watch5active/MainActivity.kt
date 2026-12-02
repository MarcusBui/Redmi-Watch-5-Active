package vn.bui.watch5active

import android.Manifest
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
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
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestPermissions()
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
        var authKey by remember { mutableStateOf(AuthKeyStore(this).getAuthKeyHex() ?: "") }
        var savedMsg by remember { mutableStateOf("") }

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
                value = authKey,
                onValueChange = { authKey = it },
                label = { Text("Auth key (32 ký tự hex, từ Mi Fitness)") },
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                modifier = Modifier.fillMaxWidth()
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = {
                    if (authKey.trim().length == 32) {
                        AuthKeyStore(this@MainActivity).saveAuthKey(authKey.trim())
                        savedMsg = "Đã lưu auth key (mã hoá trên máy)."
                    } else {
                        savedMsg = "Auth key phải đúng 32 ký tự hex."
                    }
                }) { Text("Lưu key") }
                Button(onClick = { startServiceAction(WatchService.ACTION_CONNECT) }) { Text("Kết nối") }
                OutlinedButton(onClick = { startServiceAction(WatchService.ACTION_DISCONNECT) }) { Text("Ngắt") }
                OutlinedButton(onClick = { startServiceAction(WatchService.ACTION_FIND_WATCH) }) { Text("Tìm đồng hồ") }
            }
            if (savedMsg.isNotEmpty()) Text(savedMsg)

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
            Text(weather ?: "Chưa có thời tiết")

            Text("Nhật ký:")
            LazyColumn(modifier = Modifier.fillMaxWidth().weight(1f)) {
                items(logs) { line -> Text(line) }
            }
        }
    }
}
