package com.taostudio.tapaccounting.data.backup

import android.content.Context
import android.content.SharedPreferences
import com.taostudio.tapaccounting.data.crypto.KeystoreSecretBox
import com.taostudio.tapaccounting.data.crypto.SecretEnvelope

/**
 * Cloud-backup WebDAV password kept in Android Keystore-encrypted prefs.
 *
 * Historical builds stored the password in plaintext under [LEGACY_KEY_PASS].
 * [loadPassword] migrates that value on first read and never leaves plaintext behind.
 */
object CloudBackupCredentials {
    const val PREFS_NAME = "tap_cloud_backup_prefs"
    const val KEY_PASS_ENC = "webdav_pass_enc"
    const val LEGACY_KEY_PASS = "webdav_pass"

    const val KEY_WEBDAV_URL = "webdav_url"
    const val KEY_WEBDAV_USER = "webdav_user"
    const val KEY_WEBDAV_DIR = "webdav_dir"
    const val KEY_DEVICE_NAME = "device_name"

    /**
     * 历史设备名 key：备份/恢复链路（PrefsBackupSupport）仍按此 key 导入导出。
     * 读取时作为回退，写入时与 [KEY_DEVICE_NAME] 同步，避免升级后设备名丢失。
     */
    const val LEGACY_KEY_DEVICE_NAME = "webdav_device_name"

    private const val ALIAS = "flip_cloud_backup"

    fun loadConfig(context: Context): CloudWebDavConfig {
        val sp = prefs(context)
        val dir = sp.getString(KEY_WEBDAV_DIR, null)?.trim().takeUnless { it.isNullOrBlank() } ?: "TapAccount"
        val device = sp.getString(KEY_DEVICE_NAME, null)?.trim().takeUnless { it.isNullOrBlank() }
            ?: sp.getString(LEGACY_KEY_DEVICE_NAME, null)?.trim().takeUnless { it.isNullOrBlank() }
            ?: android.os.Build.MODEL?.takeIf { it.isNotBlank() }
            ?: "android"
        return CloudWebDavConfig(
            url = sp.getString(KEY_WEBDAV_URL, "")?.trim().orEmpty(),
            user = sp.getString(KEY_WEBDAV_USER, "")?.trim().orEmpty(),
            dir = dir,
            deviceName = device,
            password = loadPassword(context)
        )
    }

    fun savePassword(context: Context, password: String) {
        val editor = prefs(context).edit()
        if (password.isEmpty()) {
            editor.remove(KEY_PASS_ENC).remove(LEGACY_KEY_PASS).apply()
            return
        }
        editor
            .putString(KEY_PASS_ENC, KeystoreSecretBox.encrypt(ALIAS, password))
            .remove(LEGACY_KEY_PASS)
            .apply()
    }

    fun loadPassword(context: Context): String? {
        val sp = prefs(context)
        val encrypted = sp.getString(KEY_PASS_ENC, null)
        if (SecretEnvelope.isEncrypted(encrypted)) {
            val decrypted = KeystoreSecretBox.decrypt(ALIAS, encrypted!!)
            if (decrypted != null) return decrypted
        }
        val legacy = sp.getString(LEGACY_KEY_PASS, null)
        if (legacy.isNullOrEmpty()) return null
        // Auto-migrate plaintext left by older builds.
        savePassword(context, legacy)
        return legacy
    }

    /** Drops any leftover plaintext password without touching the encrypted copy. */
    fun clearLegacyPlaintext(context: Context) {
        prefs(context).edit().remove(LEGACY_KEY_PASS).apply()
    }

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}

data class CloudWebDavConfig(
    val url: String,
    val user: String,
    val dir: String,
    val deviceName: String,
    val password: String?
)
