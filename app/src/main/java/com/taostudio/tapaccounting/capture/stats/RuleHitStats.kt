package com.taostudio.tapaccounting.capture.stats

import android.content.Context
import com.taostudio.tapaccounting.data.local.AppDatabase
import com.taostudio.tapaccounting.data.local.entity.AccountingRule
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 单条分类规则的命中统计（只读聚合结果）。 */
data class RuleHitInfo(
    val hitCount: Int,
    val lastHitAt: Long,
)

/** 规则页「规则体检」的 4 个只读数字。 */
data class RuleHealthReport(
    val shortKeywordRiskCount: Int,
    val conflictRuleCount: Int,
    val neverHitCount: Int,
    val recentlyHitCount: Int,
)

/**
 * 规则命中统计（只读）。
 *
 * 数据来源只能用现有表，不新建表、不改 schema：
 * - 命中次数 / 最近命中时间：`bill_rule_provenance` 按 `ruleId` 做 `GROUP BY`
 *   聚合（`COUNT(*)` / `MAX(createdAt)`）。
 * - `capture_events` 没有 `ruleId`（只有系统规则名字符串 `ruleName`），
 *   无法按分类规则 id 聚合，故不作为命中统计来源，仅作历史查看用。
 *
 * 为什么不在现有 DAO 上加聚合查询：
 * - `BillRuleProvenanceDao` 现只有按 `billId` 取单行，没有列表/聚合方法；
 * - 在其 DAO/Entity 上加查询会改动其他并行任务的范围且需改 `AppDatabase` 注册。
 * 因此本文件用 `AppDatabase.openHelper.readableDatabase` 做一次性只读查询，
 * 不写库、不改表结构。
 */
object RuleHitStats {

    /** 「最近命中过」的窗口：30 天内有命中算最近。 */
    const val RECENT_WINDOW_MS: Long = 30L * 24L * 60L * 60L * 1000L

    /**
     * 一次性读全部规则的命中统计。必须在 IO 线程调用。
     *
     * 读完即关游标；任何异常（例如旧库还没有该表）都返回空 map，
     * 调用方按「从未命中」展示，不崩溃、不空白。
     */
    fun loadHitStats(context: Context): Map<Long, RuleHitInfo> {
        return try {
            val db = AppDatabase.getDatabase(context)
            val readable = db.openHelper.readableDatabase
            readable.query(
                "SELECT ruleId, COUNT(*), MAX(createdAt) " +
                    "FROM bill_rule_provenance WHERE ruleId IS NOT NULL GROUP BY ruleId"
            ).use { cursor ->
                val out = mutableMapOf<Long, RuleHitInfo>()
                val idIdx = cursor.getColumnIndex("ruleId")
                val countIdx = cursor.getColumnIndex("COUNT(*)")
                val maxIdx = cursor.getColumnIndex("MAX(createdAt)")
                // 索引兜底：不同 SQLite 版本列名可能为匿名列名，按位置取
                val idCol = if (idIdx >= 0) idIdx else 0
                val countCol = if (countIdx >= 0) countIdx else 1
                val maxCol = if (maxIdx >= 0) maxIdx else 2
                while (cursor.moveToNext()) {
                    if (cursor.isNull(idCol)) continue
                    val ruleId = cursor.getLong(idCol)
                    if (ruleId == 0L) continue
                    val count = cursor.getInt(countCol)
                    val lastAt = if (cursor.isNull(maxCol)) 0L else cursor.getLong(maxCol)
                    if (count > 0) out[ruleId] = RuleHitInfo(hitCount = count, lastHitAt = lastAt)
                }
                out
            }
        } catch (_: Throwable) {
            emptyMap()
        }
    }

    /** 与 RuleMappingViews「短关键词体检」同一判据：AI 规则、非正则、1–2 字、非完全一致。 */
    fun isShortKeywordRisk(rule: AccountingRule): Boolean {
        return rule.source == AccountingRule.Source.AI &&
            !rule.isRegex &&
            rule.keyword.trim().length in 1..2 &&
            rule.matchMode != AccountingRule.MatchMode.EXACT
    }

    /** 同关键词映射到多个不同目标分类的关键词（与规则页冲突徽标同一判据）。 */
    fun conflictKeywords(rules: List<AccountingRule>): Set<String> {
        return rules.groupBy { it.keyword.trim().lowercase() }
            .filterValues { list ->
                list.map { it.targetCategory?.trim().orEmpty() }.distinct().size > 1
            }
            .keys
    }

    /**
     * 一次算完体检 4 数（纯函数，方便单测，不写库、不跑引擎）。
     * - 短关键词误伤风险数：[isShortKeywordRisk] 的数量；
     * - 冲突规则数：落在冲突关键词上的规则条数；
     * - 从未命中过的规则数：命中次数为 0 / 无记录的条数；
     * - 最近命中过的规则数：30 天内有命中的条数。
     */
    fun computeHealth(
        rules: List<AccountingRule>,
        hitStats: Map<Long, RuleHitInfo>,
        nowMs: Long = System.currentTimeMillis(),
    ): RuleHealthReport {
        val shortRisk = rules.count { isShortKeywordRisk(it) }
        val conflicts = conflictKeywords(rules)
        val conflictRules = rules.count { it.keyword.trim().lowercase() in conflicts }
        val cutoff = nowMs - RECENT_WINDOW_MS
        var never = 0
        var recent = 0
        rules.forEach { rule ->
            val hit = hitStats[rule.id]
            if (hit == null || hit.hitCount <= 0) {
                never++
            } else if (hit.lastHitAt >= cutoff && hit.lastHitAt <= nowMs) {
                recent++
            }
        }
        return RuleHealthReport(
            shortKeywordRiskCount = shortRisk,
            conflictRuleCount = conflictRules,
            neverHitCount = never,
            recentlyHitCount = recent,
        )
    }

    /** 「MM-dd HH:mm」短时间格式，用于胶囊与体检两处展示最近命中。 */
    fun formatLastHit(lastHitAt: Long, locale: Locale = Locale.getDefault()): String {
        if (lastHitAt <= 0L) return ""
        return SimpleDateFormat("MM-dd HH:mm", locale).format(Date(lastHitAt))
    }

    /** 规则胶囊上仅展示纯净关键词本身（不再拼接来源前缀或命中统计后缀）。 */
    fun capsuleLabel(rule: AccountingRule): String = rule.keyword.trim().ifEmpty { rule.keyword }

    /** 编辑弹窗内展示的命中统计文案。 */
    fun hitSummary(
        hit: RuleHitInfo?,
        loading: Boolean,
        locale: Locale = Locale.getDefault(),
    ): String {
        if (loading) return "统计加载中…"
        if (hit == null || hit.hitCount <= 0) return "从未命中"
        val time = formatLastHit(hit.lastHitAt, locale)
        return if (time.isEmpty()) "命中 ${hit.hitCount} 次" else "命中 ${hit.hitCount} 次 · 最近 $time"
    }

    /**
     * 每条规则的命中后缀（纯函数，保留用于统计明细与单测）：
     * - 统计还在加载中：` · …`；
     * - 从未命中：` · 从未命中`；
     * - 有命中：` · N次 · 最近 MM-dd HH:mm`（时间为 0 时省略最后一段）。
     */
    fun hitSuffix(
        hit: RuleHitInfo?,
        loading: Boolean,
        locale: Locale = Locale.getDefault(),
    ): String {
        if (loading) return " · …"
        if (hit == null || hit.hitCount <= 0) return " · 从未命中"
        val time = formatLastHit(hit.lastHitAt, locale)
        return if (time.isEmpty()) " · ${hit.hitCount}次" else " · ${hit.hitCount}次 · 最近 $time"
    }
}
