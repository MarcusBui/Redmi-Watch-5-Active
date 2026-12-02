package vn.bui.watch5active

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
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
import vn.bui.watch5active.service.WatchService

class MainActivity : ComponentActivity() {

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestPermissions()
        setContent { WatchScreen() }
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
            Text("Nhật ký:")
            LazyColumn(modifier = Modifier.fillMaxWidth().weight(1f)) {
                items(logs) { line -> Text(line) }
            }
        }
    }
}
