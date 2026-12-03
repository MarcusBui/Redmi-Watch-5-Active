package vn.bui.watch5active

import android.Manifest
import android.app.NotificationManager
import android.content.ContentValues
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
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
import androidx.documentfile.provider.DocumentFile
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import vn.bui.watch5active.auth.AutoKeyFinder
import vn.bui.watch5active.auth.extractAuthKey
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

    // Tìm key tự động: chọn thư mục log 1 lần (SAF) — quyền được lưu lại để
    // quét tự động mãi về sau, không cần chọn lại từng file.
    private val keyTreeLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) onLogTreePicked(uri) // user hủy picker thì im lặng
    }

    private var allFilesAccessGranted by mutableStateOf(false)
    private var autoFindRunning = false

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
        // Quyền "tất cả file" do user bật trong Cài đặt hệ thống — kiểm tra
        // lại mỗi lần quay về app để cập nhật nút "Cho phép tất cả file".
        allFilesAccessGranted = AutoKeyFinder.hasAllFilesAccess()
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
     * User vừa chọn thư mục chứa log Mi Fitness: giữ quyền đọc thư mục lại
     * (persistable) để quét tự động mãi về sau, rồi tìm key ngay.
     */
    private fun onLogTreePicked(uri: Uri) {
        try {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
            )
        } catch (e: Exception) {
            savedMsgState = "Không giữ được quyền đọc thư mục: ${e.message}"
            WatchService.log("Chọn thư mục log lỗi: ${e.message}")
            return
        }
        getSharedPreferences(AutoKeyFinder.PREFS_NAME, MODE_PRIVATE).edit()
            .putString(AutoKeyFinder.PREF_KEY_LOG_TREE_URI, uri.toString())
            .apply()
        val name = try {
            DocumentFile.fromTreeUri(this, uri)?.name
        } catch (_: Exception) {
            null
        } ?: "thư mục đã chọn"
        savedMsgState = "Đã nhớ thư mục log: $name"
        WatchService.log("Đã nhớ thư mục log: $name — đang tự tìm key…")
        runAutoFindKey(thenConnect = false)
    }

    /**
     * Tự tìm auth key trong file log (thư mục đã nhớ qua SAF, rồi thư mục
     * Mi Fitness + Download nếu đã cấp quyền tất cả file). Chạy trên thread
     * nền; tìm được thì lưu key rồi nối máy (nếu [thenConnect]).
     */
    private fun runAutoFindKey(thenConnect: Boolean) {
        if (autoFindRunning) {
            WatchService.log("Đang tự tìm key — chờ kết quả")
            return
        }
        autoFindRunning = true
        Thread {
            val (found, report) = AutoKeyFinder(this).findKey()
            runOnUiThread {
                autoFindRunning = false
                if (found != null) {
                    AuthKeyStore(this).saveAuthKey(found.key)
                    authKeyState = found.key
                    savedMsgState = "Đã tự tìm thấy key trong ${found.source}"
                    WatchService.log("Đã tự tìm thấy auth key trong ${found.source}")
                } else {
                    val treePart = if (report.treeScanned) {
                        "thư mục log đã nhớ (${report.treeFileCount} file)"
                    } else {
                        "chưa chọn thư mục log"
                    }
                    val directPart = if (report.allFilesGranted) {
                        "thư mục Mi Fitness + Download"
                    } else {
                        "chưa cấp quyền tất cả file"
                    }
                    savedMsgState = "Chưa tìm thấy key tự động."
                    WatchService.log(
                        "Chưa tìm thấy key tự động — đã quét $treePart + $directPart. " +
                            "Bấm 'Chọn thư mục log' trỏ tới thư mục chứa file log Mi Fitness, " +
                            "hoặc bấm 'Cho phép tất cả file' rồi bấm 'Tìm key tự động'."
                    )
                }
                if (thenConnect) startServiceAction(WatchService.ACTION_CONNECT)
            }
        }.start()
    }

    /** Nội dung log để ghi file — dùng chung cho "Xuất log" (chia sẻ) và "Lưu log" (Download). */
    private fun buildLogText(): String {
        val header = "Redmi Watch 5 Active Companion ${appVersion()} — log xuất lúc " +
            SimpleDateFormat("dd/MM/yyyy HH:mm:ss", Locale.getDefault()).format(Date())
        return buildString {
            appendLine(header)
            for (line in WatchService.logLines.value) appendLine(line)
        }
    }

    /**
     * Lưu nhật ký hiện trên màn hình vào thư mục Download (MediaStore, Android 10+;
     * không cần quyền đọc bộ nhớ). Máy cũ hơn thì lưu vào thư mục riêng của app.
     */
    private fun saveLogToDownloads() {
        val timestamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val filename = "watch5-log-$timestamp.txt"
        val content = buildLogText()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, filename)
                    put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                }
                val uri = contentResolver.insert(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI, values
                )
                if (uri == null) {
                    WatchService.log("Lưu log lỗi: không tạo được file trong Download")
                    return
                }
                contentResolver.openOutputStream(uri)?.use {
                    it.write(content.toByteArray(Charsets.UTF_8))
                } ?: run {
                    WatchService.log("Lưu log lỗi: không mở được file trong Download")
                    return
                }
                savedMsgState = "Đã lưu log: Download/$filename"
                WatchService.log("Đã lưu log: Download/$filename")
            } else {
                val dir = getExternalFilesDir(null)
                if (dir == null) {
                    WatchService.log("Lưu log lỗi: không có thư mục ngoài")
                    return
                }
                val file = File(dir, filename)
                file.writeText(content, Charsets.UTF_8)
                savedMsgState = "Đã lưu log: ${file.absolutePath}"
                WatchService.log("Đã lưu log: ${file.absolutePath}")
            }
        } catch (e: Exception) {
            WatchService.log("Lưu log lỗi: ${e.message}")
        }
    }

    /** Ghi nhật ký hiện trên màn hình ra file rồi chia sẻ (để xem/gửi đi khi log chạy nhanh). */
    private fun exportLog() {
        val timestamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val filename = "watch5-log-$timestamp.txt"
        try {
            val file = File(cacheDir, filename)
            file.writeText(buildLogText(), Charsets.UTF_8)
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
                Button(onClick = {
                    // Chưa có key lưu sẵn thì tự tìm trong file log trước rồi mới nối.
                    if (!AuthKeyStore(this@MainActivity).hasAuthKey() &&
                        authKeyState.trim().isEmpty()
                    ) {
                        savedMsgState = "Đang tự tìm auth key trong file log…"
                        runAutoFindKey(thenConnect = true)
                    } else {
                        startServiceAction(WatchService.ACTION_CONNECT)
                    }
                }) { Text("Kết nối") }
                OutlinedButton(onClick = { startServiceAction(WatchService.ACTION_DISCONNECT) }) { Text("Ngắt") }
                OutlinedButton(onClick = { startServiceAction(WatchService.ACTION_FIND_WATCH) }) { Text("Tìm đồng hồ") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { keyFileLauncher.launch(arrayOf("*/*")) }) {
                    Text("Nhập key từ file")
                }
                OutlinedButton(onClick = { runAutoFindKey(thenConnect = false) }) {
                    Text("Tìm key tự động")
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { keyTreeLauncher.launch(null) }) {
                    Text("Chọn thư mục log")
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !allFilesAccessGranted) {
                    OutlinedButton(onClick = {
                        // Quyền "tất cả file" chỉ có từ Android 11 — nút này
                        // chỉ hiện khi máy đủ mới mà chưa cấp.
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            try {
                                startActivity(
                                    Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                                        data = Uri.parse("package:$packageName")
                                    }
                                )
                                WatchService.log("Đã mở Cài đặt — bật 'Cho phép truy cập tất cả file' rồi quay lại bấm 'Tìm key tự động'")
                            } catch (e: Exception) {
                                WatchService.log("Mở Cài đặt tất cả file lỗi: ${e.message}")
                            }
                        }
                    }) { Text("Cho phép tất cả file") }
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
                OutlinedButton(onClick = { saveLogToDownloads() }) {
                    Text("Lưu log")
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
