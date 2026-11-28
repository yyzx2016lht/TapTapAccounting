package com.taostudio.tapaccounting.data.sync

import org.junit.Assert.*
import org.junit.Test
import java.security.SecureRandom

class SharedLedgerCryptoTest {
    @Test fun `encrypt decrypt round trip`() {
        val key = SharedLedgerCrypto.generateKey(SecureRandom(byteArrayOf(1, 2, 3)))
        assertEquals(32, key.size)
        val plain = "hello shared ledger".toByteArray()
        val enc = SharedLedgerCrypto.encrypt(plain, key)
        assertTrue(SharedLedgerCrypto.isEncrypted(enc))
        assertFalse(SharedLedgerCrypto.isEncrypted(plain))
        assertArrayEquals(plain, SharedLedgerCrypto.decrypt(enc, key))
    }

    @Test fun `wrong key fails`() {
        val key = ByteArray(32) { it.toByte() }
        val other = ByteArray(32) { (it + 1).toByte() }
        val enc = SharedLedgerCrypto.encrypt("secret".toByteArray(), key)
        assertThrows(Exception::class.java) { SharedLedgerCrypto.decrypt(enc, other) }
    }

    @Test fun `tampered ciphertext or aad fails`() {
        val key = SharedLedgerCrypto.generateKey()
        val aad = "aad".toByteArray()
        val enc = SharedLedgerCrypto.encrypt("data".toByteArray(), key, aad)
        val tampered = enc.copyOf().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }
        assertThrows(Exception::class.java) { SharedLedgerCrypto.decrypt(tampered, key, aad) }
        assertThrows(Exception::class.java) { SharedLedgerCrypto.decrypt(enc, key, "other".toByteArray()) }
    }

    @Test fun `base64 round trip`() {
        val key = SharedLedgerCrypto.generateKey()
        val s = SharedLedgerCrypto.encodeKeyBase64(key)
        assertArrayEquals(key, SharedLedgerCrypto.decodeKeyBase64(s))
        assertThrows(IllegalArgumentException::class.java) { SharedLedgerCrypto.decodeKeyBase64("!!!") }
    }
}
