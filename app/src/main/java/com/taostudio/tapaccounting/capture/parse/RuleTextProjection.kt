package com.taostudio.tapaccounting.capture.parse

import org.json.JSONObject

/**
 * 用户规则的“正文投影”，保留原始换行。
 *
 * AutoAccounting 的 DataConvert 会把换行压平；本地保留这一层是为了兼容
 * 已经按“人读正文 + \n”写好的旧规则。执行顺序仍是 raw → DataConvert → 正文，
 * 系统 JS 规则只跑 raw，与 AutoAccounting 保持一致。
 */
object RuleTextProjection {

    fun extract(rawJson: String): String? {
        val root = runCatching { JSONObject(rawJson) }.getOrNull() ?: return null
        val mMap = root.optJSONObject("mMap")
        val candidates = listOf(
            mMap?.optString("description"),
            mMap?.optString("text"),
            root.optString("text"),
            root.optString("content"),
            root.optString("digest"),
            mMap?.optString("title"),
            root.optString("title"),
        )
        return candidates.firstOrNull { it?.isNotBlank() == true }
    }
}
