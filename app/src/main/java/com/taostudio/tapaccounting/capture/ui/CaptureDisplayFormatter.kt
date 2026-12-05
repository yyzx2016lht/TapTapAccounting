package com.taostudio.tapaccounting.capture.ui

import com.taostudio.tapaccounting.capture.contract.CaptureSource
import com.taostudio.tapaccounting.capture.contract.CaptureSourceRegistry
import com.taostudio.tapaccounting.capture.contract.CaptureSources
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * 待记 / 历史事件展示纯 Kotlin 格式化工具（无 Android 依赖，便于 JVM 单测）：
 * - 渠道包名 / 来源 ID 转友好中文名与色调分组；
 * - 从 `rawJson` 智能提取事件标题与 1-2 行可读摘要。
 */
internal object CaptureDisplayFormatter {

    enum class SourceTone {
        WECHAT,
        ALIPAY,
        BANK,
        WALLET_SMS,
        OTHER,
    }

    private val SIGNATURE_REGEX = Regex("""【([^】\r\n]{2,24})】""")
    private val MULTI_SPACE_REGEX = Regex("""[ \t]+""")
    private val MULTI_NEWLINE_REGEX = Regex("""\s*\r?\n+\s*""")

    private val KNOWN_SOURCE_NAMES: Map<String, String> = mapOf(
        "com.tencent.mm" to "微信",
        "wechat" to "微信",
        "com.eg.android.alipaygphone" to "支付宝",
        "alipay" to "支付宝",
        "com.android.phone" to "短信",
        "sms" to "短信",
        "com.android.mms" to "短信",
        "com.google.android.apps.messaging" to "短信",
        "com.unionpay" to "云闪付",
        "cmb.pb" to "招商银行",
        "com.chinamworld.main" to "建设银行",
        "com.icbc" to "工商银行",
        "com.android.bankabc" to "农业银行",
        "com.chinamworld.bocmbci" to "中国银行",
        "com.bankcomm.bankcomm" to "交通银行",
        "com.pingan.paces.ccms" to "平安银行",
        "com.ecitic.bank.mobile" to "中信银行",
        "com.cebbank.mobile.cemb" to "光大银行",
        "com.cib.cibmb" to "兴业银行",
        "com.yitong.mbank.psbc" to "邮储银行",
        "com.spdbccc.app" to "浦发银行",
        "com.finshell.wallet" to "钱包",
        "finshell_wallet" to "钱包",
        "com.sankuai.meituan" to "美团",
        "com.jingdong.app.mall" to "京东",
        "com.taobao.taobao" to "淘宝",
        "com.xunmeng.pinduoduo" to "拼多多",
        "com.ss.android.ugc.aweme" to "抖音",
    )

    private val BANK_SOURCE_KEYS: Set<String> = setOf(
        "cmb.pb",
        "com.chinamworld.main",
        "com.icbc",
        "com.android.bankabc",
        "com.chinamworld.bocmbci",
        "com.bankcomm.bankcomm",
        "com.pingan.paces.ccms",
        "com.ecitic.bank.mobile",
        "com.cebbank.mobile.cemb",
        "com.cib.cibmb",
        "com.yitong.mbank.psbc",
        "com.spdbccc.app",
    )

    private val WALLET_SMS_SOURCE_KEYS: Set<String> = setOf(
        "com.android.phone",
        "sms",
        "com.android.mms",
        "com.google.android.apps.messaging",
        "com.unionpay",
        "com.finshell.wallet",
        "finshell_wallet",
    )

    fun friendlySourceLabel(source: String?): String {
        val raw = source?.trim().orEmpty()
        if (raw.isEmpty()) return CaptureSourceRegistry.FALLBACK_DISPLAY_NAME
        KNOWN_SOURCE_NAMES[raw.lowercase(Locale.ROOT)]?.let { return it }

        val registered = CaptureSources.displayName(raw)
        if (registered != CaptureSourceRegistry.FALLBACK_DISPLAY_NAME) return registered

        return if (raw.contains('.')) "应用通知" else raw
    }

    fun sourceTone(source: String?): SourceTone {
        val key = source?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (key.isEmpty()) return SourceTone.OTHER
        return when {
            key == "com.tencent.mm" || key == CaptureSource.WECHAT.lowercase(Locale.ROOT) ->
                SourceTone.WECHAT
            key == "com.eg.android.alipaygphone" || key == CaptureSource.ALIPAY.lowercase(Locale.ROOT) ->
                SourceTone.ALIPAY
            key in BANK_SOURCE_KEYS ||
                key.contains("bank") ||
                key.contains("cmb") ||
                key.contains("icbc") ||
                key.contains("chinamworld") ||
                key.contains("spdb") ||
                key.contains("yitong") ||
                key.contains("cib") -> SourceTone.BANK
            key in WALLET_SMS_SOURCE_KEYS || key.contains("wallet") -> SourceTone.WALLET_SMS
            else -> SourceTone.OTHER
        }
    }

    fun extractEventTitle(
        source: String?,
        merchant: String?,
        rawJson: String,
    ): String {
        val cleanMerchant = merchant?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanMerchant != null) return cleanMerchant

        val root = parseRootObject(rawJson)
        if (root != null) {
            val mMap = root.optJSONObject("mMap")
            val nestedContent = parseNestedJson(root.optString("content"))
            val wcPayInfo = nestedContent
                ?.optJSONObject("msg")
                ?.optJSONObject("appmsg")
                ?.optJSONObject("wcpayinfo")

            val sender = firstNonBlank(
                root.optString("sender"),
                mMap?.optString("sender"),
            )
            val bodyOrText = firstNonBlank(
                root.optString("body"),
                root.optString("text"),
                mMap?.optString("description"),
                mMap?.optString("text"),
                root.optString("title"),
            )
            val signature = bodyOrText?.let { extractSignature(it) }
            if (signature != null) {
                return if (sender != null && !sender.equals(signature, ignoreCase = true)) {
                    "$signature · $sender"
                } else {
                    signature
                }
            }
            if (sender != null) return sender

            val displayName = mMap?.optString("display_name")?.trim()?.takeIf {
                it.isNotEmpty() && it != "微信支付"
            }
            if (displayName != null) return displayName

            val candidateTitle = firstNonBlank(
                nestedContent?.optString("shopName"),
                nestedContent?.optString("consumeTitle"),
                root.optString("shopName"),
                root.optString("consumeTitle"),
                root.optString("hookerUser"),
                wcPayInfo?.optString("status_desc"),
                root.optString("status_desc"),
                mMap?.optString("title"),
                nestedContent?.optString("title"),
                root.optString("title"),
                mMap?.optString("display_name"),
                mMap?.optString("source"),
            )
            if (candidateTitle != null) return candidateTitle
        }

        return friendlySourceLabel(source)
    }

    fun extractEventSnippet(rawJson: String): String {
        val trimmedRaw = rawJson.trim()
        if (trimmedRaw.isEmpty()) return ""

        val root = parseRootObject(trimmedRaw) ?: return compactText(trimmedRaw, maxChars = 160)
        val mMap = root.optJSONObject("mMap")
        val nestedContent = parseNestedJson(root.optString("content"))
        val wcPayInfo = nestedContent
            ?.optJSONObject("msg")
            ?.optJSONObject("appmsg")
            ?.optJSONObject("wcpayinfo")

        val transferSummary = buildTransferSummary(wcPayInfo ?: root)
        val mMapDesc = mMap?.optString("description")?.trim()?.takeIf { it.isNotEmpty() }
        val mMapText = mMap?.optString("text")?.trim()?.takeIf { it.isNotEmpty() }
        val smsBody = root.optString("body").trim().takeIf { it.isNotEmpty() }
        val noticeTitle = root.optString("title").trim().takeIf { it.isNotEmpty() }
        val noticeText = root.optString("text").trim().takeIf { it.isNotEmpty() }
        val combinedNotice = when {
            noticeTitle != null && noticeText != null -> {
                if (noticeText.contains(noticeTitle)) noticeText else "$noticeTitle · $noticeText"
            }
            noticeText != null -> noticeText
            else -> null
        }

        val nestedAlipaySummary = nestedContent?.let { nested ->
            val parts = listOfNotNull(
                nested.optString("title").trim().takeIf { it.isNotEmpty() },
                nested.optString("content").trim().takeIf { it.isNotEmpty() },
                nested.optString("shopName").trim().takeIf { it.isNotEmpty() },
                nested.optString("consumeTitle").trim().takeIf { it.isNotEmpty() },
                nested.optString("payTools").trim().takeIf { it.isNotEmpty() },
            ).distinct()
            parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
        }

        val candidate = firstNonBlank(
            smsBody,
            mMapDesc,
            mMapText,
            combinedNotice,
            transferSummary,
            nestedAlipaySummary,
            root.optString("digest"),
            root.optString("content").takeIf { !it.trimStart().startsWith("{") },
            root.optString("tickerText"),
            mMap?.optString("title"),
            noticeTitle,
            root.optString("consumeTitle"),
            root.optString("shopName"),
        ) ?: trimmedRaw

        return compactText(candidate, maxChars = 160)
    }

    private fun buildTransferSummary(obj: JSONObject): String? {
        val parts = mutableListOf<String>()
        val statusDesc = obj.optString("status_desc").trim()
        if (statusDesc.isNotEmpty()) parts.add(statusDesc)
        val feeDesc = obj.optString("feedesc").trim()
        if (feeDesc.isNotEmpty()) parts.add(feeDesc)
        val payMemo = obj.optString("pay_memo").trim()
        if (payMemo.isNotEmpty()) parts.add(payMemo)

        val items = obj.optJSONArray("desc_item_list")
        if (items != null) {
            for (i in 0 until items.length()) {
                val entry = items.opt(i) ?: continue
                when (entry) {
                    is JSONObject -> {
                        val k = firstNonBlank(entry.optString("key"), entry.optString("title"))
                        val v = firstNonBlank(entry.optString("value"), entry.optString("desc"))
                        val text = when {
                            k != null && v != null -> "$k $v"
                            k != null -> k
                            v != null -> v
                            else -> null
                        }
                        if (text != null) parts.add(text)
                    }
                    is String -> entry.trim().takeIf { it.isNotEmpty() }?.let { parts.add(it) }
                }
            }
        }
        return parts.takeIf { it.isNotEmpty() }?.distinct()?.joinToString(" · ")
    }

    private fun parseRootObject(rawJson: String): JSONObject? {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty()) return null
        return runCatching {
            when {
                trimmed.startsWith("{") -> JSONObject(trimmed)
                trimmed.startsWith("[") -> JSONArray(trimmed).optJSONObject(0)
                else -> null
            }
        }.getOrNull()
    }

    private fun parseNestedJson(raw: String?): JSONObject? {
        val trimmed = raw?.trim().orEmpty()
        if (!trimmed.startsWith("{")) return null
        return runCatching { JSONObject(trimmed) }.getOrNull()
    }

    private fun extractSignature(text: String): String? =
        SIGNATURE_REGEX.find(text)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }

    private fun firstNonBlank(vararg values: String?): String? =
        values.firstOrNull { !it.isNullOrBlank() }?.trim()

    private fun compactText(raw: String, maxChars: Int): String {
        val withLines = raw.trim()
            .replace(MULTI_NEWLINE_REGEX, " · ")
            .replace(MULTI_SPACE_REGEX, " ")
            .trim()
        if (withLines.length <= maxChars) return withLines
        return withLines.take(maxChars - 1).trimEnd() + "…"
    }
}
