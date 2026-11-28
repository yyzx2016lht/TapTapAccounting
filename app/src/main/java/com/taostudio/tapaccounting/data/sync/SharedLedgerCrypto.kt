package com.taostudio.tapaccounting.data.sync

import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** 共享账本端到端加密：AES-256-GCM，MAGIC + nonce(12B) + ciphertextWithTag。纯 JVM 可测。 */
object SharedLedgerCrypto {
    const val KEY_BYTES = 32
    private val MAGIC = "FLSE1".toByteArray(Charsets.US_ASCII)
    private const val NONCE_BYTES = 12
    private const val GCM_TAG_BITS = 128

    fun generateKey(random: SecureRandom = SecureRandom()): ByteArray {
        val key = ByteArray(KEY_BYTES)
        random.nextBytes(key)
        return key
    }

    fun isEncrypted(data: ByteArray): Boolean {
        if (data.size < MAGIC.size + NONCE_BYTES + 16) return false
        return data.copyOfRange(0, MAGIC.size).contentEquals(MAGIC)
    }

    fun encrypt(plaintext: ByteArray, key: ByteArray, aad: ByteArray = ByteArray(0), random: SecureRandom = SecureRandom()): ByteArray {
        require(key.size == KEY_BYTES) { "密钥长度无效" }
        val nonce = ByteArray(NONCE_BYTES).also(random::nextBytes)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(GCM_TAG_BITS, nonce))
        if (aad.isNotEmpty()) cipher.updateAAD(aad)
        val cipherText = cipher.doFinal(plaintext)
        return MAGIC + nonce + cipherText
    }

    fun decrypt(data: ByteArray, key: ByteArray, aad: ByteArray = ByteArray(0)): ByteArray {
        require(key.size == KEY_BYTES) { "密钥长度无效" }
        require(isEncrypted(data)) { "数据不是加密账本格式" }
        val nonce = data.copyOfRange(MAGIC.size, MAGIC.size + NONCE_BYTES)
        val cipherText = data.copyOfRange(MAGIC.size + NONCE_BYTES, data.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(GCM_TAG_BITS, nonce))
        if (aad.isNotEmpty()) cipher.updateAAD(aad)
        return cipher.doFinal(cipherText)
    }

    fun encodeKeyBase64(key: ByteArray): String {
        require(key.size == KEY_BYTES) { "密钥长度无效" }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(key)
    }

    fun decodeKeyBase64(raw: String): ByteArray {
        val bytes = try {
            Base64.getUrlDecoder().decode(raw.trim())
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException("账本密钥格式无效", e)
        }
        require(bytes.size == KEY_BYTES) { "账本密钥长度无效" }
        return bytes
    }
}
