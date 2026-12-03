package vn.bui.watch5active.service

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.telecom.TelecomManager
import android.telephony.TelephonyManager
import androidx.core.app.NotificationCompat
import com.google.protobuf.ByteString
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Calendar
import java.util.Date
import java.util.GregorianCalendar
import java.util.Locale
import java.util.TimeZone
import kotlinx.coroutines.flow.MutableStateFlow
import nodomain.freeyourgadget.gadgetbridge.proto.xiaomi.XiaomiProto
import vn.bui.watch5active.R
import vn.bui.watch5active.activity.ActivityResult
import vn.bui.watch5active.activity.XiaomiActivityFetcher
import vn.bui.watch5active.activity.XiaomiActivityFileId
import vn.bui.watch5active.data.AuthKeyStore
import vn.bui.watch5active.protocol.SppV2
import vn.bui.watch5active.protocol.XiaomiAuth
import vn.bui.watch5active.weather.WeatherData
import vn.bui.watch5active.weather.WeatherFetcher
import vn.bui.watch5active.weather.formatIsoWithOffset
import vn.bui.watch5active.weather.locationKeyFor
import vn.bui.watch5active.weather.kmhToBeaufort
import vn.bui.watch5active.weather.wmoDescription
import vn.bui.watch5active.weather.wmoToXiaomi

/**
 * Foreground service giữ kết nối SPPv2 tới Redmi Watch 5 Active.
 *
 * Command type (từ Gadgetbridge services):
 *   Auth 1 | System 2 | Watchface 4 | Notification 7 | Health 8 |
 *   Weather 10 | Calendar 12 | Schedule 17 | Music 18 | Phonebook 21 | DataUpload 22
 * System subtype: BATTERY 1, DEVICE_INFO 2, CLOCK 3, FIND_WATCH 18,
 *   DEVICE_STATE_GET 78, DEVICE_STATE 79.
 * Health subtype: ACTIVITY_FETCH_TODAY 1, ACTIVITY_FETCH_PAST 2,
 *   ACTIVITY_FETCH_REQUEST 3, ACTIVITY_FETCH_ACK 5,
 *   REALTIME_STATS_START 45, STOP 46, EVENT 47.
 * Notification subtype: SEND 0, DISMISS 1, SCREEN_ON_GET 6, SCREEN_ON_SET 7,
 *   OPEN_ON_PHONE 8, ICON_REQUEST 15, ICON_QUERY 16.
 * DataUpload subtype: UPLOAD_START 0 (type 50 = icon thông báo).
 * Weather subtype: SET_CURRENT 0, UPDATE_DAILY 1, UPDATE_HOURLY 2,
 *   REQUEST_CONDITIONS 3, GET_LOCATIONS 5, SET_LOCATIONS 6.
 *
 * Sau auth thành công, service tự: đồng bộ giờ, hỏi DeviceInfo / pin / trạng
 * thái, bật realtime stats (bước chân, nhịp tim) như XiaomiSystemService
 * + XiaomiHealthService trong Gadgetbridge, rồi hỏi danh sách file hoạt
 * động hôm nay để đồng bộ.
 *
 * Tự nối lại: nếu reader thread chết do mất kết nối (đồng hồ ra khỏi tầm
 * Bluetooth) mà user không bấm Ngắt, service tự thử nối lại mỗi ~20-60s
 * (backoff nhẹ) cho tới khi nối được hoặc user bấm Ngắt.
 */
class WatchService : Service() {

    companion object {
        const val ACTION_CONNECT = "vn.bui.watch5active.CONNECT"
        const val ACTION_DISCONNECT = "vn.bui.watch5active.DISCONNECT"
        const val ACTION_FIND_WATCH = "vn.bui.watch5active.FIND_WATCH"
        const val ACTION_FETCH_ACTIVITY = "vn.bui.watch5active.FETCH_ACTIVITY"
        const val ACTION_SEND_NOTIFICATION = "vn.bui.watch5active.SEND_NOTIFICATION"
        const val ACTION_DELETE_NOTIFICATION = "vn.bui.watch5active.DELETE_NOTIFICATION"
        const val ACTION_SEND_WEATHER = "vn.bui.watch5active.SEND_WEATHER"

        val status = MutableStateFlow("Chưa kết nối")
        val logLines = MutableStateFlow<List<String>>(emptyList())
        val batteryLevel = MutableStateFlow<Int?>(null)
        val deviceInfo = MutableStateFlow<String?>(null)
        val steps = MutableStateFlow<Int?>(null)
        val heartRate = MutableStateFlow<Int?>(null)
        val isAuthenticated = MutableStateFlow(false)
        val activitySummary = MutableStateFlow<String?>(null)
        val lastActivitySync = MutableStateFlow<String?>(null)
        val weatherStatus = MutableStateFlow<String?>(null)

        /** MainActivity đang ở phía trước hay không — để kiểm chứng cú nhảy app. */
        @Volatile
        var isAppInForeground = false

        fun log(line: String) {
            logLines.value = (logLines.value + line).takeLast(200)
        }
    }

    private enum class ConnectResult { STARTED, NO_KEY, NO_DEVICE, FAILED }

    private var connection: ClassicConnection? = null
    private var auth: XiaomiAuth? = null

    // Đồng bộ hoạt động (XiaomiActivityFileFetcher.java)
    private val activityFetcher = XiaomiActivityFetcher(::onLog, ::onActivityResult)
    private val pendingFileIds = ArrayDeque<ByteArray>()
    private var fetchingFileId: ByteArray? = null

    // Icon thông báo + tải dữ liệu lên đồng hồ (XiaomiNotificationService.java
    // + XiaomiDataUploadService.java trong Gadgetbridge).
    private val iconUploader = XiaomiDataUpload(::sendProtobuf, ::sendDataChunk, ::onLog)
    private val iconHandler = NotificationIconHandler(this, ::sendProtobuf, iconUploader, ::onLog)

    // "Mở trên điện thoại" (subtype 8) — key "package|id" (sbn.id chỉ duy
    // nhất trong từng app, dùng mình id sẽ đụng nhau giữa các app):
    //   notificationIntents: contentIntent gốc của thông báo (mở đúng
    //     thông báo, như Gadgetbridge NotificationListener.ACTION_OPEN).
    //   notificationPackages: package đầy đủ của thông báo đó (tên package
    //     đồng hồ gửi lại có thể bị cắt ngắn).
    // Map package còn được lưu bền vào SharedPreferences để service khởi
    // động lại vẫn mở được app (PendingIntent thì không lưu bền được).
    private val notificationIntents = mutableMapOf<String, PendingIntent>()
    private val notificationPackages = mutableMapOf<String, String>()

    // Tự nối lại khi mất kết nối
    private var userRequestedDisconnect = false
    private var serviceStopping = false
    private var reconnectAttempt = 0

    // Đếm gói Data nhận được để chỉ log tóm tắt mỗi phút (trước đây mỗi
    // gói log 1 dòng "Nhận Data" nên log 200 dòng toàn gói tin, đẩy mất
    // các dòng thời tiết/BLE có ý nghĩa). Chỉ reader thread chạm vào 2
    // biến này nên không cần đồng bộ thêm.
    private var dataPacketCount = 0
    private var dataPacketWindowStartMs = 0L

    // Cuộc gọi đến hiện lên đồng hồ (CallHandler): receiver đăng ký động,
    // chỉ sống khi service chạy.
    private var callReceiver: CallHandler? = null
    @Volatile
    private var callShowingOnWatch = false
    private var callPermissionWarned = false
    private val reconnectHandler = Handler(Looper.getMainLooper())
    private val reconnectRunnable = Runnable {
        if (serviceStopping || userRequestedDisconnect) return@Runnable
        if (connection != null || isAuthenticated.value) {
            // Đã nối lại bằng cách khác (bấm Kết nối tay) thì thôi
            reconnectAttempt = 0
            return@Runnable
        }
        reconnectAttempt++
        if (reconnectAttempt == 1 || reconnectAttempt % 5 == 0) {
            log("Đang thử nối lại lần $reconnectAttempt…")
        }
        status.value = "Mất kết nối — đang thử nối lại (lần $reconnectAttempt)…"
        when (connect(fromReconnect = true)) {
            ConnectResult.STARTED -> reconnectAttempt = 0
            ConnectResult.FAILED -> scheduleReconnect()
            ConnectResult.NO_KEY, ConnectResult.NO_DEVICE -> {
                log("Không tự nối lại được (chưa có key / chưa pair đồng hồ).")
                status.value = "Mất kết nối — cần nhập key / pair lại đồng hồ"
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startForeground(1, foregroundNotification("Đang chờ kết nối đồng hồ"))
        // Nghe trạng thái cuộc gọi để hiện lên đồng hồ (CallHandler).
        if (callReceiver == null) {
            val receiver = CallHandler(::onPhoneStateChanged)
            callReceiver = receiver
            try {
                val filter = IntentFilter(TelephonyManager.ACTION_PHONE_STATE_CHANGED)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
                } else {
                    @Suppress("DEPRECATION")
                    registerReceiver(receiver, filter)
                }
            } catch (e: Exception) {
                callReceiver = null
                log("Đăng ký nghe cuộc gọi lỗi: ${e.message}")
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CONNECT -> {
                userRequestedDisconnect = false
                connect()
            }
            ACTION_DISCONNECT -> disconnect(userInitiated = true)
            ACTION_FIND_WATCH -> sendSystemCommand(18, XiaomiProto.System.newBuilder().setFindDevice(1).build())
            ACTION_FETCH_ACTIVITY -> fetchActivityToday()
            ACTION_SEND_WEATHER -> requestWeather(manual = true)
            ACTION_SEND_NOTIFICATION -> {
                // contentIntent là Parcelable — đọc theo đúng API từng phiên bản
                val contentIntent: PendingIntent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra("contentIntent", PendingIntent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra("contentIntent")
                }
                sendNotificationToWatch(
                    id = intent.getIntExtra("id", 0),
                    pkg = intent.getStringExtra("package").orEmpty(),
                    appName = intent.getStringExtra("appName").orEmpty(),
                    title = intent.getStringExtra("title").orEmpty(),
                    body = intent.getStringExtra("body").orEmpty(),
                    key = intent.getStringExtra("key"),
                    whenMs = intent.getLongExtra("when", System.currentTimeMillis()),
                    contentIntent = contentIntent
                )
            }
            ACTION_DELETE_NOTIFICATION -> {
                deleteNotificationOnWatch(
                    id = intent.getIntExtra("id", 0),
                    pkg = intent.getStringExtra("package").orEmpty(),
                    key = intent.getStringExtra("key")
                )
            }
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

    /**
     * Cập nhật chữ trên thông báo treo (foreground notification). Thông báo
     * này Android bắt buộc phải hiện khi service chạy nền — nhờ nó service
     * mới không bị hệ thống giết, kết nối Bluetooth mới giữ được. Trước đây
     * nó cứ ghi "Đang chờ kết nối đồng hồ" dù đã nối xong.
     */
    private fun updateForeground(text: String) {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.notify(1, foregroundNotification(text))
    }

    private fun connect(fromReconnect: Boolean = false): ConnectResult {
        // Ngắt kết nối cũ trước (bấm Kết nối 2 lần trước đây tạo 2 socket song song)
        if (connection != null) disconnect(userInitiated = false)
        val hex = AuthKeyStore(this).getAuthKeyHex()
        if (hex == null) {
            if (!fromReconnect) {
                status.value = "Chưa có auth key — nhập key trong app trước"
                log("Chưa có auth key. Lấy key từ Mi Fitness theo README rồi nhập vào app.")
            }
            return ConnectResult.NO_KEY
        }
        val authKey = try {
            XiaomiAuth.fromHex(hex)
        } catch (e: IllegalArgumentException) {
            if (!fromReconnect) {
                status.value = "Auth key sai định dạng (cần 32 ký tự hex)"
                log("Auth key sai: ${e.message}")
            }
            return ConnectResult.NO_KEY
        }
        auth = authKey
        val adapter = BluetoothAdapter.getDefaultAdapter()
        val device = ClassicConnection.findBondedWatch(adapter)
        if (device == null) {
            if (!fromReconnect) {
                status.value = "Không thấy đồng hồ đã pair — pair trong Cài đặt Bluetooth trước"
                log("Không thấy thiết bị bonded khớp ^Redmi Watch 5 Active [0-9A-F]{4}$")
            }
            return ConnectResult.NO_DEVICE
        }
        status.value = "Đang nối SPP tới ${device.name}…"
        return try {
            connection = ClassicConnection(device, ::onPacket, ::onLog, ::onConnectionLost)
                .also { it.connect() }
            status.value = "Đã nối SPP, đang mở phiên SPPv2…"
            ConnectResult.STARTED
        } catch (e: Exception) {
            if (!fromReconnect) {
                status.value = "Nối SPP lỗi: ${e.message}"
            }
            log("Nối SPP lỗi: ${e.message}")
            ConnectResult.FAILED
        }
    }

    private fun onLog(line: String) = log(line)

    // ---- Tự nối lại khi mất kết nối ----

    /** Reader thread báo mất kết nối (không phải do bấm Ngắt). */
    private fun onConnectionLost() {
        // Đóng hẳn socket cũ để lần nối lại không bị kẹt kênh RFCOMM
        val old = connection
        connection = null
        old?.disconnect()
        auth = null
        isAuthenticated.value = false
        dataPacketCount = 0
        dataPacketWindowStartMs = 0L
        if (serviceStopping || userRequestedDisconnect) return
        status.value = "Mất kết nối — đang thử nối lại…"
        log("Mất kết nối Bluetooth. Sẽ tự nối lại khi đồng hồ trong tầm.")
        updateForeground("Mất kết nối — đang thử nối lại…")
        reconnectAttempt = 0
        scheduleReconnect()
    }

    private fun scheduleReconnect() {
        reconnectHandler.removeCallbacks(reconnectRunnable)
        // Backoff nhẹ: 20s, 30s, 40s... tối đa 60s
        val delayMs = minOf(20_000L + reconnectAttempt * 10_000L, 60_000L)
        reconnectHandler.postDelayed(reconnectRunnable, delayMs)
    }

    // ---- Nhận gói tin từ đồng hồ ----

    private fun onPacket(packet: SppV2.Decoded) {
        when (packet) {
            is SppV2.Decoded.SessionConfig -> {
                log("SessionConfig từ đồng hồ, opcode=${packet.opcode} — bắt đầu auth")
                sendProtobuf(auth?.buildNonceCommand() ?: return)
            }
            is SppV2.Decoded.Data -> {
                // Không log từng gói nữa: chỉ tóm tắt mỗi phút, kẻo log 200
                // dòng toàn "Nhận Data" đẩy mất dòng thời tiết/BLE.
                dataPacketCount++
                val nowMs = System.currentTimeMillis()
                if (dataPacketWindowStartMs == 0L) dataPacketWindowStartMs = nowMs
                if (nowMs - dataPacketWindowStartMs >= 60_000L) {
                    log("Đã nhận $dataPacketCount gói dữ liệu từ đồng hồ trong 1 phút qua")
                    dataPacketCount = 0
                    dataPacketWindowStartMs = nowMs
                }
                if (packet.channel == SppV2.Channel.Activity) {
                    // File hoạt động (kênh 5) cũng mã hoá như protobuf khi opcode=2
                    // (XiaomiSppPacketV2.DataPacket.getPayloadBytes).
                    val plain = try {
                        if (packet.opcode == SppV2.OPCODE_SEND_ENCRYPTED) {
                            auth?.decryptV2(packet.payload) ?: return
                        } else {
                            packet.payload
                        }
                    } catch (e: Exception) {
                        log("Giải mã gói Activity lỗi: ${e.message}")
                        return
                    }
                    activityFetcher.addChunk(plain)
                    return
                }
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
                            disconnect(userInitiated = false)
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
            7 -> { // Notification — XiaomiNotificationService.java
                when (cmd.subtype) {
                    1 -> { // CMD_NOTIFICATION_DISMISS: đồng hồ tắt thông báo
                        log("Đồng hồ đã tắt ${cmd.notification.notificationDismiss.notificationIdCount} thông báo")
                    }
                    2 -> { // CMD_CALL_REJECT: đồng hồ bấm Từ chối cuộc gọi
                        try {
                            val tm = getSystemService(Context.TELECOM_SERVICE) as? TelecomManager
                            if (tm == null) {
                                log("Từ chối cuộc gọi lỗi: không lấy được TelecomManager")
                            } else if (tm.endCall()) {
                                log("Đồng hồ bấm Từ chối cuộc gọi")
                            } else {
                                log("Từ chối cuộc gọi không thành công (không có cuộc gọi đang đổ chuông?)")
                            }
                        } catch (e: SecurityException) {
                            log("Từ chối cuộc gọi cần quyền trả lời cuộc gọi — bật quyền điện thoại cho app")
                        } catch (e: Exception) {
                            log("Từ chối cuộc gọi lỗi: ${e.message}")
                        }
                    }
                    3 -> { // Tạm đoán là Nghe (Gadgetbridge KHÔNG xác nhận;
                        // subtype 3/4 không được xử lý ở đó, 3 chỉ được đoán là "Nghe")
                        try {
                            val tm = getSystemService(Context.TELECOM_SERVICE) as? TelecomManager
                            if (tm == null) {
                                log("Nghe máy lỗi: không lấy được TelecomManager")
                            } else {
                                // CHƯA XÁC NHẬN: subtype 3 chỉ được đoán là "Nghe";
                                // cần kiểm chứng trên đồng hồ thật — nếu bấm Nghe
                                // mà không nghe máy được thì báo lại.
                                tm.acceptRingingCall()
                                log("Đồng hồ bấm Nghe (subtype 3, tạm đoán) — đã nghe máy")
                            }
                        } catch (e: SecurityException) {
                            log("Nghe máy cần quyền trả lời cuộc gọi — bật quyền điện thoại cho app")
                        } catch (e: Exception) {
                            log("Nghe máy lỗi: ${e.message}")
                        }
                    }
                    4 -> { // Chưa rõ lệnh gì — chỉ ghi log, không làm gì
                        log("Đồng hồ gửi subtype 4 lúc có cuộc gọi (chưa rõ lệnh gì), chưa xử lý")
                    }
                    5 -> { // CMD_CALL_IGNORE: đồng hồ bấm Bỏ qua (tắt chuông)
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                            try {
                                val tm = getSystemService(Context.TELECOM_SERVICE) as? TelecomManager
                                tm?.silenceRinger()
                                log("Đồng hồ bấm Bỏ qua (tắt chuông)")
                            } catch (e: SecurityException) {
                                log("Tắt chuông cần quyền trả lời cuộc gọi — bật quyền điện thoại cho app")
                            } catch (e: Exception) {
                                log("Tắt chuông lỗi: ${e.message}")
                            }
                        } else {
                            log("Đồng hồ bấm Bỏ qua (tắt chuông) — máy Android quá cũ, không hỗ trợ")
                        }
                    }
                    13 -> { // Trả lời nhanh bằng SMS — chưa hỗ trợ ở bản này
                        log("Đồng hồ trả lời nhanh bằng SMS — chưa hỗ trợ ở bản này")
                    }
                    8 -> { // CMD_OPEN_ON_PHONE: bấm "Mở trên điện thoại" trên đồng hồ
                        handleOpenOnPhone(cmd.notification.openOnPhone)
                    }
                    6 -> { // CMD_SCREEN_ON_ON_NOTIFICATIONS_GET — trả lời: bật màn hình
                        sendProtobuf(
                            XiaomiProto.Command.newBuilder().setType(7).setSubtype(7)
                                .setNotification(
                                    XiaomiProto.Notification.newBuilder()
                                        .setScreenOnOnNotifications(true)
                                ).build()
                        )
                        log("Đồng hồ hỏi 'bật màn hình khi có thông báo' — đã trả lời: bật")
                    }
                    15 -> { // CMD_NOTIFICATION_ICON_REQUEST — xin ảnh icon
                        iconHandler.handleIconRequest(cmd.notification.notificationIconRequest)
                    }
                    16 -> { // CMD_NOTIFICATION_ICON_QUERY — hỏi có icon cho package nào
                        iconHandler.handleIconQuery(cmd.notification.notificationIconQuery.getPackage())
                    }
                    else -> log("Command thông báo subtype=${cmd.subtype} — chưa xử lý")
                }
            }
            8 -> { // Health — XiaomiHealthService.java
                when (cmd.subtype) {
                    1, 2 -> handleActivityFetchResponse(cmd.health.activityRequestFileIds.toByteArray())
                    47 -> { // REALTIME_STATS_EVENT
                        if (cmd.hasHealth()) {
                            val rt = cmd.health.realTimeStats
                            if (rt.hasSteps()) steps.value = rt.steps
                            if (rt.hasHeartRate()) heartRate.value = rt.heartRate
                        }
                    }
                    else -> log("Command Health subtype=${cmd.subtype} — chưa xử lý")
                }
            }
            10 -> { // Weather — XiaomiWeatherService.java
                when (cmd.subtype) {
                    3 -> requestWeather(manual = false) // CMD_REQUEST_CONDITIONS_FOR_LOCATION
                    0, 1, 2 -> log(
                        "Đồng hồ đã nhận thời tiết (subtype=${cmd.subtype}, " +
                            "status=${if (cmd.hasStatus()) cmd.status else "?"})"
                    )
                    5 -> sendWeatherLocations() // CMD_GET_LOCATIONS — đồng hồ mở app thời tiết thì hỏi danh sách vị trí trước
                    6 -> log( // CMD_SET_LOCATIONS ack — đồng hồ xác nhận đã nhận danh sách vị trí gửi chủ động
                        "Đồng hồ đã nhận danh sách vị trí thời tiết (subtype 6, " +
                            "status=${if (cmd.hasStatus()) cmd.status else "?"})"
                    )
                    else -> log("Command thời tiết subtype=${cmd.subtype} — chưa xử lý")
                }
            }
            22 -> { // DataUpload — ack bắt đầu tải icon (XiaomiDataUploadService.java)
                iconUploader.handleCommand(cmd)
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
        // Gửi trước danh sách vị trí thời tiết (subtype 6, CMD_SET_LOCATIONS):
        // đồng hồ có thể không hề hỏi subtype 5 khi mở app thời tiết nên
        // mới báo "bật cập nhật thời tiết trên thiết bị" — gửi chủ động
        // ngay sau khi xác thực để đồng hồ có sẵn 1 vị trí.
        sendWeatherLocations(6)
        status.value = "Đã kết nối Redmi Watch 5 Active"
        updateForeground("Đã kết nối Redmi Watch 5 Active")
        // Hỏi luôn file hoạt động hôm nay để đồng bộ
        fetchActivityToday()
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

    /**
     * Gửi 1 chunk dữ liệu lên kênh Data (SPPv2 channel 2, plaintext) — dùng
     * cho DataUpload (XiaomiDataUploadService.java: sendDataChunk).
     */
    private fun sendDataChunk(chunk: ByteArray) {
        val conn = connection ?: return
        val bytes = SppV2.dataPacket(SppV2.Channel.Data, conn.nextSequence(), chunk) { it }
        conn.write(bytes)
    }

    private fun disconnect(userInitiated: Boolean = true) {
        userRequestedDisconnect = userInitiated
        reconnectHandler.removeCallbacks(reconnectRunnable)
        connection?.disconnect()
        connection = null
        auth = null
        isAuthenticated.value = false
        dataPacketCount = 0
        dataPacketWindowStartMs = 0L
        callShowingOnWatch = false
        status.value = "Đã ngắt kết nối"
        updateForeground("Đã ngắt kết nối")
    }

    override fun onDestroy() {
        serviceStopping = true
        callReceiver?.let {
            try {
                unregisterReceiver(it)
            } catch (_: Exception) {
            }
            callReceiver = null
        }
        callShowingOnWatch = false
        disconnect(userInitiated = true)
        super.onDestroy()
    }

    // ---- Thông báo: điện thoại -> đồng hồ (XiaomiNotificationService.java) ----

    /**
     * Gửi 1 thông báo lên đồng hồ: Command type 7 subtype 0, bọc
     * Notification > Notification2 > Notification3 {package, appName, title,
     * body, timestamp "yyyyMMdd'T'HHmmss", id, key, openOnPhone}.
     * Chỉ gửi khi đã xác thực.
     */
    private fun sendNotificationToWatch(
        id: Int,
        pkg: String,
        appName: String,
        title: String,
        body: String,
        key: String?,
        whenMs: Long,
        contentIntent: PendingIntent? = null
    ) {
        if (!isAuthenticated.value) {
            log("Chưa xác thực — bỏ qua thông báo từ ${appName.ifEmpty { pkg }}")
            return
        }
        // Lưu lại để "Mở trên điện thoại" mở đúng thông báo gốc (key
        // "package|id" vì id chỉ duy nhất trong từng app).
        val mapKey = "$pkg|$id"
        notificationPackages[mapKey] = pkg
        if (contentIntent != null) notificationIntents[mapKey] = contentIntent
        persistNotificationMapping(pkg, id)
        iconHandler.onNotificationSent(pkg)
        val timestamp = SimpleDateFormat("yyyyMMdd'T'HHmmss", Locale.ROOT).format(Date(whenMs))
        val notification3 = XiaomiProto.Notification3.newBuilder()
            .setId(id)
            .setUnknown4("")
            .setTimestamp(timestamp)
            .setPackage(pkg)
            .setTitle(title.ifEmpty { appName })
            .setBody(body)
            .setAppName(appName.ifEmpty { "UNKNOWN" })
        if (key != null) {
            notification3.setKey(key)
            notification3.setOpenOnPhone(true)
        }
        val cmd = XiaomiProto.Command.newBuilder()
            .setType(7)
            .setSubtype(0) // CMD_NOTIFICATION_SEND
            .setNotification(
                XiaomiProto.Notification.newBuilder()
                    .setNotification2(
                        XiaomiProto.Notification2.newBuilder()
                            .setNotification3(notification3)
                    )
            )
            .build()
        sendProtobuf(cmd)
        log("Đã gửi thông báo lên đồng hồ: $appName — $title")
    }

    /**
     * Bấm "Mở trên điện thoại" trên đồng hồ (type 7 subtype 8,
     * CMD_OPEN_ON_PHONE) — mở đúng app có thông báo (vd Zalo):
     *   - Máy khóa: thông báo toàn màn hình để hệ thống mở sau khi mở khóa.
     *   - Máy không khóa: mở app bằng launch intent trước (chắc chắn nhảy
     *     sang app), rồi gửi tiếp contentIntent để vào đúng đoạn chat.
     * Sau 1,5 giây mà app mình vẫn ở phía trước thì cú nhảy đã không xảy
     * ra — ghi log rõ và gửi thông báo toàn màn hình để bấm vào mở tay.
     */
    private fun handleOpenOnPhone(nid: XiaomiProto.NotificationId) {
        val watchPkg = nid.`package`
        val id = nid.id
        log("Đồng hồ bấm 'Mở trên điện thoại' (${watchPkg.ifEmpty { "?" }} #$id)")
        // Bật sáng màn hình trước khi mở: lúc bấm trên đồng hồ, điện thoại
        // thường đang tắt màn hình trong túi; gửi PendingIntent lúc đó thì
        // hệ thống chặn mở app từ nền trong im lặng — pi.send() không ném
        // lỗi nên log cũ báo "đã mở" dù thực tế không mở gì (02/12/2026).
        wakeScreenForOpen()
        val fullPkg = resolveFullPackage(watchPkg, id)
        log("Đã khớp app: ${fullPkg.ifEmpty { "?" }} (đồng hồ gửi: ${watchPkg.ifEmpty { "?" }} #$id)")
        // Lấy PendingIntent mở đúng app/thông báo gốc: thông báo đang hoạt
        // động trước, rồi tới PendingIntent đã lưu, cuối cùng là mở app gốc.
        val pi = resolveOpenIntent(fullPkg, id)
        if (pi == null) {
            log("Không còn thông báo gốc để mở (đã tắt hoặc app khởi động lại) — mở app thay thế")
            openAppOnPhone(fullPkg)
            return
        }
        val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        if (km?.isKeyguardLocked == true) {
            // Máy đang khóa: mở trực tiếp từ nền sẽ bị chặn trong im lặng.
            // Dùng thông báo toàn màn hình để hệ thống tự mở app sau khi
            // user mở khóa (cần quyền "Thông báo toàn màn hình" trên
            // Android 14+ — bật bằng nút trong app).
            postFullScreenOpen(pi, fullPkg)
            return
        }
        // Máy không khóa: mở app gốc trước bằng launch intent — đây là cái
        // user cần ("nhảy qua app có thông báo", vd Zalo), và là cách chắc
        // chắn nhất khi app companion đang mở trên điện thoại. contentIntent
        // gửi từ service có lúc bị chặn trong im lặng nên chỉ dùng để vào
        // đúng đoạn chat sau đó, không dựa vào mỗi nó (02/12/2026).
        val appName = appLabel(fullPkg)
        val launch = try {
            if (fullPkg.isNotEmpty()) packageManager.getLaunchIntentForPackage(fullPkg) else null
        } catch (_: Exception) {
            null
        }
        if (launch == null) {
            // Không có launch intent: thử contentIntent trực tiếp như cũ.
            try {
                pi.send()
                log("Đã mở thông báo gốc trên điện thoại")
            } catch (e: PendingIntent.CanceledException) {
                log("Thông báo gốc đã hết hạn — mở app thay thế")
                openAppOnPhone(fullPkg)
            } catch (e: Exception) {
                log("Mở thông báo gốc lỗi (${e.javaClass.simpleName}) — mở app thay thế")
                openAppOnPhone(fullPkg)
            }
            return
        }
        try {
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(launch)
            log("Đã mở $appName trên điện thoại")
        } catch (e: Exception) {
            log("Mở app $appName lỗi (${e.javaClass.simpleName}) — thử mở thông báo gốc")
            try {
                pi.send()
            } catch (_: Exception) {
            }
            return
        }
        // Gửi tiếp contentIntent sau 300ms để vào đúng đoạn chat (nếu nó chạy).
        Handler(Looper.getMainLooper()).postDelayed({
            try {
                pi.send()
            } catch (_: Exception) {
            }
        }, 300)
        // Kiểm chứng sau 1,5 giây: nếu app mình vẫn đang ở phía trước thì cú
        // nhảy đã không xảy ra (startActivity bị chặn trong im lặng) — báo
        // rõ và gửi thông báo toàn màn hình để bồ bấm vào mở tay.
        Handler(Looper.getMainLooper()).postDelayed({
            if (isAppInForeground) {
                log("Vẫn chưa chuyển sang được $appName — đã gửi thông báo 'Mở $appName', bồ bấm vào để mở")
                postFullScreenOpen(pi, fullPkg)
            }
        }, 1500)
    }

    /** Tên hiển thị của app (vd "Zalo") từ package. */
    private fun appLabel(pkg: String): String {
        return try {
            packageManager.getApplicationLabel(
                packageManager.getApplicationInfo(pkg, 0)
            ).toString()
        } catch (_: Exception) {
            pkg
        }
    }

    /** PendingIntent mở app/thông báo gốc: live trước, đã lưu sau, mở app cuối. */
    private fun resolveOpenIntent(pkg: String, id: Int): PendingIntent? {
        if (pkg.isEmpty()) return null
        WatchNotificationListener.getLiveContentIntent(pkg, id)?.let { return it }
        notificationIntents["$pkg|$id"]?.let { return it }
        return try {
            val launch = packageManager.getLaunchIntentForPackage(pkg) ?: return null
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            PendingIntent.getActivity(
                this, id, launch,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Máy đang khóa màn hình: gửi thông báo toàn màn hình (full-screen
     * intent) để hệ thống tự mở app sau khi user mở khóa. Android 14+ cần
     * quyền USE_FULL_SCREEN_INTENT — chưa bật thì thông báo chỉ hiện dạng
     * heads-up, bấm vào vẫn mở được app.
     */
    private fun postFullScreenOpen(pi: PendingIntent, pkg: String) {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val channelId = "open_on_phone"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId, "Mở trên điện thoại", NotificationManager.IMPORTANCE_HIGH
            )
            nm.createNotificationChannel(channel)
        }
        val appName = appLabel(pkg)
        val canFullScreen = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            nm.canUseFullScreenIntent()
        } else {
            true
        }
        val notif = NotificationCompat.Builder(this, channelId)
            .setContentTitle("Mở $appName trên điện thoại")
            .setContentText("Bấm trên đồng hồ — mở khóa để xem")
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentIntent(pi)
            .setFullScreenIntent(pi, true)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .build()
        nm.notify(9001, notif)
        // Dọn thông báo sau 15 giây nếu user không bấm (đã mở app rồi thì khỏi vướng).
        Handler(Looper.getMainLooper()).postDelayed({ nm.cancel(9001) }, 15_000)
        if (canFullScreen) {
            log("Điện thoại đang khóa — đã gửi yêu cầu mở $appName, mở khóa để xem")
        } else {
            log("Điện thoại đang khóa và chưa bật 'Thông báo toàn màn hình' — mở khóa rồi bấm vào thông báo 'Mở $appName' để mở app")
        }
    }

    /**
     * Bật sáng màn hình (nếu đang tắt) để lệnh mở app đi qua được: Android
     * chặn mở activity từ nền khi màn hình tắt mà không báo lỗi gì.
     * WakeLock có timeout 10 giây nên tự nhả, không cần giữ tay.
     */
    @Suppress("DEPRECATION")
    private fun wakeScreenForOpen() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            if (pm.isInteractive) return
            val wl = pm.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "Watch5Active:OpenOnPhone"
            )
            wl.acquire(10_000)
            // Chờ màn hình sáng hẳn rồi mới gửi lệnh mở.
            Thread.sleep(500)
        } catch (_: Exception) {
            // Không bật được màn hình thì vẫn thử mở như cũ.
        }
    }

    /**
     * Tìm package đầy đủ từ tên đồng hồ gửi (có thể bị cắt ngắn) + id:
     * map bộ nhớ trước (khớp tiền tố), rồi tới SharedPreferences (còn lại
     * sau khi service khởi động lại). Trả về tên gốc nếu không khớp được.
     */
    private fun resolveFullPackage(watchPkg: String, id: Int): String {
        val suffix = "|$id"
        if (watchPkg.isNotEmpty()) {
            notificationPackages.entries.firstOrNull { (k, _) ->
                k.endsWith(suffix) && k.substringBeforeLast("|").startsWith(watchPkg)
            }?.value?.let { return it }
            lookupPersistedPackage(watchPkg, id)?.let { return it }
            // Khớp tiền tố, bỏ qua id: bản ghi của đúng thông báo đó có thể
            // đã mất (vd user tắt thông báo trên điện thoại, hoặc service
            // khởi động lại), nhưng app thì đã từng gửi thông báo qua app
            // mình nên tên package vẫn còn trong danh sách đã biết. Trước
            // đây thiếu bước này nên chỉ những app vừa gửi thông báo xong
            // (vd Zalo) mới khớp được, app khác thì khớp hụt (02/12/2026).
            knownPackages().firstOrNull { it.startsWith(watchPkg) }?.let { return it }
        } else {
            notificationPackages.entries.firstOrNull { (k, _) -> k.endsWith(suffix) }
                ?.value?.let { return it }
            persistedNotificationEntries().firstOrNull { it.endsWith(suffix) }
                ?.substringBeforeLast("|")?.let { return it }
        }
        return watchPkg
    }

    /** Mọi package đã từng gửi thông báo qua app mình (bộ nhớ + đã lưu bền). */
    private fun knownPackages(): Set<String> =
        notificationPackages.values.toSet() +
            persistedNotificationEntries().map { it.substringBeforeLast("|") }

    private fun persistedNotificationEntries(): Set<String> =
        getSharedPreferences("notif_map", Context.MODE_PRIVATE)
            .getStringSet("entries", emptySet()) ?: emptySet()

    private fun lookupPersistedPackage(watchPkg: String, id: Int): String? {
        val suffix = "|$id"
        val entries = persistedNotificationEntries()
        entries.firstOrNull {
            it.endsWith(suffix) && it.substringBeforeLast("|").startsWith(watchPkg)
        }?.substringBeforeLast("|")?.let { return it }
        return null
    }

    private fun persistNotificationMapping(pkg: String, id: Int) {
        if (pkg.isEmpty()) return
        try {
            val prefs = getSharedPreferences("notif_map", Context.MODE_PRIVATE)
            val entries = persistedNotificationEntries().toMutableSet()
            entries.add("$pkg|$id")
            // Giữ tối đa 128 mục cho gọn
            while (entries.size > 128) entries.remove(entries.first())
            prefs.edit().putStringSet("entries", entries).apply()
        } catch (_: Exception) {
            // Lưu bền thất bại thì map bộ nhớ vẫn còn — chỉ mất sau khởi động lại
        }
    }

    private fun removeNotificationMapping(pkg: String, id: Int) {
        try {
            val prefs = getSharedPreferences("notif_map", Context.MODE_PRIVATE)
            val entries = persistedNotificationEntries().toMutableSet()
            if (entries.remove("$pkg|$id")) {
                prefs.edit().putStringSet("entries", entries).apply()
            }
        } catch (_: Exception) {
        }
    }

    /** Mở app gốc của 1 thông báo trên điện thoại (khi bấm "Mở trên điện thoại" trên đồng hồ). */
    private fun openAppOnPhone(pkg: String) {
        try {
            val intent = if (pkg.isNotEmpty()) {
                packageManager.getLaunchIntentForPackage(pkg)
            } else {
                null
            }
            if (intent != null) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(intent)
                log("Đã mở $pkg trên điện thoại")
            } else {
                // Không rõ app nào (hoặc app đó không mở được): mở lại app companion
                val self = packageManager.getLaunchIntentForPackage(packageName)?.apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                if (self != null) startActivity(self)
                log("Không mở được app ${pkg.ifEmpty { "?" }} — đã mở lại Watch 5 Active")
            }
        } catch (e: SecurityException) {
            // Điện thoại đang khóa / hệ thống chặn mở app từ nền
            log("Hệ thống chặn mở app lúc này (máy đang khóa?) — mở khóa điện thoại rồi bấm lại trên đồng hồ")
        } catch (e: Exception) {
            log("Mở app trên điện thoại lỗi: ${e.message}")
        }
    }

    /** Báo đồng hồ tắt 1 thông báo (type 7 subtype 1). */
    private fun deleteNotificationOnWatch(id: Int, pkg: String, key: String?) {
        notificationIntents.remove("$pkg|$id")
        notificationPackages.remove("$pkg|$id")
        removeNotificationMapping(pkg, id)
        if (!isAuthenticated.value) return
        val notificationId = XiaomiProto.NotificationId.newBuilder()
            .setId(id)
            .setPackage(pkg)
        if (key != null) notificationId.setKey(key)
        val cmd = XiaomiProto.Command.newBuilder()
            .setType(7)
            .setSubtype(1) // CMD_NOTIFICATION_DISMISS
            .setNotification(
                XiaomiProto.Notification.newBuilder()
                    .setNotificationDismiss(
                        XiaomiProto.NotificationDismiss.newBuilder()
                            .addNotificationId(notificationId)
                    )
            )
            .build()
        sendProtobuf(cmd)
        log("Đã báo đồng hồ tắt thông báo #$id")
    }

    // ---- Cuộc gọi đến hiện lên đồng hồ (XiaomiNotificationService.java) ----

    /**
     * Trạng thái cuộc gọi đổi (từ CallHandler): RINGING thì hiện cuộc gọi
     * lên đồng hồ, OFFHOOK (nghe máy trên điện thoại) / IDLE (kết thúc,
     * nhỡ) thì tắt màn hình cuộc gọi trên đồng hồ.
     */
    private fun onPhoneStateChanged(state: String, number: String?) {
        when (state) {
            TelephonyManager.EXTRA_STATE_RINGING -> {
                if (!CallHandler.hasCallPermission(this)) {
                    if (!callPermissionWarned) {
                        callPermissionWarned = true
                        log("Chưa cấp quyền điện thoại cho app nên cuộc gọi đến sẽ không hiện lên đồng hồ — bật quyền trong Cài đặt")
                    }
                    return
                }
                if (callShowingOnWatch) return // đã hiện rồi, khỏi gửi lại
                // Tra tên người gọi trên thread nền (theo mẫu Thread trong service này).
                Thread {
                    val name = number?.takeIf { it.isNotEmpty() }
                        ?.let { CallHandler.lookupCallerName(this, it) }
                    sendCallToWatch(number, name)
                }.start()
            }
            TelephonyManager.EXTRA_STATE_OFFHOOK,
            TelephonyManager.EXTRA_STATE_IDLE -> {
                if (callShowingOnWatch) {
                    callShowingOnWatch = false
                    dismissCallOnWatch()
                }
            }
        }
    }

    /**
     * Gửi cuộc gọi đến lên đồng hồ: Command type 7 subtype 0, bọc
     * Notification3 {id=0, isCall=true, repliesAllowed=false,
     * package/appName="phone", title=tên người gọi (hoặc "?"),
     * body=số điện thoại (hoặc "?")}. Chỉ gửi khi đã xác thực.
     * Cuộc gọi đi không gửi gì.
     */
    private fun sendCallToWatch(number: String?, callerName: String?) {
        if (!isAuthenticated.value) {
            log("Chưa xác thực — cuộc gọi đến sẽ không hiện lên đồng hồ")
            return
        }
        val timestamp = SimpleDateFormat("yyyyMMdd'T'HHmmss", Locale.ROOT)
            .format(Date(System.currentTimeMillis()))
        val notification3 = XiaomiProto.Notification3.newBuilder()
            .setId(0)
            .setUnknown4("")
            .setIsCall(true)
            .setRepliesAllowed(false)
            .setPackage("phone")
            .setAppName("phone")
            .setTitle(callerName?.ifEmpty { null } ?: "?")
            .setBody(number?.ifEmpty { null } ?: "?")
            .setTimestamp(timestamp)
            .build()
        val cmd = XiaomiProto.Command.newBuilder()
            .setType(7)
            .setSubtype(0) // CMD_NOTIFICATION_SEND
            .setNotification(
                XiaomiProto.Notification.newBuilder()
                    .setNotification2(
                        XiaomiProto.Notification2.newBuilder()
                            .setNotification3(notification3)
                    )
            )
            .build()
        sendProtobuf(cmd)
        callShowingOnWatch = true
        log("Cuộc gọi đến: ${callerName ?: number ?: "?"} — đã hiện lên đồng hồ")
    }

    /** Tắt màn hình cuộc gọi trên đồng hồ (type 7 subtype 1, id=0, package="phone"). */
    private fun dismissCallOnWatch() {
        if (!isAuthenticated.value) return
        val notificationId = XiaomiProto.NotificationId.newBuilder()
            .setId(0)
            .setPackage("phone")
            .build()
        val cmd = XiaomiProto.Command.newBuilder()
            .setType(7)
            .setSubtype(1) // CMD_NOTIFICATION_DISMISS
            .setNotification(
                XiaomiProto.Notification.newBuilder()
                    .setNotificationDismiss(
                        XiaomiProto.NotificationDismiss.newBuilder()
                            .addNotificationId(notificationId)
                    )
            )
            .build()
        sendProtobuf(cmd)
        log("Cuộc gọi đã kết thúc — đã tắt màn hình cuộc gọi trên đồng hồ")
    }

    // ---- Hoạt động: đồng bộ file từ đồng hồ (XiaomiHealthService.java) ----

    /** Hỏi đồng hồ danh sách file hoạt động hôm nay (type 8 subtype 1). */
    fun fetchActivityToday() {
        if (!isAuthenticated.value) {
            log("Chưa xác thực — chưa đồng bộ hoạt động được")
            return
        }
        sendProtobuf(
            XiaomiProto.Command.newBuilder().setType(8).setSubtype(1)
                .setHealth(
                    XiaomiProto.Health.newBuilder().setActivitySyncRequestToday(
                        XiaomiProto.ActivitySyncRequestToday.newBuilder().setUnknown1(0)
                    )
                ).build()
        )
        log("Đang hỏi đồng hồ danh sách file hoạt động hôm nay…")
    }

    /** Đồng hồ trả về các fileId (mỗi cái 7 byte) — xin từng file một. */
    private fun handleActivityFetchResponse(recordIds: ByteArray) {
        if (recordIds.isEmpty()) {
            log("Đồng hồ báo không có file hoạt động mới")
            return
        }
        if (recordIds.size % 7 != 0) {
            log("Danh sách file hoạt động dài ${recordIds.size} byte, không chia hết cho 7 — bỏ qua")
            return
        }
        var offset = 0
        var count = 0
        while (offset < recordIds.size) {
            pendingFileIds.addLast(recordIds.copyOfRange(offset, offset + 7))
            offset += 7
            count++
        }
        log("Đồng hồ báo có $count file hoạt động — đang tải…")
        requestNextActivityFile()
    }

    private fun requestNextActivityFile() {
        if (!isAuthenticated.value) return
        val id = pendingFileIds.pollFirst() ?: return
        fetchingFileId = id
        log("Đang xin file hoạt động: ${XiaomiActivityFileId.from(id)}")
        sendProtobuf(
            XiaomiProto.Command.newBuilder().setType(8).setSubtype(3)
                .setHealth(
                    XiaomiProto.Health.newBuilder()
                        .setActivityRequestFileIds(ByteString.copyFrom(id))
                ).build()
        )
    }

    /** File đã gom đủ chunk + parse xong — cập nhật UI, ack, xin file tiếp. */
    private fun onActivityResult(result: ActivityResult) {
        when (result) {
            is ActivityResult.DailySummary -> {
                activitySummary.value =
                    "Hoạt động ${formatDate(result.date)}: ${result.steps} bước • " +
                        "${result.calories} kcal • nhịp tim TB ${result.hrAvg} " +
                        "(nghỉ ${result.hrResting}, cao ${result.hrMax})"
                lastActivitySync.value = "Đồng bộ lúc ${timeNow()}"
                log(
                    "Tóm tắt ngày ${formatDate(result.date)}: ${result.steps} bước, " +
                        "${result.calories} kcal, nhịp tim TB ${result.hrAvg}"
                )
                if (isToday(result.date)) steps.value = result.steps
            }
            is ActivityResult.DailyDetails -> {
                val hrPart = result.avgHr?.let { " • nhịp tim TB $it (cao ${result.maxHr})" } ?: ""
                activitySummary.value =
                    "Chi tiết ${formatDate(result.date)}: ${result.minutes} phút • " +
                        "${result.totalSteps} bước$hrPart"
                lastActivitySync.value = "Đồng bộ lúc ${timeNow()}"
                log(
                    "Chi tiết ngày ${formatDate(result.date)}: ${result.minutes} phút, " +
                        "${result.totalSteps} bước$hrPart"
                )
                if (isToday(result.date)) steps.value = result.totalSteps
            }
            is ActivityResult.Unsupported -> {
                log("File hoạt động ${result.fileId} chưa có parser — chỉ ghi nhận đã nhận (${result.size} byte)")
            }
        }
        // Ack file vừa nhận (subtype 5) rồi xin file tiếp theo trong hàng đợi
        val doneId = fetchingFileId
        fetchingFileId = null
        if (doneId != null) {
            sendProtobuf(
                XiaomiProto.Command.newBuilder().setType(8).setSubtype(5)
                    .setHealth(
                        XiaomiProto.Health.newBuilder()
                            .setActivitySyncAckFileIds(ByteString.copyFrom(doneId))
                    ).build()
            )
        }
        requestNextActivityFile()
    }

    // ---- Thời tiết: đồng hồ hỏi -> trả Open-Meteo (XiaomiWeatherService.java) ----

    private fun requestWeather(manual: Boolean) {
        if (!isAuthenticated.value) {
            log("Chưa xác thực — chưa gửi được thời tiết")
            return
        }
        log(
            if (manual) "Đang lấy thời tiết để gửi lên đồng hồ…"
            else "Đồng hồ hỏi thời tiết — đang lấy dữ liệu Open-Meteo…"
        )
        weatherStatus.value = "Đang lấy thời tiết…"
        Thread {
            val data = try {
                WeatherFetcher(this, ::onLog).fetch()
            } catch (e: Exception) {
                log("Lấy thời tiết lỗi: ${e.javaClass.simpleName}: ${e.message}")
                null
            }
            if (data == null) {
                weatherStatus.value = "Không lấy được thời tiết (kiểm tra mạng / quyền vị trí)"
                log("Không lấy được thời tiết — kiểm tra mạng và quyền vị trí.")
                return@Thread
            }
            try {
                sendProtobuf(buildCurrentWeatherCommand(data))
                sendProtobuf(buildDailyForecastCommand(data))
                weatherStatus.value =
                    "${data.locationName}: ${data.temperatureC}°C, " +
                        "${wmoDescription(data.conditionWmo)} — cập nhật ${timeNow()}"
                log(
                    "Đã gửi thời tiết lên đồng hồ: ${data.locationName} " +
                        "${data.temperatureC}°C, ${wmoDescription(data.conditionWmo)}"
                )
            } catch (e: Exception) {
                log("Gửi thời tiết lỗi: ${e.message}")
            }
        }.start()
    }

    /**
     * Gửi danh sách vị trí thời tiết (type 10).
     * [subtype] = 5 (CMD_GET_LOCATIONS) để trả lời khi đồng hồ hỏi (mở app
     * thời tiết thì hỏi danh sách vị trí trước); = 6 (CMD_SET_LOCATIONS)
     * để điện thoại chủ động đặt danh sách — dùng sau khi xác thực vì
     * đồng hồ có thể không hề hỏi subtype 5 mà vẫn báo "bật cập nhật
     * thời tiết". Theo XiaomiWeatherService.java (Gadgetbridge master):
     * CMD_GET_LOCATIONS = 5, CMD_SET_LOCATIONS = 6; phía đồng hồ trả lời
     * yêu cầu subtype 5 cũng bằng subtype 5 kèm locations
     * (onWeatherLocationsReceived đọc cmd.getWeather().getLocations()).
     * Proto xiaomi.proto:745 cũng ghi locations = "response to 10, 5
     * (get location list)". Chỉ có 1 vị trí: tên vị trí lần lấy thời
     * tiết trước, chưa có thì Cà Mau.
     */
    private fun sendWeatherLocations(subtype: Int = 5) {
        if (!isAuthenticated.value) {
            log("Chưa xác thực — chưa gửi được danh sách vị trí thời tiết")
            return
        }
        val name = WeatherFetcher(this, ::onLog).cachedLocationName() ?: "Cà Mau"
        val locations = XiaomiProto.WeatherLocations.newBuilder()
            .addLocation(
                XiaomiProto.WeatherLocation.newBuilder()
                    .setCode(locationKeyFor(name))
                    .setName(name)
            ).build()
        sendProtobuf(
            XiaomiProto.Command.newBuilder()
                .setType(10)
                .setSubtype(subtype)
                .setWeather(XiaomiProto.Weather.newBuilder().setLocations(locations))
                .build()
        )
        log(
            if (subtype == 6) "Đã gửi danh sách vị trí thời tiết (chủ động, subtype 6): $name"
            else "Đã gửi danh sách vị trí thời tiết (1 vị trí: $name)"
        )
    }

    private fun weatherMetadata(data: WeatherData): XiaomiProto.WeatherMetadata {
        // Gadgetbridge dùng key giả "accu:<hash>" vì Open-Meteo không có key
        val locationKey = locationKeyFor(data.locationName)
        return XiaomiProto.WeatherMetadata.newBuilder()
            .setPublicationTimestamp(formatIsoWithOffset(System.currentTimeMillis()))
            .setCityName("")
            .setLocationName(data.locationName)
            .setLocationKey(locationKey)
            .setIsCurrentLocation(true)
            .build()
    }

    private fun unitValue(value: Int, unit: String): XiaomiProto.WeatherUnitValue =
        XiaomiProto.WeatherUnitValue.newBuilder().setUnit(unit).setValue(value).build()

    /** Command type 10 subtype 0 — thời tiết hiện tại. */
    private fun buildCurrentWeatherCommand(data: WeatherData): XiaomiProto.Command {
        val current = XiaomiProto.WeatherCurrent.newBuilder()
            .setMetadata(weatherMetadata(data))
            .setWeatherCondition(wmoToXiaomi(data.conditionWmo))
            .setTemperature(unitValue(data.temperatureC, "℃"))
            .setHumidity(unitValue(data.humidity, "%"))
            // Gadgetbridge: value = Beaufort, unit = hướng gió (độ)
            .setWind(unitValue(kmhToBeaufort(data.windKmh), data.windDirectionDeg.toString()))
            .setAqi(unitValue(0, "Unknown"))
            .setWarning(XiaomiProto.WeatherWarnings.newBuilder())
            .setPressure(data.pressureHpa.toFloat() * 100f)
        return XiaomiProto.Command.newBuilder()
            .setType(10)
            .setSubtype(0)
            .setWeather(XiaomiProto.Weather.newBuilder().setCurrent(current))
            .build()
    }

    /** Command type 10 subtype 1 — dự báo ngày (tối đa 6 ngày). */
    private fun buildDailyForecastCommand(data: WeatherData): XiaomiProto.Command {
        val entries = XiaomiProto.ForecastEntries.newBuilder()
        for (day in data.daily) {
            val condition = wmoToXiaomi(day.conditionWmo)
            entries.addEntry(
                XiaomiProto.ForecastEntry.newBuilder()
                    .setAqi(unitValue(0, "Unknown"))
                    .setConditionRange(
                        XiaomiProto.WeatherRange.newBuilder().setFrom(condition).setTo(condition)
                    )
                    .setTemperatureRange(
                        XiaomiProto.WeatherRange.newBuilder().setFrom(day.minC).setTo(day.maxC)
                    )
                    .setTemperatureSymbol("℃")
                    .setSunriseSunset(
                        XiaomiProto.WeatherSunriseSunset.newBuilder()
                            .setSunrise(day.sunriseIso)
                            .setSunset(day.sunsetIso)
                    )
            )
        }
        val forecast = XiaomiProto.WeatherForecast.newBuilder()
            .setMetadata(weatherMetadata(data))
            .setEntries(entries)
        return XiaomiProto.Command.newBuilder()
            .setType(10)
            .setSubtype(1)
            .setWeather(XiaomiProto.Weather.newBuilder().setForecast(forecast))
            .build()
    }

    private fun formatDate(date: Date): String =
        SimpleDateFormat("dd/MM/yyyy", Locale.getDefault()).format(date)

    private fun timeNow(): String =
        SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())

    private fun isToday(date: Date): Boolean {
        val now = Calendar.getInstance()
        val cal = Calendar.getInstance().apply { time = date }
        return now.get(Calendar.YEAR) == cal.get(Calendar.YEAR) &&
            now.get(Calendar.DAY_OF_YEAR) == cal.get(Calendar.DAY_OF_YEAR)
    }
}
