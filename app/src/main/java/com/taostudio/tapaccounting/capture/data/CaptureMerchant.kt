package com.taostudio.tapaccounting.capture.data

import org.json.JSONObject

/**
 * 待记商户名的统一取值。
 *
 * 微信支付通知的 `merchant` 来自插件缓存 `cachedPayShop`，新付款到达时可能还是上一笔的旧值；
 * 原始报文里的 `display_name` 才是本次真实收款方。展示、判重、入账都优先用 display_name。
 */
object CaptureMerchant {

    private val GENERIC_NAMES = setOf(
        "微信支付", "微信转账", "支付宝", "财付通", "商户", "商家",
        "收款方", "付款方", "付款", "消费", "交易", "转账",
    )

    /** 从原始报文里取本次真实收款方（微信 mMap.display_name，兼容顶层 display_name）。 */
    fun rawDisplayName(rawJson: String?): String? {
        val raw = rawJson?.trim().orEmpty()
        if (raw.isEmpty()) return null
        return runCatching {
            val root = JSONObject(raw)
            root.optJSONObject("mMap")
                ?.optString("display_name")
                ?.takeIf { it.isNotBlank() }
                ?: root.optString("display_name").takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    /** 展示/入账时优先用真实收款方，取不到再回退 merchant。 */
    fun preferred(capture: PaymentCapture): String? {
        val display = rawDisplayName(capture.rawJson)?.takeIf { isUsable(it) }
        return display ?: capture.merchant?.takeIf { it.isNotBlank() }
    }

    fun isUsable(name: String?): Boolean {
        val value = name?.trim().orEmpty()
        if (value.isEmpty() || value.length > 80) return false
        return value !in GENERIC_NAMES
    }
}
