package com.taostudio.tapaccounting.data.backup

import android.content.Context
import java.security.MessageDigest

/**
 * 备份侧与共享账本侧共用的 WebDAV 429/503 全局冷却状态。
 *
 * 与 [com.taostudio.tapaccounting.data.sync.SharedSyncEngine] 共用同一个
 * SharedPreferences（"shared_sync"）与同一 key 前缀，确保两条链路互相可见。
 */
object WebDavCooldownStore {
    private const val PREFS = "shared_sync"
    private const val PREFIX = "webdav_cooldown_until_"

    internal fun cooldownKey(baseUrl: String, username: String): String {
        val raw = "${baseUrl.trim().lowercase()}|${username.trim().lowercase()}"
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray())
        val hex = digest.take(8).joinToString("") { "%02x".format(it.toInt() and 0xff) }
        return "$PREFIX$hex"
    }

    fun cooldownDurationMillis(statusCode: Int, retryAfterMillis: Long?): Long? {
        val fallback = when (statusCode) {
            429 -> 20 * 60_000L
            503 -> 15 * 60_000L
            else -> return null
        }
        return (retryAfterMillis ?: fallback).coerceIn(5_000L, 30 * 60_000L)
    }

    fun formatCooldownMessage(remainingMillis: Long): String {
        val seconds = ((remainingMillis + 999L) / 1_000L).coerceAtLeast(1L)
        return if (seconds >= 60L) {
            val minutes = (seconds + 59L) / 60L
            "云端正在冷却，请 $minutes 分钟后再试"
        } else {
            "云端正在冷却，请 $seconds 秒后再试"
        }
    }

    fun remainingMillis(
        context: Context,
        baseUrl: String,
        username: String,
        now: Long = System.currentTimeMillis()
    ): Long {
        val until = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getLong(cooldownKey(baseUrl, username), 0L)
        return (until - now).coerceAtLeast(0L)
    }

    fun throwIfCoolingDown(
        context: Context,
        baseUrl: String,
        username: String,
        now: Long = System.currentTimeMillis()
    ) {
        val remaining = remainingMillis(context, baseUrl, username, now)
        if (remaining > 0L) throw IllegalStateException(formatCooldownMessage(remaining))
    }

    fun record(
        context: Context,
        baseUrl: String,
        username: String,
        statusCode: Int,
        retryAfterMillis: Long?,
        now: Long = System.currentTimeMillis()
    ) {
        val duration = cooldownDurationMillis(statusCode, retryAfterMillis) ?: return
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putLong(cooldownKey(baseUrl, username), now + duration)
            .apply()
    }

    fun clear(context: Context, baseUrl: String, username: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove(cooldownKey(baseUrl, username))
            .apply()
    }
}
