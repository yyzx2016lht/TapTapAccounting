package com.taostudio.tapaccounting.capture.parse

import com.google.gson.GsonBuilder
import com.google.gson.JsonElement
import com.google.gson.JsonParser

/**
 * AutoAccounting `DataConvert` 的本地等价实现。
 *
 * 用户规则/表单规则匹配的不是整段 rawJson，而是把 JSON 扁平化后的文本：
 * - 对象: `key:value,key:value`
 * - 嵌套对象/数组: `key:【...】`
 * - 换行会被移除
 *
 * 引擎对用户规则先跑 rawJson，失败后再跑本方法的结果；AI 与样本测试也使用
 * 同一份文本，避免“模型按正文写、运行时跑 rawJson”的错位。
 */
object RuleDataConvert {

    private val gson = GsonBuilder().disableHtmlEscaping().create()

    fun convert(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        return runCatching {
            convertElement(JsonParser.parseString(trimmed))
        }.getOrElse { trimmed }
    }

    private fun convertElement(element: JsonElement?): String {
        if (element == null || element.isJsonNull) return "null"
        val text = when {
            element.isJsonPrimitive -> {
                val primitive = element.asJsonPrimitive
                if (primitive.isString) {
                    tryParseNestedJson(primitive.asString) ?: primitive.asString
                } else {
                    primitive.toString()
                }
            }

            element.isJsonObject -> element.asJsonObject.entrySet().joinToString(",") { (key, value) ->
                val childText = convertElement(value)
                if (value.isJsonObject || value.isJsonArray) {
                    "$key:【$childText】"
                } else {
                    "$key:$childText"
                }
            }

            element.isJsonArray -> element.asJsonArray.joinToString(",") { convertElement(it) }
            else -> element.toString()
        }
        return text.replace(NEWLINE_REGEX, "")
    }

    private fun tryParseNestedJson(text: String): String? {
        val trimmed = text.trim()
        if (!trimmed.startsWith("{") && !trimmed.startsWith("[")) return null
        return runCatching {
            "【${convertElement(JsonParser.parseString(trimmed))}】"
        }.getOrNull()
    }

    private val NEWLINE_REGEX = Regex("\\r\\n|\\r|\\n")
}
