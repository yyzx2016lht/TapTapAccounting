package com.taostudio.tapaccounting.capture.ingest

/**
 * 判断原始报文里是否出现“金额”，用于决定未命中规则的原始数据是否值得进历史。
 *
 * 目的：
 * - 普通聊天/营销文案没有金额 → 不落库，避免把历史塞满；
 * - 银行/通知里的 `交易金额:26.61`、`￥12.34`、`26.61元`、`"money":18.00`
 *   这类插件没解析出金额、但规则仍可能命中的样本 → 保留。
 *
 * 只做“像不像金额”的粗判；真正入库的金额仍以规则/插件解析结果为准。
 */
internal object RawAmountDetector {

    private val CURRENCY_WORDS = listOf(
        "人民币", "美元", "美金", "港币", "港元", "欧元", "英镑", "日元", "韩元",
        "新台币", "台币", "澳元", "加元", "新加坡元", "新元", "瑞士法郎", "瑞郎",
        "泰铢", "波兰兹罗提", "兹罗提", "俄罗斯卢布", "卢布", "林吉特", "马币",
        "越南盾", "卢比", "迪拉姆", "比索", "里亚尔", "克朗", "法郎", "澳门币",
        "新西兰元", "纽元", "印尼盾", "里拉",
    ).joinToString("|")

    private val CURRENCY_CODES =
        "USD|CNY|RMB|HKD|EUR|GBP|JPY|KRW|SGD|AUD|CAD|TWD|MOP|PLN|CHF|THB|MYR|NZD|RUB|INR|AED|VND|PHP|IDR"

    private val PATTERNS = listOf(
        // ￥12.34 / ¥12
        Regex("""[￥¥]\s*\d+(?:,\d{3})*(?:\.\d{1,2})?"""),
        // 12.34元 / 12块 / 12块钱
        Regex("""(?<![\d.])\d+(?:,\d{3})*(?:\.\d{1,2})?\s*(?:元|块钱?)"""),
        // 金额:26.61 / 金额 26.61 / "money":18.0 / "amount":1800
        Regex(
            """(?:金额|money|amount(?:Cents)?|amt)\s*["']?\s*(?:[:：=]\s*)?[￥¥]?\s*\d+(?:,\d{3})*(?:\.\d{1,2})?""",
            RegexOption.IGNORE_CASE,
        ),
        // 中文币种词 + 数字：人民币141.02 / 人民币 13.00 / 美元21.19 / 港币100
        Regex("""(?:$CURRENCY_WORDS)\s*[:：]?\s*\d+(?:,\d{3})*(?:\.\d{1,2})?(?![\d.])"""),
        // ISO 币种代码/常见简称 + 数字（词边界防误伤英文单词）：USD21.19 / USD 21.19 / RMB141.02
        Regex(
            """(?<![A-Za-z])(?:$CURRENCY_CODES)\s*[:：]?\s*\d+(?:,\d{3})*(?:\.\d{1,2})?(?![\d.])""",
            RegexOption.IGNORE_CASE,
        ),
        // 数字 + ISO 币种代码：21.19 USD / 100HKD
        Regex(
            """(?<![\d.])\d+(?:,\d{3})*(?:\.\d{1,2})?\s*(?:$CURRENCY_CODES)(?![A-Za-z])""",
            RegexOption.IGNORE_CASE,
        ),
        // 外币符号 + 数字（防误匹配 shell 变量或纯符号）：$21.19 / US$21.19 / €9.99 / £10.00
        Regex("""(?<![A-Za-z0-9_])(?:(?:US|HK|NT|CA|AU|SG|NZ)?[$€£₩₽₹฿])\s*\d+(?:,\d{3})*(?:\.\d{1,2})?(?![\d.])"""),
    )

    fun hasAmount(raw: String?): Boolean {
        if (raw.isNullOrBlank()) return false
        return PATTERNS.any { it.containsMatchIn(raw) }
    }
}
