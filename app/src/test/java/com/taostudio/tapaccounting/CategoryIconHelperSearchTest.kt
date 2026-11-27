package com.taostudio.tapaccounting

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Wave 3 第 2 项：图标解析纯内存查找（[CategoryIconHelper.findIconInTrees]）。
 *
 * 口径与线上 [CategoryIconHelper.resolveCategoryIcon] 一致：
 * DB 本类型树 → DB 跨类型树（容错）→ 父类名两树 → 内置精确 → 内置模糊 → 三餐兜底。
 * 锁死该口径，防止后续优化改错优先级。
 */
class CategoryIconHelperSearchTest {

    private fun node(name: String, icon: String, vararg subs: CategoryNode): CategoryNode =
        CategoryNode(name, icon, subs.toMutableList())

    private val dbExpense = listOf(
        node("餐饮", "db_food", node("午餐", "db_lunch"), node("晚餐", "")),
        node("交通", "db_traffic")
    )
    private val dbIncome = listOf(
        node("工资", "db_salary")
    )
    private val builtin = listOf(
        node("三餐", "builtin_meal"),
        node("餐饮", "builtin_food", node("早餐", "builtin_breakfast"))
    )

    private fun find(
        leaf: String,
        parent: String = "",
        db: List<CategoryNode> = dbExpense,
        other: List<CategoryNode> = dbIncome
    ): String? = CategoryIconHelper.findIconInTrees(
        leafName = leaf,
        parentName = parent,
        dbTree = db,
        otherTree = other,
        builtin = builtin
    )

    @Test
    fun `leaf in own tree wins`() {
        assertEquals("db_lunch", find("午餐"))
    }

    @Test
    fun `empty icon falls through to cross type or builtin`() {
        // DB 本树「晚餐」图标为空：跨类型树没有 → 父类名没有 → 内置没有 → 模糊命中内置「三餐」？不，
        // 「晚餐」与内置「三餐」互含（"晚餐".contains? "三餐"? no; "三餐".contains("晚餐")? no），
        // 但「晚/饭」触发三餐兜底。
        assertEquals("builtin_meal", find("晚餐"))
    }

    @Test
    fun `cross type tree is fallback`() {
        assertEquals("db_salary", find("工资"))
    }

    @Test
    fun `parent name resolves child without icon`() {
        // 「晚餐」本身无图标时，用父类「餐饮」兜底（DB 本树优先）。
        assertEquals("db_food", find("晚餐", parent = "餐饮"))
    }

    @Test
    fun `builtin exact leaf resolves`() {
        assertEquals("builtin_breakfast", find("早餐"))
    }

    @Test
    fun `meal fallback for breakfast lunch dinner`() {
        assertEquals("builtin_meal", find("夜宵饭"))
    }

    @Test
    fun `unknown returns null`() {
        assertNull(find("火星探险分期"))
    }

    @Test
    fun `empty leaf returns null`() {
        assertNull(find(""))
    }
}
