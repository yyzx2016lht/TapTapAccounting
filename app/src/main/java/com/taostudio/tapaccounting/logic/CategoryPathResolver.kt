package com.taostudio.tapaccounting.logic

import com.taostudio.tapaccounting.data.local.entity.Category

/**
 * 分类展示路径 → 本地分类的统一解析器。
 *
 * ## 为什么必须收口到一处
 *
 * 二级分类名不唯一：「宠物 - 药品」和「医疗 - 药品」叶子名都叫「药品」。
 * 任何按名字反查分类的实现只要退化成「按叶子名取第一条」，就会把宠物用药记进医疗，
 * 而且错得很安静——账单挂在第一个同名分类上，统计与预算都跟着错。
 *
 * ## 规则
 *
 * 1. 整串是本名（唯一）→ 命中，兼容 `Wi-Fi` 这种自带连字符的分类名；
 * 2. 带父级路径 → 按 `(父名, 子名)` 精确匹配；
 * 3. 父级对不上（分类被移动/父级被删）→ 只有叶子名在同类型下**唯一**才接受；
 * 4. 重名歧义、类型不符、空路径 → 返回 null，把选择权交回用户。
 *
 * 第 3、4 条与 [UncategorizedBillRelinker] 的「不猜」策略一致：宁可留空，不能挂错。
 */
object CategoryPathResolver {

    /** 路径分隔符（不含裸连字符，避免切开 `Wi-Fi` 这类名字）。 */
    private val safeSeparators = Regex("\\s*(?:/:::/|/::/|>|›|/|\\\\|\\||::|:|·)\\s*")

    /** 宽松连字符：只在安全分隔符没切出路径时才用（兼容 `吃的-买菜`）。 */
    private val looseHyphen = Regex("\\s*-\\s*")

    /** 返回分类在树里的展示路径：有父级时为 `父 - 子`，否则为本名。 */
    fun displayPath(categories: List<Category>, category: Category): String {
        val parent = category.parentId?.let { pid -> categories.firstOrNull { it.id == pid } }
        return if (parent != null) {
            "${parent.name}${CategoryNameNormalizer.UNIFIED_CHILD_SEPARATOR}${category.name}"
        } else {
            category.name
        }
    }

    /**
     * 把 [rawPath]（本名或 `父 - 子` 路径）解析成 [type] 下的分类；无法唯一确定时返回 null。
     */
    fun resolve(categories: List<Category>, type: Int, rawPath: String?): Category? {
        val raw = rawPath?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val candidates = categories.filter { it.type == type }
        if (candidates.isEmpty()) return null

        // 1. 整串就是本名：唯一才算命中。同名歧义直接判不了，不要挑第一条。
        val byName = candidates.filter { it.name.equals(raw, ignoreCase = true) }
        when {
            byName.size == 1 -> return byName.single()
            byName.size > 1 -> return null
        }

        val parts = splitPath(raw)
        if (parts.isEmpty()) return null
        val leaf = parts.last()

        // 2. 有父级：父子都要对上，这是唯一能区分「宠物 - 药品 / 医疗 - 药品」的依据。
        if (parts.size >= 2) {
            val parentName = parts[parts.size - 2]
            val byId = categories.associateBy { it.id }
            val matched = candidates.filter { candidate ->
                candidate.name.equals(leaf, ignoreCase = true) &&
                    candidate.parentId?.let(byId::get)?.name?.equals(parentName, ignoreCase = true) == true
            }
            when {
                matched.size == 1 -> return matched.single()
                matched.size > 1 -> return null
            }
        }

        // 3. 父级没命中：叶子名唯一才收，重名宁可留空。
        return uniqueLeaf(candidates, leaf)
    }

    private fun uniqueLeaf(candidates: List<Category>, leaf: String): Category? {
        val uniqueByLeaf = UncategorizedBillRelinker.uniqueLeafTypeIndex(candidates)
        val id = uniqueByLeaf.entries
            .firstOrNull { it.key.first.equals(leaf, ignoreCase = true) }
            ?.value
            ?: return null
        return candidates.firstOrNull { it.id == id }
    }

    /**
     * 切分展示路径。先用安全分隔符（`/`、`>`、`/::/` 等）；切不出路径时再用连字符，
     * 这样 `吃的-买菜` 能解析，而 `Wi-Fi` 这种自带连字符的本名不会被拆错。
     */
    private fun splitPath(raw: String): List<String> {
        val text = CategoryNameNormalizer.stripRefundPrefix(raw)
        if (text.isBlank()) return emptyList()
        val primary = text.split(safeSeparators).map { it.trim() }.filter { it.isNotEmpty() }
        if (primary.size > 1) return primary
        val loose = text.split(looseHyphen).map { it.trim() }.filter { it.isNotEmpty() }
        return if (loose.size > 1) loose else primary
    }
}
