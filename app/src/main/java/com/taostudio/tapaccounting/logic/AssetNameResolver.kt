package com.taostudio.tapaccounting.logic

import com.taostudio.tapaccounting.data.local.entity.Asset

/**
 * 把支付渠道里的原始户名折算成 App 本地资产。
 *
 * AutoAccounting 给的是“零钱”“招商银行储蓄卡(4852)”这类渠道名；
 * App 的资产通常是“微信”“招商银行”。这里只做保守匹配：
 * 精确名 -> 去掉卡号/卡种 -> 明确别名 -> 包含本地资产名的最长匹配。
 * 匹配不到返回 null，调用方保留原值并让用户自己选，绝不猜一个错误资产。
 */
object AssetNameResolver {

    private data class Alias(val keyword: String, val targets: List<String>)

    private val aliases = listOf(
        Alias("零钱", listOf("微信", "微信零钱", "微信零钱通")),
        Alias("余额宝", listOf("余额宝")),
        Alias("支付宝余额", listOf("支付宝")),
        Alias("账户余额", listOf("支付宝", "微信")),
        Alias("花呗", listOf("花呗")),
        Alias("白条", listOf("京东白条")),
        Alias("抖音月付", listOf("抖音月付")),
        Alias("美团月付", listOf("美团月付")),
        Alias("微信", listOf("微信", "微信零钱", "微信零钱通")),
        Alias("支付宝", listOf("支付宝")),
        Alias("云闪付", listOf("云闪付")),
        Alias("现金", listOf("现金")),
    ).sortedByDescending { it.keyword.length }

    private val TAIL_NUMBER_REGEX = Regex("\\(\\d{2,6}\\)")

    private fun normalizeParens(text: String): String =
        text.trim().replace('（', '(').replace('）', ')')

    fun resolve(assets: List<Asset>, rawName: String?): Asset? {
        val raw = rawName?.let { normalizeParens(it) }.orEmpty()
        if (raw.isEmpty()) return null
        val active = assets.filterNot { it.isArchived }
        if (active.isEmpty()) return null

        // 1. 精确名匹配（归一化全半角括号，如「农业银行（3077）」==「农业银行(3077)」）
        active.firstOrNull { normalizeParens(it.name).equals(raw, ignoreCase = true) }?.let { return it }

        // 2. 仅去掉卡种词（保留尾号完整性，如「建设银行储蓄卡(3529)」->「建设银行(3529)」，绝不剥离尾号）
        val cardTypeStripped = raw
            .replace(Regex("\\s*(储蓄卡|信用卡|借记卡|银行卡|卡)(?=\\(\\d{2,6}\\)|$)"), "")
            .trim()
        if (cardTypeStripped.isNotEmpty() && cardTypeStripped != raw) {
            active.firstOrNull { normalizeParens(it.name).equals(cardTypeStripped, ignoreCase = true) }?.let { return it }
        }

        // 若原始支付方式带有明确银行卡尾号（如 (3529)），不再盲目退化到无尾号资产或通用别名，
        // 交由用户在界面首次自选并通过 asset_mapping_rules 精确记忆。
        val tailMatch = TAIL_NUMBER_REGEX.find(raw)?.value
        if (tailMatch != null) {
            return active
                .filter {
                    val normAsset = normalizeParens(it.name)
                    normAsset.contains(tailMatch) &&
                        (raw.contains(normAsset, ignoreCase = true) || cardTypeStripped.contains(normAsset, ignoreCase = true))
                }
                .maxByOrNull { it.name.length }
        }

        for (alias in aliases) {
            if (!raw.contains(alias.keyword)) continue
            alias.targets.forEach { target ->
                active.firstOrNull { normalizeParens(it.name).equals(target, ignoreCase = true) }?.let { return it }
            }
        }

        return active
            .filter {
                val normAsset = normalizeParens(it.name)
                if (normAsset == "余额" && raw.contains("余额宝")) false
                else raw.contains(normAsset, ignoreCase = true)
            }
            .maxByOrNull { it.name.length }
    }
}
