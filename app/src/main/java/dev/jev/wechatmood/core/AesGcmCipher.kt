package dev.jev.wechatmood.core

import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** The snapshot cache's AES/GCM format, shared by both UID-local credential stores. */
internal class AesGcmCipher(private val key: () -> SecretKey) {
    fun seal(plain: ByteArray): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        return Base64.getEncoder().encodeToString(cipher.iv + cipher.doFinal(plain))
    }

    fun unseal(sealed: String): ByteArray {
        val bytes = Base64.getDecoder().decode(sealed)
        require(bytes.size >= IV_BYTES + TAG_BITS / 8) { "Invalid encrypted payload" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(TAG_BITS, bytes.copyOfRange(0, IV_BYTES)))
        return cipher.doFinal(bytes.copyOfRange(IV_BYTES, bytes.size))
    }

    private companion object {
        const val TAG_BITS = 128
        const val IV_BYTES = 12
    }
}
