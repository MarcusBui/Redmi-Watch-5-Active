package vn.bui.watch5active.service

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat

/**
 * Quét BLE + đọc danh sách GATT service của Redmi Watch 5 Active.
 *
 * Bối cảnh: giao thức DLVP (bật JTAG/SWD trên đồng hồ) nằm trên BLE GATT,
 * handle 0xA407–0xA40E, UUID chưa rõ (đồng hồ tự tạo trong RAM lúc chạy).
 * App nRF Connect nối vào thì đồng hồ tự ngắt sau vài giây nên không đọc
 * được service — scanner này thử nối bằng transport LE tường minh và ghi
 * lại chính xác mã lỗi lúc ngắt để chẩn đoán.
 *
 * Hoàn toàn độc lập với kết nối Classic SPP trong WatchService: chỉ dùng
 * transport LE nên không chạm vào kết nối SPP đang chạy. Mọi dòng log đều
 * đi qua WatchService.log() nên hiện chung trong màn hình nhật ký của app.
 */
class BleGattScanner(private val context: Context) {

    companion object {
        private const val WATCH_NAME_PREFIX = "Redmi Watch 5 Active"
        private const val SCAN_TIMEOUT_MS = 15_000L
        private const val FALLBACK_WAIT_MS = 5_000L
        private const val AUTO_DISCONNECT_MS = 5_000L
    }

    private val handler = Handler(Looper.getMainLooper())
    private var scanner: android.bluetooth.le.BluetoothLeScanner? = null
    private var scanCallback: ScanCallback? = null
    private var gatt: BluetoothGatt? = null
    private var scanning = false
    private var bondedFound = false
    private var fallbackDevice: BluetoothDevice? = null
    private val seenAddresses = mutableSetOf<String>()

    private fun log(line: String) = WatchService.log(line)

    /** Bắt đầu quét BLE tìm đồng hồ (bấm nút "Quét GATT (BLE)" trong MainActivity). */
    fun startScan() {
        if (scanning) {
            log("BLE: đang quét rồi — chờ kết quả")
            return
        }
        if (gatt != null) {
            log("BLE: đang nối GATT rồi — chờ kết quả")
            return
        }
        val adapter = bluetoothAdapter()
        if (adapter == null) {
            log("BLE: máy không có Bluetooth")
            return
        }
        if (!adapter.isEnabled) {
            log("BLE: Bluetooth đang tắt — bật Bluetooth rồi thử lại")
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED
        ) {
            log("BLE: chưa cấp quyền BLUETOOTH_SCAN — bật quyền trong Cài đặt rồi thử lại")
            return
        }
        val leScanner = try {
            adapter.bluetoothLeScanner
        } catch (_: SecurityException) {
            null
        }
        if (leScanner == null) {
            log("BLE: không lấy được BLE scanner (Bluetooth tắt?)")
            return
        }
        seenAddresses.clear()
        fallbackDevice = null
        bondedFound = false
        scanner = leScanner
        scanCallback = scanCallbackImpl
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        try {
            scanning = true
            log("BLE: đang quét tìm \"$WATCH_NAME_PREFIX\" (tối đa 15 giây)...")
            leScanner.startScan(null, settings, scanCallbackImpl)
            handler.postDelayed(scanTimeoutRunnable, SCAN_TIMEOUT_MS)
        } catch (e: SecurityException) {
            scanning = false
            log("BLE: thiếu quyền quét Bluetooth (${e.message})")
        } catch (e: Exception) {
            scanning = false
            log("BLE: bắt đầu quét lỗi: ${e.message}")
        }
    }

    /** Dọn dẹp: dừng quét + ngắt GATT (MainActivity.onDestroy gọi). */
    fun stop() {
        stopScan()
        disconnect()
    }

    private fun bluetoothAdapter(): BluetoothAdapter? {
        return context.getSystemService(BluetoothManager::class.java)?.adapter
    }

    private fun stopScan() {
        if (!scanning) return
        scanning = false
        handler.removeCallbacks(scanTimeoutRunnable)
        handler.removeCallbacks(fallbackRunnable)
        try {
            scanner?.stopScan(scanCallback)
        } catch (_: Exception) {
        }
        scanner = null
        scanCallback = null
    }

    private fun deviceName(result: ScanResult): String? {
        return try {
            result.device.name
        } catch (_: SecurityException) {
            null
        } ?: try {
            result.scanRecord?.deviceName
        } catch (_: Exception) {
            null
        }
    }

    private fun safeAddress(device: BluetoothDevice): String? {
        return try {
            device.address
        } catch (_: SecurityException) {
            null
        }
    }

    private fun isBonded(device: BluetoothDevice): Boolean {
        return try {
            device.bondState == BluetoothDevice.BOND_BONDED
        } catch (_: SecurityException) {
            false
        }
    }

    /** Tìm đồng hồ trong danh sách máy đã ghép nối (dự phòng khi quét không thấy). */
    private fun findBondedWatch(): BluetoothDevice? {
        val adapter = bluetoothAdapter() ?: return null
        return try {
            adapter.bondedDevices.firstOrNull { device ->
                val name = try {
                    device.name
                } catch (_: SecurityException) {
                    null
                }
                name?.startsWith(WATCH_NAME_PREFIX) == true
            }
        } catch (_: SecurityException) {
            log("BLE: chưa cấp quyền BLUETOOTH_CONNECT nên không xem được máy đã ghép nối")
            null
        }
    }

    private val scanCallbackImpl = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val device = result.device
            val name = deviceName(result)
            if (name == null || !name.startsWith(WATCH_NAME_PREFIX)) return
            val address = safeAddress(device) ?: return
            if (!seenAddresses.add(address)) return // đã thấy rồi, khỏi log lại
            log("BLE: đã thấy đồng hồ qua BLE: $name $address")
            if (isBonded(device)) {
                // Ưu tiên máy đã ghép nối (đồng hồ của user đã BONDED).
                bondedFound = true
                stopScan()
                connect(device)
            } else if (fallbackDevice == null) {
                fallbackDevice = device
                handler.postDelayed(fallbackRunnable, FALLBACK_WAIT_MS)
            }
        }

        override fun onScanFailed(errorCode: Int) {
            val reason = when (errorCode) {
                ScanCallback.SCAN_FAILED_ALREADY_STARTED -> "đã có quét khác đang chạy"
                ScanCallback.SCAN_FAILED_APPLICATION_REGISTRATION_FAILED -> "đăng ký quét lỗi"
                ScanCallback.SCAN_FAILED_INTERNAL_ERROR -> "lỗi nội bộ"
                ScanCallback.SCAN_FAILED_FEATURE_UNSUPPORTED -> "máy không hỗ trợ quét BLE"
                ScanCallback.SCAN_FAILED_OUT_OF_HARDWARE_RESOURCES -> "hết tài nguyên phần cứng"
                else -> "mã $errorCode"
            }
            log("BLE: quét lỗi: $reason")
            scanning = false
            handler.removeCallbacks(scanTimeoutRunnable)
            handler.removeCallbacks(fallbackRunnable)
        }
    }

    private val scanTimeoutRunnable = Runnable {
        stopScan()
        if (bondedFound || gatt != null) return@Runnable // đã nối rồi, không làm gì thêm
        fallbackDevice?.let {
            log("BLE: hết 15 giây quét — thử nối tới thiết bị đã thấy (chưa ghép nối): ${safeAddress(it)}")
            connect(it)
            return@Runnable
        }
        findBondedWatch()?.let {
            log("BLE: không thấy đồng hồ qua quét BLE — thử nối thẳng tới máy đã ghép nối: ${safeAddress(it)}")
            connect(it)
            return@Runnable
        }
        log("BLE: không thấy đồng hồ qua BLE sau 15 giây — thử: bật màn hình đồng hồ, để sát điện thoại, hoặc ngắt kết nối Classic rồi quét lại")
    }

    private val fallbackRunnable = Runnable {
        if (bondedFound || gatt != null) return@Runnable
        fallbackDevice?.let {
            log("BLE: chưa thấy máy đã ghép nối — thử nối tới thiết bị đã thấy: ${safeAddress(it)}")
            stopScan()
            connect(it)
        }
    }

    private fun connect(device: BluetoothDevice) {
        if (gatt != null) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            log("BLE: chưa cấp quyền BLUETOOTH_CONNECT nên không nối được GATT — bật quyền trong Cài đặt")
            return
        }
        try {
            log("BLE: đang nối GATT tới ${safeAddress(device)} (TRANSPORT_LE)...")
            // Overload 4 tham số (transport) có từ API 23; minSdk của app là 26.
            gatt = device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
            if (gatt == null) log("BLE: connectGatt trả về null — không nối được")
        } catch (e: SecurityException) {
            log("BLE: thiếu quyền kết nối Bluetooth (${e.message})")
        } catch (e: Exception) {
            log("BLE: nối GATT lỗi: ${e.message}")
        }
    }

    private fun disconnect() {
        val g = gatt ?: return
        try {
            g.disconnect()
        } catch (_: Exception) {
        }
        // closeGatt() chạy trong onConnectionStateChange(DISCONNECTED);
        // nếu callback không tới thì đóng sau 1 giây để khỏi kẹt.
        handler.postDelayed({ closeGatt() }, 1_000L)
    }

    private fun closeGatt() {
        val g = gatt ?: return
        gatt = null
        try {
            g.close()
        } catch (_: Exception) {
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            val stateText = when (newState) {
                BluetoothProfile.STATE_CONNECTED -> "CONNECTED"
                BluetoothProfile.STATE_CONNECTING -> "CONNECTING"
                BluetoothProfile.STATE_DISCONNECTED -> "DISCONNECTED"
                BluetoothProfile.STATE_DISCONNECTING -> "DISCONNECTING"
                else -> "state=$newState"
            }
            log("BLE: trạng thái nối đổi: status=$status (${gattStatusText(status)}) newState=$stateText")
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                log("BLE: đã nối — đang hỏi danh sách service...")
                try {
                    // Ưu tiên kết nối cao để đọc service nhanh trước khi đồng hồ ngắt.
                    g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
                } catch (_: Exception) {
                }
                val ok = try {
                    g.discoverServices()
                } catch (_: Exception) {
                    false
                }
                if (!ok) log("BLE: discoverServices() trả về false")
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    log("BLE: đồng hồ tự ngắt kết nối (giống lỗi nRF Connect) — status=$status (${gattStatusText(status)})")
                } else {
                    log("BLE: đã ngắt kết nối")
                }
                closeGatt()
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                log("BLE: hỏi service lỗi: status=$status")
                return
            }
            val services = g.services
            log("BLE: đã đọc được ${services.size} service:")
            for (service in services) {
                log("  Service: ${service.uuid}")
                for (ch in service.characteristics) {
                    log("    Char: ${ch.uuid} props=[${propsText(ch.properties)}] instanceId=${ch.instanceId} (có thể là handle)")
                }
            }
            log("BLE: sẽ tự ngắt sau 5 giây")
            handler.postDelayed({ disconnect() }, AUTO_DISCONNECT_MS)
        }
    }

    private fun gattStatusText(status: Int): String {
        return when (status) {
            BluetoothGatt.GATT_SUCCESS -> "OK"
            8 -> "timeout"
            19 -> "thiết bị ngắt (0x13)"
            22 -> "máy ngắt (0x16)"
            133 -> "lỗi GATT chung của Android (0x85)"
            147 -> "không thiết lập được kết nối BLE (0x93) — thử ngắt kết nối Classic rồi quét lại"
            else -> "mã $status"
        }
    }

    private fun propsText(props: Int): String {
        val parts = mutableListOf<String>()
        if (props and BluetoothGattCharacteristic.PROPERTY_BROADCAST != 0) parts += "BROADCAST"
        if (props and BluetoothGattCharacteristic.PROPERTY_READ != 0) parts += "READ"
        if (props and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0) parts += "WRITE_NO_RESPONSE"
        if (props and BluetoothGattCharacteristic.PROPERTY_WRITE != 0) parts += "WRITE"
        if (props and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0) parts += "NOTIFY"
        if (props and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0) parts += "INDICATE"
        if (props and BluetoothGattCharacteristic.PROPERTY_SIGNED_WRITE != 0) parts += "SIGNED_WRITE"
        if (props and BluetoothGattCharacteristic.PROPERTY_EXTENDED_PROPS != 0) parts += "EXTENDED_PROPS"
        return parts.joinToString("|")
    }
}
