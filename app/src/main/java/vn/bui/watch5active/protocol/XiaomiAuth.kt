package vn.bui.watch5active.protocol

import android.os.Build
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import nodomain.freeyourgadget.gadgetbridge.proto.xiaomi.XiaomiProto
import com.google.protobuf.ByteString
import org.bouncycastle.crypto.engines.AESEngine
import org.bouncycastle.crypto.modes.CCMBlockCipher
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.KeyParameter

/**
 * Auth Xiaomi protobuf — port logic từ Gadgetbridge XiaomiAuthService.java.
 *
 * Luồng (Command type = 1):
 *   1. Điện thoại gửi CMD_NONCE (26) kèm phone nonce 16 byte ngẫu nhiên.
 *   2. Đồng hồ trả WatchNonce (nonce + HMAC).
 *   3. Điện thoại tính khóa phiên bằng HMAC-SHA256 mở rộng với chuỗi "miwear-auth",
 *      kiểm tra HMAC của đồng hồ, rồi gửi CMD_AUTH (27) kèm AuthStep3
 *      (encryptedNonces + encryptedDeviceInfo, mã hoá AES-CCM).
 *   4. Nếu thành công, các gói protobuf/activity sau đó mã hoá AES/CTR (V2).
 *
 * Khóa bí mật = auth key 16 byte (32 ký tự hex) lấy từ Mi Fitness — xem README.
 * KHÔNG tự sinh được key này: nó do server Xiaomi cấp khi ghép nối lần đầu.
 *
 * Quirk cần giữ đúng: encryptV2/decryptV2 dùng AES/CTR/NoPadding với IV = chính key.
 */
class XiaomiAuth(private val secretKey: ByteArray) {
    init {
        require(secretKey.size == 16) { "auth key phải đúng 16 byte (32 ký tự hex)" }
    }

    companion object {
        const val COMMAND_TYPE = 1
        const val CMD_SEND_USERID = 5
        const val CMD_NONCE = 26
        const val CMD_AUTH = 27

        fun fromHex(hex: String): XiaomiAuth {
            val clean = hex.trim().removePrefix("0x").removePrefix("0X")
            require(clean.length == 32 && clean.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' }) {
                "auth key phải là 32 ký tự hex"
            }
            val bytes = ByteArray(16) { i ->
                clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
            return XiaomiAuth(bytes)
        }

        fun hmacSha256(key: ByteArray, input: ByteArray): ByteArray {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(key, "HmacSHA256"))
            return mac.doFinal(input)
        }

        /**
         * HKDF-like expansion trong Gadgetbridge: key = HMAC(phoneNonce+watchNonce, secretKey),
         * rồi mở rộng 64 byte bằng HMAC(key, "" / prev + "miwear-auth" + counter).
         * 64 byte đầu chia: decryptionKey[0..16], encryptionKey[16..32],
         * decryptionNonce[32..36], encryptionNonce[36..40].
         */
        fun computeSessionKeys(secretKey: ByteArray, phoneNonce: ByteArray, watchNonce: ByteArray): ByteArray {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(phoneNonce + watchNonce, "HmacSHA256"))
            val hmacKey = mac.doFinal(secretKey)
            mac.init(SecretKeySpec(hmacKey, "HmacSHA256"))
            val label = "miwear-auth".toByteArray()
            val output = ByteArray(64)
            var tmp = ByteArray(0)
            var counter: Byte = 1
            var i = 0
            while (i < output.size) {
                mac.update(tmp)
                mac.update(label)
                mac.update(counter)
                tmp = mac.doFinal()
                for (j in tmp.indices) {
                    if (i >= output.size) break
                    output[i++] = tmp[j]
                }
                counter++
            }
            return output
        }
    }

    var encryptionInitialized = false
        private set

    private val phoneNonce = ByteArray(16).also { SecureRandom().nextBytes(it) }
    private val encryptionKey = ByteArray(16)
    private val decryptionKey = ByteArray(16)
    private val encryptionNonce = ByteArray(4)
    private val decryptionNonce = ByteArray(4)

    fun phoneNonce(): ByteArray = phoneNonce.copyOf()

    fun buildNonceCommand(): XiaomiProto.Command {
        val auth = XiaomiProto.Auth.newBuilder()
            .setPhoneNonce(
                XiaomiProto.PhoneNonce.newBuilder()
                    .setNonce(ByteString.copyFrom(phoneNonce)).build()
            ).build()
        return XiaomiProto.Command.newBuilder()
            .setType(COMMAND_TYPE)
            .setSubtype(CMD_NONCE)
            .setAuth(auth)
            .build()
    }

    /**
     * Xử lý WatchNonce từ đồng hồ. Trả Command CMD_AUTH để gửi đi,
     * hoặc null nếu HMAC của đồng hồ không khớp (sai auth key).
     */
    fun handleWatchNonce(watchNonce: XiaomiProto.WatchNonce): XiaomiProto.Command? {
        val session = computeSessionKeys(secretKey, phoneNonce, watchNonce.nonce.toByteArray())
        session.copyInto(decryptionKey, 0, 0, 16)
        session.copyInto(encryptionKey, 0, 16, 32)
        session.copyInto(decryptionNonce, 0, 32, 36)
        session.copyInto(encryptionNonce, 0, 36, 40)

        val confirmation = hmacSha256(decryptionKey, watchNonce.nonce.toByteArray() + phoneNonce)
        if (!confirmation.contentEquals(watchNonce.hmac.toByteArray())) return null

        val deviceInfo = XiaomiProto.AuthDeviceInfo.newBuilder()
            .setUnknown1(0)
            .setPhoneApiLevel(Build.VERSION.SDK_INT.toFloat())
            .setPhoneName(Build.MODEL)
            .setUnknown3(224)
            .setRegion(java.util.Locale.getDefault().language.take(2).uppercase())
            .build()
        val encryptedNonces = hmacSha256(encryptionKey, phoneNonce + watchNonce.nonce.toByteArray())
        val encryptedDeviceInfo = encryptCcm(encryptionKey, deviceInfo.toByteArray(), 0)

        val authStep3 = XiaomiProto.AuthStep3.newBuilder()
            .setEncryptedNonces(ByteString.copyFrom(encryptedNonces))
            .setEncryptedDeviceInfo(ByteString.copyFrom(encryptedDeviceInfo))
            .build()
        val auth = XiaomiProto.Auth.newBuilder().setAuthStep3(authStep3).build()
        return XiaomiProto.Command.newBuilder()
            .setType(COMMAND_TYPE)
            .setSubtype(CMD_AUTH)
            .setAuth(auth)
            .build()
    }

    fun markAuthenticated(encrypted: Boolean) {
        encryptionInitialized = encrypted
    }

    // --- AES-CCM (auth V1 / AuthStep3) qua BouncyCastle, mac 32 bit ---
    private fun ccmCipher(forEncrypt: Boolean, key: ByteArray, macBits: Int, nonce12: ByteArray): CCMBlockCipher {
        val engine = AESEngine()
        val cipher = CCMBlockCipher(engine)
        cipher.init(forEncrypt, AEADParameters(KeyParameter(key), macBits, nonce12, null))
        return cipher
    }

    fun encryptCcm(key: ByteArray, payload: ByteArray, counter: Int): ByteArray {
        val nonce12 = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
            .put(encryptionNonce).putInt(0).putInt(counter).array()
        val cipher = ccmCipher(true, key, 32, nonce12)
        val out = ByteArray(cipher.getOutputSize(payload.size))
        val n = cipher.processBytes(payload, 0, payload.size, out, 0)
        cipher.doFinal(out, n)
        return out
    }

    // --- AES/CTR (SPPv2, kênh protobuf/activity) — IV = key, giữ đúng quirk gốc ---
    private fun ctrCrypt(mode: Int, key: ByteArray, message: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(mode, SecretKeySpec(key, "AES"), IvParameterSpec(key))
        return cipher.doFinal(message)
    }

    fun encryptV2(message: ByteArray): ByteArray =
        ctrCrypt(Cipher.ENCRYPT_MODE, encryptionKey, message)

    fun decryptV2(ciphertext: ByteArray): ByteArray =
        ctrCrypt(Cipher.DECRYPT_MODE, decryptionKey, ciphertext)
}
