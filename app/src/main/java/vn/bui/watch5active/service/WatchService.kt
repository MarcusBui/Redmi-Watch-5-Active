package vn.bui.watch5active.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import java.util.Calendar
import java.util.GregorianCalendar
import java.util.TimeZone
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import nodomain.freeyourgadget.gadgetbridge.proto.xiaomi.XiaomiProto
import vn.bui.watch5active.R
import vn.bui.watch5active.data.AuthKeyStore
import vn.bui.watch5active.protocol.SppV2
import vn.bui.watch5active.protocol.XiaomiAuth

/**
 * Foreground service giữ kết nối SPPv2 tới Redmi Watch 5 Active.
 *
 * Command type (từ Gadgetbridge services):
 *   Auth 1 | System 2 | Watchface 4 | Notification 7 | Health 8 |
 *   Weather 10 | Calendar 12 | Schedule 17 | Music 18 | Phonebook 21 | DataUpload 22
 * System subtype: BATTERY 1, DEVICE_INFO 2, CLOCK 3, FIND_WATCH 18,
 *   DEVICE_STATE_GET 78, DEVICE_STATE 79.
 * Health subtype: REALTIME_STATS_START 45, STOP 46, EVENT 47.
 *
 * Sau auth thành công, service tự: đồng bộ giờ, hỏi DeviceInfo / pin / trạng
 * thái, rồi bật realtime stats (bước chân, nhịp tim) như XiaomiSystemService
 * + XiaomiHealthService trong Gadgetbridge.
 */
class WatchService : Service() {

    companion object {
        const val ACTION_CONNECT = "vn.bui.watch5active.CONNECT"
        const val ACTION_DISCONNECT = "vn.bui.watch5active.DISCONNECT"
        const val ACTION_FIND_WATCH = "vn.bui.watch5active.FIND_WATCH"

        val status = MutableStateFlow("Chưa kết nối")
        val logLines = MutableStateFlow<List<String>>(emptyList())
        val batteryLevel = MutableStateFlow<Int?>(null)
        val deviceInfo = MutableStateFlow<String?>(null)
        val steps = MutableStateFlow<Int?>(null)
        val heartRate = MutableStateFlow<Int?>(null)
        val isAuthenticated = MutableStateFlow(false)

        fun log(line: String) {
            logLines.value = (logLines.value + line).takeLast(200)
        }
    }

    private var connection: ClassicConnection? = null
    private var auth: XiaomiAuth? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startForeground(1, foregroundNotification("Đang chờ kết nối đồng hồ"))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CONNECT -> connect()
            ACTION_DISCONNECT -> disconnect()
            ACTION_FIND_WATCH -> sendSystemCommand(18, XiaomiProto.System.newBuilder().setFindDevice(1).build())
        }
        return START_STICKY
    }

    private fun foregroundNotification(text: String): Notification {
        val channelId = "watch5active"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(channelId, "Watch 5 Active", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        }
        return NotificationCompat.Builder(this, channelId)
            .setContentTitle("Watch 5 Active")
            .setContentText(text)
            .setSmallIcon(R.mipmap.ic_launcher)
            .build()
    }

    private fun connect() {
        // Ngắt kết nối cũ trước (bấm Kết nối 2 lần trước đây tạo 2 socket song song)
        if (connection != null) disconnect()
        val hex = AuthKeyStore(this).getAuthKeyHex()
        if (hex == null) {
            status.value = "Chưa có auth key — nhập key trong app trước"
            log("Chưa có auth key. Lấy key từ Mi Fitness theo README rồi nhập vào app.")
            return
        }
        val authKey = try {
            XiaomiAuth.fromHex(hex)
        } catch (e: IllegalArgumentException) {
            status.value = "Auth key sai định dạng (cần 32 ký tự hex)"
            log("Auth key sai: ${e.message}")
            return
        }
        auth = authKey
        val adapter = BluetoothAdapter.getDefaultAdapter()
        val device = ClassicConnection.findBondedWatch(adapter)
        if (device == null) {
            status.value = "Không thấy đồng hồ đã pair — pair trong Cài đặt Bluetooth trước"
            log("Không thấy thiết bị bonded khớp ^Redmi Watch 5 Active [0-9A-F]{4}$")
            return
        }
        status.value = "Đang nối SPP tới ${device.name}…"
        try {
            connection = ClassicConnection(device, ::onPacket, ::onLog).also { it.connect() }
            status.value = "Đã nối SPP, đang mở phiên SPPv2…"
        } catch (e: Exception) {
            status.value = "Nối SPP lỗi: ${e.message}"
            log("Nối SPP lỗi: ${e.message}")
        }
    }

    private fun onLog(line: String) = log(line)

    private fun onPacket(packet: SppV2.Decoded) {
        when (packet) {
            is SppV2.Decoded.SessionConfig -> {
                log("SessionConfig từ đồng hồ, opcode=${packet.opcode} — bắt đầu auth")
                sendProtobuf(auth?.buildNonceCommand() ?: return)
            }
            is SppV2.Decoded.Data -> {
                log("Nhận Data: kênh=${packet.channel} opcode=${packet.opcode} ${packet.payload.size} byte")
                if (packet.channel != SppV2.Channel.ProtobufCommand) {
                    log("Gói Data kênh ${packet.channel}, opcode=${packet.opcode} — chưa xử lý")
                    return
                }
                val plain = try {
                    if (packet.opcode == SppV2.OPCODE_SEND_ENCRYPTED) {
                        auth?.decryptV2(packet.payload) ?: return
                    } else {
                        packet.payload
                    }
                } catch (e: Exception) {
                    log("Giải mã protobuf lỗi: ${e.message} (sai auth key?)")
                    return
                }
                val cmd = try {
                    XiaomiProto.Command.parseFrom(plain)
                } catch (e: Exception) {
                    log("Parse Command protobuf lỗi: ${e.message}")
                    return
                }
                handleCommand(cmd)
            }
            is SppV2.Decoded.Ack -> { /* ack, không cần làm gì */ }
        }
    }

    private fun handleCommand(cmd: XiaomiProto.Command) {
        when (cmd.type) {
            XiaomiAuth.COMMAND_TYPE -> {
                when (cmd.subtype) {
                    XiaomiAuth.CMD_NONCE -> {
                        val reply = auth?.handleWatchNonce(cmd.auth.watchNonce)
                        if (reply == null) {
                            status.value = "Auth thất bại — sai auth key"
                            log("HMAC đồng hồ không khớp. Kiểm tra lại auth key.")
                            disconnect()
                        } else {
                            sendProtobuf(reply)
                        }
                    }
                    XiaomiAuth.CMD_AUTH -> {
                        auth?.markAuthenticated(true)
                        isAuthenticated.value = true
                        status.value = "Đã xác thực — đang đồng bộ"
                        log("Đã xác thực. Đồng bộ giờ, hỏi pin / thông tin máy…")
                        onAuthSuccess()
                    }
                    XiaomiAuth.CMD_SEND_USERID -> {
                        if (cmd.auth.status == 1) {
                            auth?.markAuthenticated(false)
                            isAuthenticated.value = true
                            status.value = "Đã xác thực (plaintext)"
                            onAuthSuccess()
                        }
                    }
                }
            }
            2 -> { // System
                when (cmd.subtype) {
                    1 -> { // BATTERY
                        val level = cmd.system.power.battery.level
                        batteryLevel.value = level
                        log("Pin: $level%")
                    }
                    2 -> { // DEVICE_INFO
                        val info = cmd.system.deviceInfo
                        deviceInfo.value = "${info.model} — FW ${info.firmware} — SN ${info.serialNumber}"
                        log("Máy: ${deviceInfo.value}")
                    }
                    79 -> { // DEVICE_STATE
                        val state = cmd.system.deviceState
                        log("Trạng thái: charging=${state.chargingState} wearing=${state.wearingState} sleep=${state.sleepState}")
                    }
                }
            }
            8 -> { // Health
                if (cmd.subtype == 47 && cmd.hasHealth()) { // REALTIME_STATS_EVENT
                    val rt = cmd.health.realTimeStats
                    if (rt.hasSteps()) steps.value = rt.steps
                    if (rt.hasHeartRate()) heartRate.value = rt.heartRate
                }
            }
            else -> log("Command type=${cmd.type} subtype=${cmd.subtype} — chưa xử lý")
        }
    }

    private fun onAuthSuccess() {
        setCurrentTime()
        sendSystemCommand(2, null) // DEVICE_INFO
        sendSystemCommand(78, null) // DEVICE_STATE_GET
        sendSystemCommand(1, null) // BATTERY
        // Bật realtime stats (Health type 8, subtype 45)
        sendProtobuf(
            XiaomiProto.Command.newBuilder().setType(8).setSubtype(45).build()
        )
        status.value = "Đã kết nối Redmi Watch 5 Active"
    }

    private fun setCurrentTime() {
        val now = GregorianCalendar.getInstance()
        val tz = TimeZone.getDefault()
        val clock = XiaomiProto.Clock.newBuilder()
            .setTime(
                XiaomiProto.Time.newBuilder()
                    .setHour(now.get(Calendar.HOUR_OF_DAY))
                    .setMinute(now.get(Calendar.MINUTE))
                    .setSecond(now.get(Calendar.SECOND))
                    .setMillisecond(now.get(Calendar.MILLISECOND)).build()
            )
            .setDate(
                XiaomiProto.Date.newBuilder()
                    .setYear(now.get(Calendar.YEAR))
                    .setMonth(now.get(Calendar.MONTH) + 1)
                    .setDay(now.get(Calendar.DATE)).build()
            )
            .setTimezone(
                XiaomiProto.TimeZone.newBuilder()
                    .setZoneOffset(((now.get(Calendar.ZONE_OFFSET) / 1000) / 60) / 15)
                    .setDstOffset(((now.get(Calendar.DST_OFFSET) / 1000) / 60) / 15)
                    .setName(tz.id).build()
            )
            .setIsNot24Hour(false)
            .build()
        sendSystemCommand(
            3,
            XiaomiProto.System.newBuilder().setClock(clock).build()
        )
    }

    private fun sendSystemCommand(subtype: Int, system: XiaomiProto.System?) {
        val builder = XiaomiProto.Command.newBuilder().setType(2).setSubtype(subtype)
        if (system != null) builder.system = system
        sendProtobuf(builder.build())
    }

    fun sendProtobuf(cmd: XiaomiProto.Command) {
        val conn = connection ?: return
        // Sửa lỗi kẹt ở auth (02/12/2026): Gadgetbridge XiaomiSppSupport gửi
        // lệnh Auth (type 1) qua kênh Authentication — raw channel vẫn là 1
        // nhưng opcode PLAINTEXT (1), KHÔNG mã hoá. Bản trước gửi qua kênh
        // ProtobufCommand (opcode ENCRYPTED, mã hoá bằng key toàn 0) nên
        // đồng hồ không đọc được nonce và không trả WatchNonce về.
        val channel = if (cmd.type == XiaomiAuth.COMMAND_TYPE) {
            SppV2.Channel.Authentication
        } else {
            SppV2.Channel.ProtobufCommand
        }
        val seq = conn.nextSequence()
        val bytes = SppV2.dataPacket(
            channel,
            seq,
            cmd.toByteArray()
        ) { payload -> auth?.encryptV2(payload) ?: payload }
        log("Gửi Command type=${cmd.type} subtype=${cmd.subtype} kênh=$channel seq=$seq (${bytes.size} byte)")
        conn.write(bytes)
    }

    private fun disconnect() {
        connection?.disconnect()
        connection = null
        auth = null
        isAuthenticated.value = false
        status.value = "Đã ngắt kết nối"
    }

    override fun onDestroy() {
        disconnect()
        super.onDestroy()
    }
}
