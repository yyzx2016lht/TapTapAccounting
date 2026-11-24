package com.taostudio.tapaccounting.logic

import com.taostudio.tapaccounting.data.local.entity.Bill
import com.taostudio.tapaccounting.logic.CategoryIconPalette.ColorBucket
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CategoryIconPaletteTest {

    private val pastelBuckets = setOf(
        ColorBucket.PASTEL_TERRACOTTA,
        ColorBucket.PASTEL_SLATE_BLUE,
        ColorBucket.PASTEL_AMBER,
        ColorBucket.PASTEL_PLUM,
        ColorBucket.PASTEL_SAGE
    )

    @Test
    fun `mode A semantic maps expense income refund and transfer`() {
        assertEquals(
            ColorBucket.EXPENSE_SEMANTIC,
            CategoryIconPalette.resolveBucket("餐饮 - 午餐", Bill.TYPE_EXPENSE, useCategoryPastel = false)
        )
        assertEquals(
            ColorBucket.EXPENSE_SEMANTIC,
            CategoryIconPalette.resolveBucket("交通", Bill.TYPE_EXPENSE, useCategoryPastel = false)
        )
        assertEquals(
            ColorBucket.INCOME_SEMANTIC,
            CategoryIconPalette.resolveBucket("工资", Bill.TYPE_INCOME, useCategoryPastel = false)
        )
        assertEquals(
            ColorBucket.NEUTRAL,
            CategoryIconPalette.resolveBucket("退款：餐饮 - 午餐", Bill.TYPE_INCOME, isRefund = true, useCategoryPastel = false)
        )
        assertEquals(
            ColorBucket.NEUTRAL,
            CategoryIconPalette.resolveBucket("", Bill.TYPE_TRANSFER, isTransfer = true, useCategoryPastel = false)
        )
        assertEquals(
            ColorBucket.NEUTRAL,
            CategoryIconPalette.resolveBucket("", Bill.TYPE_REPAYMENT, useCategoryPastel = false)
        )
    }

    @Test
    fun `mode B preserves income green and neutral refund or transfer`() {
        assertEquals(
            ColorBucket.INCOME_SEMANTIC,
            CategoryIconPalette.resolveBucket("工资", Bill.TYPE_INCOME, useCategoryPastel = true)
        )
        assertEquals(
            ColorBucket.INCOME_SEMANTIC,
            CategoryIconPalette.resolveBucket("礼金", Bill.TYPE_INCOME, useCategoryPastel = true)
        )
        assertEquals(
            ColorBucket.NEUTRAL,
            CategoryIconPalette.resolveBucket("退款：餐饮 - 晚餐", Bill.TYPE_INCOME, isRefund = true, useCategoryPastel = true)
        )
        assertEquals(
            ColorBucket.NEUTRAL,
            CategoryIconPalette.resolveBucket("转账", Bill.TYPE_TRANSFER, isTransfer = true, useCategoryPastel = true)
        )
        assertEquals(
            ColorBucket.NEUTRAL,
            CategoryIconPalette.resolveBucket("还款", Bill.TYPE_REPAYMENT, useCategoryPastel = true)
        )
    }

    @Test
    fun `mode B maps all five top-level expense keyword groups`() {
        listOf("餐饮", "饮食", "美食", "零食", "咖啡", "奶茶", "买菜", "水果", "三餐").forEach { name ->
            assertEquals(
                "Expected TERRACOTTA for $name",
                ColorBucket.PASTEL_TERRACOTTA,
                CategoryIconPalette.resolveBucket(name, Bill.TYPE_EXPENSE, useCategoryPastel = true)
            )
        }
        listOf("交通", "出行", "汽车", "养车", "旅行", "差旅", "通讯", "网络", "网费", "数码").forEach { name ->
            assertEquals(
                "Expected SLATE_BLUE for $name",
                ColorBucket.PASTEL_SLATE_BLUE,
                CategoryIconPalette.resolveBucket(name, Bill.TYPE_EXPENSE, useCategoryPastel = true)
            )
        }
        listOf("住房", "居住", "房租", "水电", "家居", "居家", "日用", "物业", "办公").forEach { name ->
            assertEquals(
                "Expected AMBER for $name",
                ColorBucket.PASTEL_AMBER,
                CategoryIconPalette.resolveBucket(name, Bill.TYPE_EXPENSE, useCategoryPastel = true)
            )
        }
        listOf("购物", "服饰", "服饰鞋包", "美妆", "丽人", "母婴", "育儿", "宠物", "礼金", "人情").forEach { name ->
            assertEquals(
                "Expected PLUM for $name",
                ColorBucket.PASTEL_PLUM,
                CategoryIconPalette.resolveBucket(name, Bill.TYPE_EXPENSE, useCategoryPastel = true)
            )
        }
        listOf("娱乐", "运动", "健身", "学习", "教育", "医疗", "健康", "慈善", "公益", "捐赠").forEach { name ->
            assertEquals(
                "Expected SAGE for $name",
                ColorBucket.PASTEL_SAGE,
                CategoryIconPalette.resolveBucket(name, Bill.TYPE_EXPENSE, useCategoryPastel = true)
            )
        }
    }

    @Test
    fun `mode B extracts top-level segment across all separators`() {
        assertEquals("餐饮", CategoryIconPalette.extractTopLevelCategory("餐饮 > 咖啡"))
        assertEquals("交通", CategoryIconPalette.extractTopLevelCategory("交通 - 打车"))
        assertEquals("住房", CategoryIconPalette.extractTopLevelCategory("住房/::/物业"))
        assertEquals("购物", CategoryIconPalette.extractTopLevelCategory("购物 · 美妆"))
        assertEquals("三餐", CategoryIconPalette.extractTopLevelCategory("三餐-晚餐"))

        // Top-level segment determines the bucket even when child contains another bucket's keyword
        assertEquals(
            ColorBucket.PASTEL_AMBER,
            CategoryIconPalette.resolveBucket("住房 > 咖啡厅装修", Bill.TYPE_EXPENSE, useCategoryPastel = true)
        )
        assertEquals(
            ColorBucket.PASTEL_SLATE_BLUE,
            CategoryIconPalette.resolveBucket("交通/::/机场零食", Bill.TYPE_EXPENSE, useCategoryPastel = true)
        )
    }

    @Test
    fun `mode B deterministically hashes unmatched custom categories into pastel buckets`() {
        val customA1 = CategoryIconPalette.resolveBucket("兴趣爱好 - 摄影", Bill.TYPE_EXPENSE, useCategoryPastel = true)
        val customA2 = CategoryIconPalette.resolveBucket("兴趣爱好 > 乐高", Bill.TYPE_EXPENSE, useCategoryPastel = true)
        val blankBucket = CategoryIconPalette.resolveBucket("", Bill.TYPE_EXPENSE, useCategoryPastel = true)
        val otherBucket = CategoryIconPalette.resolveBucket("其他", Bill.TYPE_EXPENSE, useCategoryPastel = true)

        assertTrue(customA1 in pastelBuckets)
        assertEquals(customA1, customA2)
        assertTrue(blankBucket in pastelBuckets)
        assertTrue(otherBucket in pastelBuckets)
    }
}
