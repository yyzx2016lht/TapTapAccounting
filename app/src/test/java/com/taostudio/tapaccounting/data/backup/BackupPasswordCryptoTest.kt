package com.taostudio.tapaccounting.data.backup

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

class BackupPasswordCryptoTest {
    private val parameters = BackupPasswordKdfParameters(
        salt = ByteArray(BackupPasswordCrypto.SALT_BYTES) { it.toByte() },
        iterations = BackupPasswordCrypto.MIN_ITERATIONS
    )

    @Test
    fun `same PIN and parameters derive the same 256 bit key`() {
        val first = BackupPasswordCrypto.derive("12345678", parameters)
        val second = BackupPasswordCrypto.derive("12345678", parameters)

        assertArrayEquals(first, second)
        assertEquals(BackupPasswordCrypto.KEY_BYTES, first.size)
    }

    @Test
    fun `Android compatible implementation matches standard PBKDF2 SHA256`() {
        val expected = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(
                PBEKeySpec(
                    "12345678".toCharArray(),
                    parameters.salt,
                    parameters.iterations,
                    BackupPasswordCrypto.KEY_BYTES * 8
                )
            )
            .encoded

        assertArrayEquals(expected, BackupPasswordCrypto.derive("12345678", parameters))
    }

    @Test
    fun `different PIN produces a different key`() {
        val first = BackupPasswordCrypto.derive("12345678", parameters)
        val second = BackupPasswordCrypto.derive("87654321", parameters)

        assertFalse(first.contentEquals(second))
    }

    @Test
    fun `legacy 8 to 12 digit numeric passwords remain valid`() {
        listOf("12345678", "123456789012", "00000000", "9876543210").forEach { pin ->
            BackupPasswordCrypto.requireValidPin(pin)
            assertEquals(BackupPasswordCrypto.KEY_BYTES, BackupPasswordCrypto.derive(pin, parameters).size)
        }
    }

    @Test
    fun `alphanumeric and symbol passwords derive 32 byte keys`() {
        listOf("Abc12345", "aB3!xY9#qW2e", "Passw0rd!2024", "12345678abcdEFGH!@#\$%^&*12").forEach { password ->
            BackupPasswordCrypto.requireValidPin(password)
            assertEquals(BackupPasswordCrypto.KEY_BYTES, BackupPasswordCrypto.derive(password, parameters).size)
        }
    }

    @Test
    fun `too short and too long passwords are rejected`() {
        listOf("1234567", "Abc123!", "a".repeat(7), "a".repeat(33), "1".repeat(33)).forEach { invalid ->
            assertThrows(IllegalArgumentException::class.java) {
                BackupPasswordCrypto.requireValidPin(invalid)
            }
        }
    }

    @Test
    fun `passwords with whitespace are rejected`() {
        listOf("1234 5678", "Abc 12345", "12345678 ", " 12345678", "Abc\t12345", "Abc\n12345", "ab cd 12\$!").forEach { invalid ->
            assertThrows(IllegalArgumentException::class.java) {
                BackupPasswordCrypto.requireValidPin(invalid)
            }
        }
    }

    @Test
    fun `non ASCII passwords are rejected`() {
        listOf("密码12345678", "pässwörd12", "abc123😀45", "１２３４５６７８").forEach { invalid ->
            assertThrows(IllegalArgumentException::class.java) {
                BackupPasswordCrypto.requireValidPin(invalid)
            }
        }
    }
}
