package com.taostudio.tapaccounting

/**
 * AI 规则关键词的本地闸门：模型可以返回任何字符串，写规则前统一在这里清洗/拒绝。
 *
 * 只接受 1-8 个字、能复用、不是泛词的关键词；空结果表示“不学习”。
 */
internal object RuleKeywordPolicy {

    /** 泛词：只描述一顿饭/一次动作，换一笔就不成立，写进规则会污染自动分类。 */
    val GENERIC_KEYWORDS: Set<String> = setOf(
        "午饭", "晚饭", "早饭", "午餐", "晚餐", "早餐",
        "吃饭", "用餐", "夜宵", "宵夜",
        "超市", "商店", "便利店", "小卖部", "商场", "商超",
        "购物", "买东西", "买点东西", "买菜", "买饭", "买水果",
        "买衣服", "买零食", "买日用品", "购物消费",
        "消费", "支出", "花费", "付款", "支付", "转账",
        "退款", "红包", "收款", "收入", "还款", "充值",
        "餐饮", "交通", "娱乐", "医疗", "居住", "通讯",
        "生活", "日常", "其他", "未知", "无", "一般", "杂项",
    )

    private val EDGE_PUNCTUATION = charArrayOf(
        '"', '“', '”', '\'', '`', '。', '，', ',', '.', '!', '！', '?', '？',
        ':', '：', ';', '；', '、', ' ', '\t', '\n', '\r',
    )

    /** 备注里出现这些动词/虚词时，整句通常不是可复用关键词，交给 AI 再提炼。 */
    private val NOTE_ACTION_CHARS = "买吃喝付给在去得了和与还刷转收发".toSet()

    /**
     * 并列连接符：中文顿号/逗号/分号/斜杠，两字连接词“还有/以及”，
     * 以及两侧各至少 2 个字的单字连接词“和/与/跟/及”（避免误拆“共和家园”“太和殿”等地名/店名）。
     */
    private val CONJUNCTION_SPLIT_REGEX = Regex(
        "[、，,;；/+]|(?<=[\\p{L}\\p{N}])(?:还有|以及)(?=[\\p{L}\\p{N}])|(?<=[\\p{L}\\p{N}]{2})(?:和|与|跟|及)(?=[\\p{L}\\p{N}]{2})"
    )

    /** 常见动作前缀；按长度从长到短匹配，避免“买了”只剥掉“买”。 */
    private val ACTION_PREFIXES = listOf(
        "买了", "吃了", "喝了", "付了", "给了",
        "买", "吃", "喝", "付", "给", "我",
    )

    private val CATEGORY_PATH_SEPARATOR = Regex("""\s*(?:-|/|>|›|→)\s*""")

    /**
     * 清洗模型输出。返回空串表示不要写规则。
     *
     * - 去掉引号/句号/Markdown 反引号与“关键词：”前缀；
     * - 只取第一行，长度必须在 1-8；
     * - 命中泛词或“给某某”这类对象描述时返回空；
     * - 仍包含并列词（如“香蕉和苹果”）且能拆出 >=2 个合法原子词时返回空，
     *   由 [sanitizeList] 拆成多条独立规则。
     */
    fun sanitize(raw: String?): String {
        val text = normalizeFragment(raw)
        if (text.isEmpty()) return ""

        // 单个候选里仍带并列词：说明是组合词，不能整串写成一条规则。
        val parts = text.split(CONJUNCTION_SPLIT_REGEX).map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.size >= 2 && parts.count { isValidStandaloneKeyword(it) } >= 2) return ""

        return if (isValidStandaloneKeyword(text)) text else ""
    }

    /**
     * 把一组模型候选清洗成最多 [maxCount] 条独立、去重保序的原子关键词。
     *
     * 每个候选先按并列连接符拆开，再剥离常见动作前缀（片段剩 >=2 字才剥，
     * 避免“买单”被削成“单”），最后逐段走 [sanitize]。
     */
    fun sanitizeList(rawCandidates: List<String?>, maxCount: Int = 5): List<String> {
        if (maxCount <= 0) return emptyList()
        val result = mutableListOf<String>()
        val seen = mutableSetOf<String>()
        for (raw in rawCandidates) {
            for (fragment in splitNoteFragments(raw)) {
                val keyword = sanitize(fragment)
                if (keyword.isEmpty()) continue
                val key = keyword.lowercase()
                if (!seen.add(key)) continue
                result.add(keyword)
                if (result.size >= maxCount) return result
            }
        }
        return result
    }

    /**
     * 备注本身就是一个短关键词时（如“苹果”“星巴克”），直接把它当关键词，省掉一次 AI 往返。
     *
     * 含动词/虚词、数字、空白或泛词的整句不走这条捷径，交给 [AIService.suggestRuleKeyword]
     * 真正提炼，避免把“买了苹果”这种整句写成规则。
     */
    fun directKeywordFromNote(note: String?): String? {
        val cleaned = note?.trim().orEmpty()
        if (cleaned.length !in 1..8) return null
        if (cleaned.any { it.isWhitespace() || it in NOTE_ACTION_CHARS || it.isDigit() }) return null
        if (GENERIC_KEYWORDS.any { cleaned.contains(it) }) return null
        return sanitize(cleaned).takeIf { it.isNotEmpty() }
    }

    /**
     * 备注本身就是 1 个或多个纯短词时，本地直接拆出关键词，不必等 AI：
     * - “苹果” -> `["苹果"]`
     * - “香蕉、苹果”“买了香蕉和苹果” -> `["香蕉", "苹果"]`
     *
     * 复杂整句（如“中午在楼下水果店买了香蕉和苹果共30块”）仍返回 null 交给 AI。
     */
    fun directKeywordsFromNote(note: String?): List<String>? {
        val cleaned = note?.trim().orEmpty()
        if (cleaned.isEmpty()) return null
        directKeywordFromNote(cleaned)?.let { return listOf(it) }

        val fragments = splitNoteFragments(cleaned)
        if (fragments.size < 2) return null
        val keywords = fragments.mapNotNull { directKeywordFromNote(it) }
        if (keywords.size != fragments.size) return null
        val distinct = keywords.distinctBy { it.lowercase() }
        if (distinct.size < 2) return null
        return distinct.take(5)
    }

    /** 分类路径取叶子名，与 AI 侧过滤“其他/差额调整”的口径一致。 */
    fun leafCategoryName(categoryName: String?): String =
        categoryName?.trim().orEmpty()
            .split(CATEGORY_PATH_SEPARATOR)
            .lastOrNull { it.isNotBlank() }
            ?.trim()
            .orEmpty()

    /** 去掉首行、引号/标点、"关键词："前缀，保留内部并列符。 */
    private fun normalizeFragment(raw: String?): String {
        var text = raw?.trim().orEmpty()
        if (text.isEmpty()) return ""
        text = text.lineSequence().firstOrNull()?.trim().orEmpty()
        text = text.removePrefix("关键词：").removePrefix("关键词:").trim()
        return text.trim(*EDGE_PUNCTUATION)
    }

    /** 按并列连接符拆段，并剥离动作前缀（剥离后至少还剩 2 字）。 */
    private fun splitNoteFragments(raw: String?): List<String> {
        val text = normalizeFragment(raw)
        if (text.isEmpty()) return emptyList()
        return text.split(CONJUNCTION_SPLIT_REGEX)
            .map { stripActionPrefix(normalizeFragment(it)) }
            .filter { it.isNotEmpty() }
    }

    private fun stripActionPrefix(fragment: String): String {
        var text = fragment
        var changed = true
        while (changed) {
            changed = false
            for (prefix in ACTION_PREFIXES) {
                if (text.startsWith(prefix) && text.length - prefix.length >= 2) {
                    text = text.substring(prefix.length)
                    changed = true
                    break
                }
            }
        }
        return text
    }

    private fun isValidStandaloneKeyword(text: String): Boolean {
        if (text.isEmpty()) return false
        if (text.length !in 1..8) return false
        if (text in GENERIC_KEYWORDS) return false
        if (text.startsWith("给")) return false
        if (text.length == 1 && text[0] in NOTE_ACTION_CHARS) return false
        if (text.all { it.isDigit() }) return false
        if (text.all { !it.isLetterOrDigit() }) return false
        return true
    }
}
