package com.taostudio.tapaccounting.logic

import com.taostudio.tapaccounting.data.local.entity.Category

/**
 * 把 AutoAccounting category.js 的分类名折成敲敲记账本地分类。
 *
 * 两边的分类表不完全一致（例如 AA 的“购物”在本地更接近“日用品”），
 * 只做明确映射；找不到就返回 null，让用户自己选，不把陌生分类写进统计。
 */
object CategoryNameResolver {

    /** 键是 AutoAccounting 分类名，值是本地分类名候选（按顺序）。 */
    private val aliases = mapOf(
        "购物" to listOf("日用品", "购物", "其他"),
        "穿戴" to listOf("服饰鞋包", "衣服"),
        "话费网费" to listOf("网费话费", "网络通讯", "网费", "话费"),
        "水电煤" to listOf("水电煤", "水电"),
        "餐饮" to listOf("三餐", "餐饮", "吃的"),
        "三餐" to listOf("三餐", "餐饮", "吃的"),
        "早餐" to listOf("早餐", "三餐", "餐饮", "吃的"),
        "早茶" to listOf("早茶", "三餐", "餐饮", "吃的"),
        "午餐" to listOf("午餐", "三餐", "餐饮", "吃的"),
        "下午茶" to listOf("下午茶", "饮料", "三餐", "吃的"),
        "晚餐" to listOf("晚餐", "三餐", "餐饮", "吃的"),
        "夜宵" to listOf("夜宵", "三餐", "餐饮", "吃的"),
        "水果" to listOf("水果", "吃的"),
        "零食" to listOf("零食", "吃的"),
        "饮料" to listOf("饮料", "喝的"),
        "旅行" to listOf("旅行"),
        "打车" to listOf("打车", "交通"),
        "公交地铁" to listOf("公交地铁", "公交", "地铁", "交通"),
        "交通" to listOf("交通"),
        "医疗" to listOf("医疗", "看病"),
        "娱乐" to listOf("娱乐"),
        "学习" to listOf("学习", "书籍"),
        "住房" to listOf("住房", "房租"),
        "房租" to listOf("房租", "住房"),
        "保险" to listOf("保险"),
        "发红包" to listOf("发红包", "红包", "人情", "社交", "其他"),
        "收红包" to listOf("收红包", "红包", "转账", "其他"),
        "退款" to listOf("退款", "收红包", "红包", "其他"),
        "工资" to listOf("工资", "薪资", "其他"),
        "其他" to listOf("其他"),
    )

    fun resolve(categories: List<Category>, rawName: String?, type: Int): Category? {
        val raw = rawName?.trim().orEmpty()
        if (raw.isEmpty()) return null

        // 本名 / “父 - 子”路径先走统一解析：重名歧义一律不猜（见 CategoryPathResolver）。
        CategoryPathResolver.resolve(categories, type, raw)?.let { return it }

        // 只有精确匹配失败后，才做 AutoAccounting 分类名 → 本地分类的明确别名映射。
        val candidates = categories.filter { it.type == type }
        if (candidates.isEmpty()) return null
        aliases[raw]?.forEach { target ->
            // 别名目标同样只认唯一命中：例如本地有两个「药品」时不要随便挑一个。
            CategoryPathResolver.resolve(candidates, type, target)?.let { return it }
        }
        return null
    }

    /** 返回插件侧通用的显示路径：有父分类时为“父 - 子”，否则为本名。 */
    fun displayPath(categories: List<Category>, category: Category): String =
        CategoryPathResolver.displayPath(categories, category)
}
