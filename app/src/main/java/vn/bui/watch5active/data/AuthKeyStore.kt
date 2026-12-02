package vn.bui.watch5active.data

import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/**
 * Lưu auth key 16 byte (32 hex) bằng EncryptedSharedPreferences.
 * Key này là bí mật của riêng user — không log, không commit, không gửi đi đâu.
 * Mất / đổi key (unpair khỏi Mi Fitness, hard reset đồng hồ) thì phải lấy lại key mới.
 */
class AuthKeyStore(context: Context) {
    private val prefs = EncryptedSharedPreferences.create(
        context,
        "watch5active_auth",
        MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
    )

    fun saveAuthKey(hex: String) {
        prefs.edit().putString("auth_key_hex", hex.trim()).apply()
    }

    fun getAuthKeyHex(): String? = prefs.getString("auth_key_hex", null)?.takeIf { it.isNotBlank() }

    fun hasAuthKey(): Boolean = getAuthKeyHex() != null

    fun clear() {
        prefs.edit().clear().apply()
    }
}
