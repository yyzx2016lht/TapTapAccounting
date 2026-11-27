package com.taostudio.tapaccounting.logic

/**
 * 搜索关键词路由：纯文本查询跳过一切金额格式化匹配。
 *
 * 背景：
 * - Room 侧 `PRINTF('%.2f', amount)` / `CAST(amount AS TEXT)` 会对候选全表逐行
 *   做字符串格式化，纯文本关键词（如「餐饮」「星巴克」）走它纯属浪费；
 * - 内存侧（账单搜索页）同样：每行 5 次 `String.format` × 全表行数 × 每次按键，
 *   快打字时是可观的 GC 压力。
 *
 * 规则：关键词（或归一化后的 `,`→`.` 版本）含数字或小数点才认为可能是金额查询，
 * 其余一律只走文本匹配。纯函数，可直接单测。
 */
object BillSearchQueryRouter {

    /** 关键词是否可能是金额查询（含数字才算，小数点只是辅助）。 */
    fun matchesAmountQuery(keyword: String): Boolean {
        if (keyword.isBlank()) return false
        return keyword.any { it.isDigit() }
    }

    /**
     * 内存过滤时是否可以跳过金额文本构造（`%.2f` / `toString` / 汇率折算等）。
     * 文本命中时调用方应先返回，避免无意义的格式化。
     */
    fun shouldSkipAmountMatch(keyword: String, normalizedKeyword: String): Boolean =
        !matchesAmountQuery(keyword) && !matchesAmountQuery(normalizedKeyword)
}
