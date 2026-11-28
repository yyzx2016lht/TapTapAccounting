package com.taostudio.tapaccounting.data.sync

import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import com.taostudio.tapaccounting.data.backup.CloudWebDavPresets
import java.io.IOException
import java.net.URLEncoder
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Collections
import java.util.concurrent.TimeUnit

internal class WebDavHttpException(
    val statusCode: Int,
    val retryAfterMillis: Long?,
    message: String
) : IOException(message)

class SharedWebDavClient(private val client: OkHttpClient = defaultClient) {
    private val json = "application/json; charset=utf-8".toMediaType()
    private val octet = "application/octet-stream".toMediaType()

    data class Config(val baseUrl: String, val username: String, val password: String)
    data class TextResource(val content: String, val etag: String?)
    data class ConditionalBytes(val bytes: ByteArray?, val etag: String?, val notModified: Boolean)
    data class ConditionalText(val content: String?, val etag: String?, val notModified: Boolean)

    fun ensureDirectory(config: Config, path: String) {
        var current = ""
        segments(path).forEach {
            current += "/$it"
            val key = "${config.baseUrl}|${config.username}|$current"
            if (ensuredDirectories.contains(key)) return@forEach
            execute(config, Request.Builder().url(url(config, current)).method("MKCOL", ByteArray(0).toRequestBody(null)).build(), setOf(200, 201, 204, 301, 302, 405)).close()
            ensuredDirectories.add(key)
        }
    }

    fun put(config: Config, path: String, content: String, ifMatch: String? = null) {
        val request = Request.Builder().url(url(config, path)).put(content.toRequestBody(json)).apply {
            if (!ifMatch.isNullOrBlank()) header("If-Match", ifMatch)
        }.build()
        execute(config, request, setOf(200, 201, 204)).close()
    }

    fun get(config: Config, path: String): String {
        return getTextResource(config, path).content
    }

    fun getTextResource(config: Config, path: String): TextResource {
        val response = execute(config, Request.Builder().url(url(config, path)).get().build(), setOf(200))
        return response.use {
            TextResource(
                content = it.body?.string() ?: error("云端文件为空"),
                etag = it.header("ETag")
            )
        }
    }

    fun getBytes(config: Config, path: String): ByteArray {
        val response = execute(config, Request.Builder().url(url(config, path)).get().build(), setOf(200))
        return response.use { it.body?.bytes() ?: error("云端文件为空") }
    }

    fun getBytesIfModified(config: Config, path: String, ifNoneMatch: String?): ConditionalBytes {
        val builder = Request.Builder().url(url(config, path)).get()
        if (!ifNoneMatch.isNullOrBlank()) builder.header("If-None-Match", ifNoneMatch)
        withAuth(config, builder.build()).let { client.newCall(it).execute() }.use { response ->
            return when (response.code) {
                304 -> ConditionalBytes(null, ifNoneMatch, notModified = true)
                404 -> ConditionalBytes(null, null, notModified = false)
                200 -> ConditionalBytes(
                    response.body?.bytes() ?: error("云端文件为空"),
                    response.header("ETag"),
                    notModified = false
                )
                else -> throw WebDavHttpException(
                    response.code,
                    retryAfterMillis(response.header("Retry-After")),
                    errorMessage(response.code)
                )
            }
        }
    }

    fun getTextIfModified(config: Config, path: String, ifNoneMatch: String?): ConditionalText {
        val builder = Request.Builder().url(url(config, path)).get()
        if (!ifNoneMatch.isNullOrBlank()) builder.header("If-None-Match", ifNoneMatch)
        withAuth(config, builder.build()).let { client.newCall(it).execute() }.use { response ->
            return when (response.code) {
                304 -> ConditionalText(null, ifNoneMatch, notModified = true)
                404 -> ConditionalText(null, null, notModified = false)
                200 -> ConditionalText(
                    response.body?.string() ?: error("云端文件为空"),
                    response.header("ETag"),
                    notModified = false
                )
                else -> throw WebDavHttpException(
                    response.code,
                    retryAfterMillis(response.header("Retry-After")),
                    errorMessage(response.code)
                )
            }
        }
    }

    fun putBytes(config: Config, path: String, content: ByteArray): String? {
        val request = Request.Builder().url(url(config, path)).put(content.toRequestBody(octet)).build()
        execute(config, request, setOf(200, 201, 204)).use { return it.header("ETag") }
    }

    fun deleteIfExists(config: Config, path: String) {
        execute(
            config,
            Request.Builder().url(url(config, path)).delete().build(),
            setOf(200, 202, 204, 404)
        ).close()
    }

    fun exists(config: Config, path: String): Boolean {
        val request = Request.Builder().url(url(config, path)).head().build()
        return withAuth(config, request).let { client.newCall(it).execute() }.use {
            when {
                it.isSuccessful -> true
                it.code == 404 -> false
                else -> throw WebDavHttpException(it.code, retryAfterMillis(it.header("Retry-After")), errorMessage(it.code))
            }
        }
    }

    private fun execute(config: Config, request: Request, ok: Set<Int>) = client.newCall(withAuth(config, request)).execute().also {
        if (it.code !in ok) {
            val message = errorMessage(it.code)
            val retryAfter = retryAfterMillis(it.header("Retry-After"))
            it.close()
            throw WebDavHttpException(it.code, retryAfter, message)
        }
    }

    private fun retryAfterMillis(raw: String?): Long? {
        if (raw.isNullOrBlank()) return null
        raw.trim().toLongOrNull()?.let { seconds -> return seconds.coerceAtLeast(0L) * 1_000L }
        return runCatching {
            (ZonedDateTime.parse(raw, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() -
                System.currentTimeMillis()).coerceAtLeast(0L)
        }.getOrNull()
    }

    private fun errorMessage(code: Int) = when (code) {
        401, 403 -> "账号或应用密码错误"
        429 -> "同步请求过于频繁"
        412 -> "共享成员信息已被其他设备更新"
        503 -> "坚果云暂时繁忙，请稍后再试"
        else -> "WebDAV HTTP $code"
    }

    private fun withAuth(config: Config, request: Request) = request.newBuilder().header("Authorization", Credentials.basic(config.username, config.password, Charsets.UTF_8)).build()
    private fun normalizeBaseUrl(raw: String): String = CloudWebDavPresets.normalizeUrl(raw)
    private fun url(config: Config, path: String): String {
        val base = normalizeBaseUrl(config.baseUrl).trimEnd('/')
        return base + "/" + segments(path).joinToString("/") {
            URLEncoder.encode(it, "UTF-8").replace("+", "%20")
        }
    }
    private fun segments(path: String) = path.split('/').map { it.trim() }.filter { it.isNotEmpty() }

    companion object {
        /** 同一进程内只确认一次稳定目录；失败的 MKCOL 不会写入缓存。 */
        private val ensuredDirectories = Collections.synchronizedSet(mutableSetOf<String>())

        /** 生产默认客户端；单元测试可注入带自定义 Interceptor 的 OkHttpClient。 */
        private val defaultClient: OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            // P1-14: 禁止重定向，避免凭据被带到其他主机（对齐备份侧 WebDavClient）
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }
}
