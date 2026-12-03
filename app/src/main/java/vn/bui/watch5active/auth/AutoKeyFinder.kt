package vn.bui.watch5active.auth

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import androidx.documentfile.provider.DocumentFile
import java.io.BufferedReader
import java.io.File

/**
 * Tự tìm auth key (32 hex) trong file log Mi Fitness — không cần user chọn từng file.
 *
 * Android cấm app đọc lén thư mục riêng của app khác, nên chỉ có 2 đường hợp lệ:
 * (a) Thư mục user cấp 1 lần qua SAF (quyền cây được lưu lại, quét tự động mãi về sau);
 * (b) Quyền "tất cả file" (MANAGE_EXTERNAL_STORAGE, bật 1 lần trong Cài đặt) để
 * quét thẳng thư mục log của Mi Fitness + Download.
 * MediaStore KHÔNG đọc được file .log của app khác nên không dùng đường đó.
 *
 * Thứ tự trích key trong mỗi file (giống nút "Nhập key từ file" bản 0.3.2):
 * "encryptKey" -> "token" -> 32 hex đứng một mình trên 1 dòng. KHÔNG bao giờ
 * khớp "beaconKey" (khác key, cũng 32 hex).
 */
fun extractAuthKey(text: String): String? {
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

/** Kết quả tìm key: key + tên file đã tìm thấy (để báo cho user). */
data class FoundKey(val key: String, val source: String)

/** Đã quét những đâu — để ghi dòng hướng dẫn khi không tìm thấy key. */
data class KeyScanReport(
    val treeScanned: Boolean,
    val treeFileCount: Int,
    val allFilesGranted: Boolean,
    val directScanned: Boolean,
)

class AutoKeyFinder(private val context: Context) {

    companion object {
        const val PREFS_NAME = "watch5active_prefs"
        const val PREF_KEY_LOG_TREE_URI = "key_log_tree_uri"
        private const val MAX_KEY_FILE_BYTES = 8 * 1024 * 1024 // 8 MB
        private const val TREE_MAX_DEPTH = 2 // thư mục đã nhớ: quét cả thư mục con 1 cấp
        private const val MI_FITNESS_MAX_DEPTH = 3

        /** Quyền "tất cả file" chỉ có từ Android 11 (API 30). */
        fun hasAllFilesAccess(): Boolean =
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Environment.isExternalStorageManager()
    }

    private var treeFilesScanned = 0

    /**
     * Tìm key theo thứ tự: (1) thư mục log đã nhớ qua SAF, (2) quét trực tiếp
     * thư mục Mi Fitness + Download (chỉ khi đã cấp quyền tất cả file).
     * Trả về key tìm được (nếu có) kèm báo cáo đã quét những đâu.
     */
    fun findKey(): Pair<FoundKey?, KeyScanReport> {
        treeFilesScanned = 0
        val allFiles = hasAllFilesAccess()
        var treeScanned = false
        val treeUriString = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(PREF_KEY_LOG_TREE_URI, null)
        if (treeUriString != null) {
            try {
                val root = DocumentFile.fromTreeUri(context, Uri.parse(treeUriString))
                if (root != null && root.exists()) {
                    treeScanned = true
                    findInTree(root, 0)?.let {
                        return it to KeyScanReport(true, treeFilesScanned, allFiles, false)
                    }
                }
            } catch (_: Exception) {
                // Thư mục đã nhớ không mở được nữa (quyền bị thu hồi / đã xóa) — đi tiếp đường (2).
            }
        }
        var directScanned = false
        if (allFiles) {
            directScanned = true
            @Suppress("DEPRECATION")
            val miFitnessDir = File(
                Environment.getExternalStorageDirectory(),
                "Android/data/com.xiaomi.wearable/files"
            )
            findInDir(miFitnessDir, 0, MI_FITNESS_MAX_DEPTH, setOf("log"))?.let {
                return it to KeyScanReport(treeScanned, treeFilesScanned, true, true)
            }
            @Suppress("DEPRECATION")
            val downloadDir = Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_DOWNLOADS
            )
            findInDir(downloadDir, 0, 0, setOf("log", "txt"))?.let {
                return it to KeyScanReport(treeScanned, treeFilesScanned, true, true)
            }
        }
        return null to KeyScanReport(treeScanned, treeFilesScanned, allFiles, directScanned)
    }

    /** Quét thư mục SAF đã nhớ (đệ quy tối đa [TREE_MAX_DEPTH] cấp), chỉ file .log/.txt. */
    private fun findInTree(dir: DocumentFile, depth: Int): FoundKey? {
        val children = try {
            dir.listFiles()
        } catch (_: Exception) {
            null
        } ?: return null
        for (child in children) {
            try {
                if (child.isDirectory) {
                    if (depth < TREE_MAX_DEPTH) {
                        findInTree(child, depth + 1)?.let { return it }
                    }
                } else if (child.isFile) {
                    val name = child.name ?: continue
                    val lower = name.lowercase()
                    if (!lower.endsWith(".log") && !lower.endsWith(".txt")) continue
                    treeFilesScanned++
                    readUriKey(child.uri)?.let { return FoundKey(it, name) }
                }
            } catch (_: Exception) {
                // Bỏ qua file/thư mục lỗi lẻ, quét tiếp file khác.
            }
        }
        return null
    }

    /** Quét thư mục trên bộ nhớ (đệ quy tối đa [maxDepth] cấp), chỉ đuôi trong [extensions]. */
    private fun findInDir(dir: File, depth: Int, maxDepth: Int, extensions: Set<String>): FoundKey? {
        val children = try {
            dir.listFiles()
        } catch (_: Exception) {
            null
        } ?: return null
        for (child in children) {
            try {
                if (child.isDirectory) {
                    if (depth < maxDepth) {
                        findInDir(child, depth + 1, maxDepth, extensions)?.let { return it }
                    }
                } else if (child.isFile) {
                    if (child.extension.lowercase() !in extensions) continue
                    readFileKey(child)?.let { return FoundKey(it, child.name) }
                }
            } catch (_: Exception) {
                // Bỏ qua file/thư mục lỗi lẻ, quét tiếp file khác.
            }
        }
        return null
    }

    private fun readUriKey(uri: Uri): String? {
        return try {
            context.contentResolver.openInputStream(uri)?.bufferedReader()?.use {
                readCapped(it)
            }?.let(::extractAuthKey)
        } catch (_: Exception) {
            null
        }
    }

    private fun readFileKey(file: File): String? {
        return try {
            file.bufferedReader().use { readCapped(it) }.let(::extractAuthKey)
        } catch (_: Exception) {
            null
        }
    }

    /** Đọc tối đa 8 MB text (log Mi Fitness có thể vài MB). */
    private fun readCapped(reader: BufferedReader): String {
        val sb = StringBuilder()
        val buf = CharArray(8192)
        var total = 0
        while (total < MAX_KEY_FILE_BYTES) {
            val n = reader.read(buf, 0, minOf(buf.size, MAX_KEY_FILE_BYTES - total))
            if (n <= 0) break
            sb.append(buf, 0, n)
            total += n
        }
        return sb.toString()
    }
}
