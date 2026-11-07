package com.taostudio.tapaccounting.capture.parse

import java.text.SimpleDateFormat
import java.time.OffsetDateTime
import java.util.Calendar
import java.util.Locale

/**
 * 规则输出时间解析。
 *
 * AutoAccounting 的规则返回 `timeText`，由 Kotlin 侧解析；这里保持同样的分工，
 * 避免 QuickJS 的 `Date.parse` 不认中文日期。
 */
object RuleDateParser {

    private val DATE_TIME_PATTERNS = listOf(
        "yyyy-MM-dd HH:mm:ss",
        "yyyy-MM-dd HH:mm",
        "yyyy/MM/dd HH:mm:ss",
        "yyyy/MM/dd HH:mm",
        "yyyy.MM.dd HH:mm:ss",
        "yyyy.MM.dd HH:mm",
        "yyyy.MM.dd",
        "yyyy年M月d日 HH:mm:ss",
        "yyyy年M月d日 HH:mm",
        "yyyy年M月d日",
        "yyyyMMddHHmmss",
        "yyyyMMdd",
    )

    private val SHORT_PATTERNS = listOf(
        "M月d日 HH:mm:ss",
        "M月d日 HH:mm",
        "MM-dd HH:mm:ss",
        "MM-dd HH:mm",
    )

    fun parseMillis(input: String?): Long? {
        val text = input?.trim().orEmpty()
        if (text.isEmpty()) return null

        if (text.matches(Regex("-?\\d+"))) {
            return when {
                text.length >= 13 -> text.toLongOrNull()
                text.length in 10..12 -> text.toLongOrNull()?.times(1000L)
                else -> null
            }
        }

        runCatching { OffsetDateTime.parse(text).toInstant().toEpochMilli() }
            .getOrNull()
            ?.let { return it }

        for (pattern in DATE_TIME_PATTERNS) {
            parseWith(pattern, text)?.let { return it }
        }

        val now = Calendar.getInstance()
        for (pattern in SHORT_PATTERNS) {
            parseWith(pattern, text)?.let { parsed ->
                val calendar = Calendar.getInstance().apply {
                    timeInMillis = parsed
                    set(Calendar.YEAR, now.get(Calendar.YEAR))
                }
                return calendar.timeInMillis
            }
        }
        return null
    }

    private fun parseWith(pattern: String, text: String): Long? = runCatching {
        SimpleDateFormat(pattern, Locale.CHINA).apply { isLenient = false }.parse(text)?.time
    }.getOrNull()
}
