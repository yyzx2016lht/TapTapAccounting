package com.taostudio.tapaccounting.data.crypto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM coverage for the “never stored” vs “stored but undecryptable” distinction.
 * Real Keystore decryption is device-bound; here the AndroidKeyStore provider is absent,
 * which is exactly the “key invalidated / unavailable” branch.
 */
class KeystoreSecretBoxTest {

    @Test
    fun `missing ciphertext is reported as empty, not as a failure`() {
        assertEquals(
            KeystoreSecretBox.DecryptResult.Empty,
            KeystoreSecretBox.decryptDetailed("flip_cloud_backup", null)
        )
        assertEquals(
            KeystoreSecretBox.DecryptResult.Empty,
            KeystoreSecretBox.decryptDetailed("flip_cloud_backup", "")
        )
    }

    @Test
    fun `malformed envelope is reported as a failure instead of empty`() {
        val result = KeystoreSecretBox.decryptDetailed(
            alias = "flip_cloud_backup",
            packed = "ks1:not-a-valid-envelope"
        )

        assertTrue(result is KeystoreSecretBox.DecryptResult.Failed)
    }

    @Test
    fun `existing ciphertext without a usable keystore key is a failure`() {
        val packed = SecretEnvelope.pack(
            iv = ByteArray(SecretEnvelope.IV_BYTES) { 1 },
            ciphertext = ByteArray(16) { 2 }
        )

        val result = KeystoreSecretBox.decryptDetailed("flip_cloud_backup", packed)

        assertTrue(result is KeystoreSecretBox.DecryptResult.Failed)
    }

    @Test
    fun `legacy decrypt keeps its previous null and empty contract`() {
        assertEquals("", KeystoreSecretBox.decrypt("flip_cloud_backup", ""))
        assertNull(KeystoreSecretBox.decrypt("flip_cloud_backup", "ks1:not-a-valid-envelope"))
    }
}
