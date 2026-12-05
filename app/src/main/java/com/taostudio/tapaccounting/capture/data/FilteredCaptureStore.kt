package com.taostudio.tapaccounting.capture.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID

data class FilteredCaptureRecord(
    val id: String,
    val source: String,
    val rawType: String,
    val rawJson: String,
    val merchant: String?,
    val receivedAt: Long,
    val reason: String,
)

data class AllowlistRule(
    val keyword: String,
    val createdAt: Long = System.currentTimeMillis(),
)

/**
 * 本地「已筛除最近 100 条」环形缓存与「放行白名单」存储（纯文件 JSON，零 DB schema 改动）。
 *
 * 构造函数接收文件句柄以便 JVM 单测脱离 Android Context 直接验证；
 * 生产路径统一通过 companion 方法传入 `Context` 访问 `filesDir`。
 */
class FilteredCaptureStore(
    private val recordsFile: File,
    private val allowlistFile: File,
) {

    fun record(
        source: String,
        rawType: String,
        rawJson: String,
        merchant: String?,
        receivedAt: Long,
        reason: String,
    ): FilteredCaptureRecord = synchronized(fileLock) {
        val current = readRecordsUnlocked().filterNot { it.rawJson == rawJson }
        val item = FilteredCaptureRecord(
            id = UUID.randomUUID().toString(),
            source = source,
            rawType = rawType,
            rawJson = rawJson,
            merchant = merchant?.trim()?.takeIf { it.isNotEmpty() },
            receivedAt = receivedAt,
            reason = reason,
        )
        val updated = (listOf(item) + current)
            .sortedByDescending { it.receivedAt }
            .take(MAX_FILTERED_RECORDS)
        writeRecordsUnlocked(updated)
        item
    }

    fun list(): List<FilteredCaptureRecord> = synchronized(fileLock) {
        readRecordsUnlocked()
    }

    fun remove(id: String): Boolean = synchronized(fileLock) {
        val current = readRecordsUnlocked()
        val updated = current.filterNot { it.id == id }
        if (updated.size == current.size) return@synchronized false
        writeRecordsUnlocked(updated)
        true
    }

    fun clear() = synchronized(fileLock) {
        writeRecordsUnlocked(emptyList())
    }

    fun listAllowlist(): List<AllowlistRule> = synchronized(fileLock) {
        readAllowlistUnlocked()
    }

    fun addAllowlistKeyword(keyword: String): Boolean = synchronized(fileLock) {
        val normalized = keyword.trim()
        if (normalized.isEmpty()) return@synchronized false
        val current = readAllowlistUnlocked()
        if (current.any { it.keyword.equals(normalized, ignoreCase = true) }) {
            return@synchronized false
        }
        val updated = listOf(AllowlistRule(keyword = normalized, createdAt = System.currentTimeMillis())) + current
        writeAllowlistUnlocked(updated)
        true
    }

    fun removeAllowlistKeyword(keyword: String): Boolean = synchronized(fileLock) {
        val normalized = keyword.trim()
        if (normalized.isEmpty()) return@synchronized false
        val current = readAllowlistUnlocked()
        val updated = current.filterNot { it.keyword.equals(normalized, ignoreCase = true) }
        if (updated.size == current.size) return@synchronized false
        writeAllowlistUnlocked(updated)
        true
    }

    fun matchesAllowlist(
        source: String,
        merchant: String?,
        rawJson: String,
    ): Boolean {
        val rules = listAllowlist()
        if (rules.isEmpty()) return false
        return rules.any { rule ->
            val kw = rule.keyword
            kw.isNotBlank() && (
                source.contains(kw, ignoreCase = true) ||
                    (merchant?.contains(kw, ignoreCase = true) == true) ||
                    rawJson.contains(kw, ignoreCase = true)
                )
        }
    }

    private fun readRecordsUnlocked(): List<FilteredCaptureRecord> {
        if (!recordsFile.isFile) return emptyList()
        return runCatching {
            val arr = JSONArray(recordsFile.readText(Charsets.UTF_8))
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val rawJson = obj.optString("rawJson", "")
                    if (rawJson.isBlank()) continue
                    add(
                        FilteredCaptureRecord(
                            id = obj.optString("id").ifBlank { UUID.randomUUID().toString() },
                            source = obj.optString("source"),
                            rawType = obj.optString("rawType", "DATA"),
                            rawJson = rawJson,
                            merchant = obj.optString("merchant").takeIf { it.isNotBlank() },
                            receivedAt = obj.optLong("receivedAt", 0L),
                            reason = obj.optString("reason", "未命中规则且未识别到金额"),
                        ),
                    )
                }
            }.sortedByDescending { it.receivedAt }.take(MAX_FILTERED_RECORDS)
        }.getOrDefault(emptyList())
    }

    private fun writeRecordsUnlocked(records: List<FilteredCaptureRecord>) {
        val arr = JSONArray()
        records.take(MAX_FILTERED_RECORDS).forEach { r ->
            arr.put(
                JSONObject().apply {
                    put("id", r.id)
                    put("source", r.source)
                    put("rawType", r.rawType)
                    put("rawJson", r.rawJson)
                    r.merchant?.let { put("merchant", it) }
                    put("receivedAt", r.receivedAt)
                    put("reason", r.reason)
                },
            )
        }
        atomicWrite(recordsFile, arr.toString())
    }

    private fun readAllowlistUnlocked(): List<AllowlistRule> {
        if (!allowlistFile.isFile) return emptyList()
        return runCatching {
            val arr = JSONArray(allowlistFile.readText(Charsets.UTF_8))
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val kw = obj.optString("keyword").trim()
                    if (kw.isEmpty()) continue
                    add(
                        AllowlistRule(
                            keyword = kw,
                            createdAt = obj.optLong("createdAt", 0L),
                        ),
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun writeAllowlistUnlocked(rules: List<AllowlistRule>) {
        val arr = JSONArray()
        rules.forEach { rule ->
            arr.put(
                JSONObject().apply {
                    put("keyword", rule.keyword)
                    put("createdAt", rule.createdAt)
                },
            )
        }
        atomicWrite(allowlistFile, arr.toString())
    }

    private fun atomicWrite(target: File, content: String) {
        val dir = target.parentFile ?: throw IOException("Missing parent dir for ${target.path}")
        if (!dir.exists()) dir.mkdirs()
        val temp = File(dir, "${target.name}.${System.nanoTime()}.tmp")
        try {
            FileOutputStream(temp).use { out ->
                out.write(content.toByteArray(Charsets.UTF_8))
                out.flush()
                runCatching { out.fd.sync() }
            }
            if (!temp.renameTo(target)) {
                if (target.exists()) target.delete()
                if (!temp.renameTo(target)) {
                    temp.copyTo(target, overwrite = true)
                }
            }
        } finally {
            if (temp.exists()) temp.delete()
        }
    }

    companion object {
        const val MAX_FILTERED_RECORDS = 100
        const val RECORDS_FILE_NAME = "filtered_capture_events.json"
        const val ALLOWLIST_FILE_NAME = "capture_allowlist.json"

        private val SIGNATURE_REGEX = Regex("""【[^】\r\n]{2,24}】""")
        private val fileLock = Any()

        fun forContext(context: Context): FilteredCaptureStore {
            val dir = (context.applicationContext ?: context).filesDir
            return FilteredCaptureStore(
                recordsFile = File(dir, RECORDS_FILE_NAME),
                allowlistFile = File(dir, ALLOWLIST_FILE_NAME),
            )
        }

        fun record(
            context: Context,
            source: String,
            rawType: String,
            rawJson: String,
            merchant: String?,
            receivedAt: Long,
            reason: String,
        ): FilteredCaptureRecord =
            forContext(context).record(source, rawType, rawJson, merchant, receivedAt, reason)

        fun list(context: Context): List<FilteredCaptureRecord> =
            forContext(context).list()

        fun remove(context: Context, id: String): Boolean =
            forContext(context).remove(id)

        fun clear(context: Context) =
            forContext(context).clear()

        fun matchesAllowlist(
            context: Context,
            source: String,
            merchant: String?,
            rawJson: String,
        ): Boolean = forContext(context).matchesAllowlist(source, merchant, rawJson)

        fun listAllowlist(context: Context): List<AllowlistRule> =
            forContext(context).listAllowlist()

        fun addAllowlistKeyword(context: Context, keyword: String): Boolean =
            forContext(context).addAllowlistKeyword(keyword)

        fun removeAllowlistKeyword(context: Context, keyword: String): Boolean =
            forContext(context).removeAllowlistKeyword(keyword)

        /**
         * 从报文提取 2-4 个最实用的放行候选词：
         * 1. 短信 JSON 的 `sender`；
         * 2. 正文/标题里的 `【...】` 签名；
         * 3. 通知 JSON 的 `title`；
         * 4. `merchant` / `source`（如 `com.android.phone` 或 `cmb.pb`）。
         */
        fun extractSuggestedKeywords(
            source: String,
            merchant: String?,
            rawJson: String,
        ): List<String> {
            val result = ArrayList<String>()
            fun addUnique(candidate: String?) {
                val clean = candidate?.trim()?.takeIf { it.isNotEmpty() } ?: return
                if (result.none { it.equals(clean, ignoreCase = true) }) {
                    result.add(clean)
                }
            }

            val root = runCatching { JSONObject(rawJson) }.getOrNull()
            val mMap = root?.optJSONObject("mMap")
            val sender = root?.optString("sender")?.takeIf { it.isNotBlank() }
                ?: mMap?.optString("sender")?.takeIf { it.isNotBlank() }
            val title = root?.optString("title")?.takeIf { it.isNotBlank() }
                ?: mMap?.optString("title")?.takeIf { it.isNotBlank() }
            val textFields = listOfNotNull(
                root?.optString("body")?.takeIf { it.isNotBlank() },
                root?.optString("text")?.takeIf { it.isNotBlank() },
                mMap?.optString("description")?.takeIf { it.isNotBlank() },
                mMap?.optString("text")?.takeIf { it.isNotBlank() },
                root?.optString("content")?.takeIf { it.isNotBlank() },
                title,
            )

            addUnique(sender)
            val signatureSources = if (textFields.isNotEmpty()) textFields else listOf(rawJson)
            signatureSources.forEach { text ->
                SIGNATURE_REGEX.findAll(text).forEach { match ->
                    addUnique(match.value)
                }
            }
            addUnique(title)
            addUnique(merchant)
            addUnique(source)
            return result.take(4)
        }

        fun extractReadableText(rawJson: String): String {
            val root = runCatching { JSONObject(rawJson) }.getOrNull() ?: return rawJson.trim()
            val mMap = root.optJSONObject("mMap")
            val candidates = listOf(
                root.optString("body"),
                mMap?.optString("description"),
                root.optString("text"),
                mMap?.optString("text"),
                root.optString("content"),
                root.optString("digest"),
                mMap?.optString("title"),
                root.optString("title"),
            )
            return candidates.firstOrNull { !it.isNullOrBlank() }?.trim() ?: rawJson.trim()
        }

        fun extractHeaderLabel(
            source: String,
            merchant: String?,
            rawJson: String,
        ): String? {
            merchant?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
            val root = runCatching { JSONObject(rawJson) }.getOrNull() ?: return null
            val mMap = root.optJSONObject("mMap")
            return listOf(
                root.optString("sender"),
                mMap?.optString("title"),
                root.optString("title"),
                mMap?.optString("source"),
            ).firstOrNull { !it.isNullOrBlank() }?.trim()
        }
    }
}
