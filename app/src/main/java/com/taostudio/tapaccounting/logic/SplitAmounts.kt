package com.taostudio.tapaccounting.logic

/**
 * 文字拆分记账的纯金额校验，不依赖 Android / Room，便于单测。
 *
 * AI 只负责拆条目和金额；是否拆分由用户在插件里勾选。这里只回答三件事：
 * 1. 明细合计是否超过付款；
 * 2. 只有一项缺金额时，能否用差额推算；
 * 3. 合计小于付款时，差额是多少（UI 再决定是否补一笔“其他”）。
 *
 * 所有金额单位均为分。
 */
object SplitAmounts {

    data class RawItem(
        val name: String,
        val amountCents: Long? = null,
    )

    data class Item(
        val name: String,
        val amountCents: Long,
        /** 金额是否由付款差额推算，用于在确认页标注“按差额”。 */
        val inferred: Boolean = false,
    )

    sealed interface Outcome {
        data class Ok(
            val items: List<Item>,
            val sumCents: Long,
            /** 付款 - 明细合计；0 表示正好，正数表示还差多少，负数表示超出多少。 */
            val diffCents: Long,
        ) : Outcome

        data class Error(
            val code: String,
            val message: String,
        ) : Outcome
    }

    /**
     * AI 偶尔会把“分”当“元”输出。仅在所有条目都已有金额、合计恰好等于
     * `付款元数` 且明显小于付款分值时，按元转分，避免把 ¥70 拆成 ¥0.70。
     *
     * 例：total=7000 分，items=30/40 → 3000/4000；total=70 分时不转换。
     */
    fun normalizeYuanAmounts(totalCents: Long, items: List<RawItem>): List<RawItem> {
        if (items.isEmpty() || totalCents < 100L || totalCents % 100L != 0L) return items
        if (items.any { it.amountCents == null }) return items
        val sum = items.sumOf { it.amountCents ?: 0L }
        if (sum <= 0L || sum >= totalCents) return items
        if (sum != totalCents / 100L) return items
        return items.map { it.copy(amountCents = (it.amountCents ?: 0L) * 100L) }
    }

    fun validate(
        totalCents: Long,
        rawItems: List<RawItem>,
        allowExceedsTotal: Boolean = false,
        allowUnresolvedAmounts: Boolean = false,
    ): Outcome {
        if (totalCents <= 0L) {
            return Outcome.Error("invalid_total", "付款金额无效，无法拆分")
        }
        if (rawItems.isEmpty()) {
            return Outcome.Error("split_empty", "没从备注里拆出条目，请补充明细和金额")
        }

        val cleaned = rawItems.map { it.copy(name = it.name.trim()) }
        if (cleaned.any { it.name.isEmpty() }) {
            return Outcome.Error("split_item_name_missing", "有条目缺少名称，请改备注")
        }
        if (cleaned.any { (it.amountCents ?: 0L) < 0L }) {
            return Outcome.Error("split_amount_invalid", "条目金额不能为负数，请改备注")
        }
        if (cleaned.size > MAX_ITEMS) {
            return Outcome.Error("split_too_many_items", "一次最多拆 $MAX_ITEMS 项，请合并备注")
        }

        val knownSum = cleaned.sumOf { it.amountCents ?: 0L }
        if (allowUnresolvedAmounts) {
            if (knownSum > totalCents && !allowExceedsTotal) {
                return Outcome.Error(
                    "split_total_exceeds",
                    "明细合计超出付款（明细 ${formatCents(knownSum)} / 付款 ${formatCents(totalCents)}），请改备注",
                )
            }
            // 预览模式：明确为 0 的条目（如配送费 ¥0）原样保留为 0；
            // 仅在恰好只有 1 项为 null 且付款还有正余量时按差额推算，其余一律列出交给用户确认。
            val nullCount = cleaned.count { it.amountCents == null }
            val diff = totalCents - knownSum
            if (nullCount == 1 && diff > 0L) {
                val items = cleaned.map {
                    if (it.amountCents == null) {
                        Item(name = it.name, amountCents = diff, inferred = true)
                    } else {
                        Item(name = it.name, amountCents = it.amountCents, inferred = false)
                    }
                }
                return Outcome.Ok(items = items, sumCents = totalCents, diffCents = 0L)
            }
            val items = cleaned.map {
                Item(name = it.name, amountCents = it.amountCents ?: 0L, inferred = false)
            }
            return Outcome.Ok(
                items = items,
                sumCents = knownSum,
                diffCents = totalCents - knownSum,
            )
        }

        val missingCount = cleaned.count { it.amountCents == null || it.amountCents == 0L }
        if (missingCount > 1) {
            return Outcome.Error(
                "split_amount_missing",
                "有 $missingCount 项没写金额，最多只能有一项按差额推算；请补金额或改备注",
            )
        }

        if (knownSum > totalCents && !allowExceedsTotal) {
            return Outcome.Error(
                "split_total_exceeds",
                "明细合计超出付款（明细 ${formatCents(knownSum)} / 付款 ${formatCents(totalCents)}），请改备注",
            )
        }

        if (missingCount == 1) {
            val diff = totalCents - knownSum
            if (diff <= 0L) {
                return Outcome.Error(
                    "split_amount_missing",
                    if (diff == 0L) {
                        "只剩一项缺金额，但已知合计已等于付款，无法推算；请补金额或改备注"
                    } else {
                        "只剩一项缺金额，但已知合计已超出付款，无法推算；请补金额或改备注"
                    },
                )
            }
            val items = cleaned.map {
                if (it.amountCents == null || it.amountCents == 0L) {
                    Item(name = it.name, amountCents = diff, inferred = true)
                } else {
                    Item(name = it.name, amountCents = it.amountCents, inferred = false)
                }
            }
            return Outcome.Ok(items = items, sumCents = totalCents, diffCents = 0L)
        }

        val items = cleaned.map {
            Item(name = it.name, amountCents = it.amountCents ?: 0L, inferred = false)
        }
        return Outcome.Ok(
            items = items,
            sumCents = knownSum,
            diffCents = totalCents - knownSum,
        )
    }

    /**
     * 明细合计大于 [targetTotalCents] 时，使用最大余数法（Hamilton apportionment）
     * 按各明细金额占比分摊优惠券/满减金额，保证结果精确配平到分且每项至少 1 分、不高于原价。
     */
    fun applyDiscountProportionally(
        items: List<Item>,
        targetTotalCents: Long,
    ): List<Item>? {
        if (items.isEmpty() || targetTotalCents <= 0L) return null
        if (items.any { it.amountCents <= 0L }) return null
        val currentSum = items.sumOf { it.amountCents }
        if (currentSum <= targetTotalCents) return null
        if (targetTotalCents < items.size.toLong()) return null

        val exact = DoubleArray(items.size) { i ->
            items[i].amountCents.toDouble() * targetTotalCents.toDouble() / currentSum.toDouble()
        }
        val bases = LongArray(items.size) { i ->
            maxOf(1L, kotlin.math.floor(exact[i]).toLong()).coerceAtMost(items[i].amountCents)
        }

        var delta = targetTotalCents - bases.sum()
        if (delta > 0L) {
            val order = items.indices.sortedWith(
                compareByDescending<Int> { exact[it] - bases[it].toDouble() }
                    .thenByDescending { items[it].amountCents }
                    .thenBy { it }
            )
            while (delta > 0L) {
                var progressed = false
                for (i in order) {
                    if (delta == 0L) break
                    if (bases[i] < items[i].amountCents) {
                        bases[i] += 1L
                        delta -= 1L
                        progressed = true
                    }
                }
                if (!progressed) break
            }
        } else if (delta < 0L) {
            val order = items.indices.sortedWith(
                compareBy<Int> { exact[it] - bases[it].toDouble() }
                    .thenByDescending { bases[it] }
                    .thenBy { it }
            )
            while (delta < 0L) {
                var progressed = false
                for (i in order) {
                    if (delta == 0L) break
                    if (bases[i] > 1L) {
                        bases[i] -= 1L
                        delta += 1L
                        progressed = true
                    }
                }
                if (!progressed) break
            }
        }

        if (delta != 0L) return null
        return items.mapIndexed { index, item ->
            item.copy(amountCents = bases[index])
        }
    }

    /**
     * 按比例分摊优惠，自动跳过金额为 0 的条目（保留其 0 元，仅对金额 > 0 的条目按占比分摊至 [targetTotalCents]）。
     */
    fun applyDiscountProportionallyIgnoringZero(
        items: List<Item>,
        targetTotalCents: Long,
    ): List<Item>? {
        if (items.any { it.amountCents < 0L }) return null
        val positiveIndices = items.indices.filter { items[it].amountCents > 0L }
        if (positiveIndices.isEmpty()) return null
        val adjustedPositive = applyDiscountProportionally(
            items = positiveIndices.map { items[it] },
            targetTotalCents = targetTotalCents,
        ) ?: return null
        val result = items.toMutableList()
        positiveIndices.forEachIndexed { posIdx, originalIdx ->
            result[originalIdx] = adjustedPositive[posIdx]
        }
        return result
    }

    /** 合计小于付款时，补一笔“其他”把差额补齐；金额由调用方保证为正。 */
    fun withDifferenceAdjustment(
        items: List<Item>,
        diffCents: Long,
        categoryName: String,
        name: String = "补差额调整",
    ): List<Item> {
        if (diffCents <= 0L) return items
        return items + Item(name = name, amountCents = diffCents, inferred = false)
    }

    private fun formatCents(cents: Long): String =
        "¥" + String.format(java.util.Locale.CHINA, "%.2f", cents / 100.0)

    private const val MAX_ITEMS = 30
}

/** 拆分预览的明确错误码；由 App 桥接转成 `{ok:false,error,message}`。 */
class SplitPreviewException(
    val code: String,
    message: String,
) : IllegalArgumentException(message)
