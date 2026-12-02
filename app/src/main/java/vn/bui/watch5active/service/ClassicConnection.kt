package vn.bui.watch5active.service

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import vn.bui.watch5active.protocol.SppV2

/**
 * Kết nối Bluetooth Classic (SPP/RFCOMM) tới Redmi Watch 5 Active.
 *
 * Điểm mấu chốt mà Gadgetbridge đã xác nhận (RedmiWatch5ActiveCoordinator):
 *   - ConnectionType = BT_CLASSIC, KHÔNG phải BLE.
 *   - Tên Bluetooth khớp pattern: ^Redmi Watch 5 Active [0-9A-F]{4}$
 *   - UUID SPP chuẩn: 00001101-0000-1000-8000-00805F9B34FB
 *
 * Luồng sau khi mở socket: gửi SessionConfig SPPv2 -> đồng hồ trả SessionConfig
 * -> bắt đầu handshake auth (XiaomiAuth) -> các gói protobuf mới được mã hoá.
 * Đọc socket theo stream: gom byte vào buffer, dùng SppV2.fullPacketLength()
 * để tách từng gói, ACK lại gói DATA (trừ khi sau này đổi sang bulk-ack).
 */
class ClassicConnection(
    private val device: BluetoothDevice,
    private val onPacket: (SppV2.Decoded) -> Unit,
    private val onLog: (String) -> Unit,
    // Gọi khi reader thread kết thúc do MẤT kết nối (đồng hồ ra khỏi tầm,
    // tắt Bluetooth...). KHÔNG gọi khi disconnect() chủ động (running=false).
    // WatchService dùng để tự nối lại.
    private val onDisconnect: () -> Unit = {}
) {
    companion object {
        val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
        val NAME_PATTERN = Regex("^Redmi Watch 5 Active [0-9A-F]{4}$")

        fun findBondedWatch(adapter: BluetoothAdapter?): BluetoothDevice? =
            adapter?.bondedDevices?.firstOrNull { it.name?.let { n -> NAME_PATTERN.matches(n) } == true }
    }

    private var socket: BluetoothSocket? = null
    private var readerThread: Thread? = null
    private val sequence = AtomicInteger(0)
    @Volatile var running = false
        private set

    fun connect() {
        val sock = device.createRfcommSocketToServiceRecord(SPP_UUID)
        BluetoothAdapter.getDefaultAdapter()?.cancelDiscovery()
        sock.connect()
        socket = sock
        running = true
        onLog("Đã nối SPP tới ${device.name} (${device.address})")
        startReader()
        // Mở phiên SPPv2
        write(SppV2.sessionConfigPacket(0))
    }

    private fun startReader() {
        readerThread = Thread({
            val input = socket?.inputStream ?: return@Thread
            val buffer = mutableListOf<Byte>()
            val chunk = ByteArray(4096)
            var lost = false
            try {
                while (running) {
                    val n = input.read(chunk)
                    if (n <= 0) {
                        // Peer đóng socket trong khi mình không chủ động ngắt
                        if (running) lost = true
                        break
                    }
                    for (i in 0 until n) buffer.add(chunk[i])
                    while (true) {
                        val bytes = buffer.toByteArray()
                        val full = SppV2.fullPacketLength(bytes)
                        if (full < 0 || bytes.size < full) break
                        val packetBytes = bytes.copyOfRange(0, full)
                        repeat(full) { buffer.removeAt(0) }
                        val decoded = SppV2.decode(packetBytes)
                        if (decoded == null) {
                            onLog("Gói SPP lỗi CRC/preamble, bỏ qua")
                            continue
                        }
                        if (decoded is SppV2.Decoded.Data) {
                            // ACK lại gói DATA như XiaomiSppProtocolV2
                            write(SppV2.ackPacket(decoded.sequenceNumber))
                        }
                        try {
                            onPacket(decoded)
                        } catch (e: Exception) {
                            // Trước đây exception ở đây chết lặng luôn thread đọc,
                            // app kẹt không log gì thêm — giờ ghi log để thấy.
                            onLog("Lỗi xử lý gói SPP: ${e.javaClass.simpleName}: ${e.message}")
                        }
                    }
                }
            } catch (e: IOException) {
                if (running) {
                    lost = true
                    onLog("Đứt kết nối SPP: ${e.message}")
                }
            } finally {
                running = false
                if (lost) {
                    try {
                        onDisconnect()
                    } catch (e: Exception) {
                        onLog("Lỗi callback mất kết nối: ${e.message}")
                    }
                }
            }
        }, "sppv2-reader").also { it.start() }
    }

    fun nextSequence(): Int = sequence.getAndIncrement() and 0xFF

    @Synchronized
    fun write(bytes: ByteArray) {
        try {
            socket?.outputStream?.write(bytes)
            socket?.outputStream?.flush()
        } catch (e: IOException) {
            onLog("Ghi SPP lỗi: ${e.message}")
        }
    }

    fun disconnect() {
        running = false
        try { socket?.close() } catch (_: IOException) { }
        readerThread?.interrupt()
        socket = null
    }
}
