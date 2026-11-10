package com.taostudio.tapaccounting.capturebridge

import com.taostudio.tapaccounting.data.local.entity.Bill
import com.taostudio.tapaccounting.data.local.entity.Category
import com.taostudio.tapaccounting.logic.RefundImportAction
import com.taostudio.tapaccounting.logic.RefundImportPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * P0-3：普通收入缺分类不再静默落「其他」。
 *
 * [CaptureImportService.resolveImportCategory] 只认显式 categoryId / categoryName；
 * 缺分类返回 null，[CaptureImportService] 上层抛 `missing_category` 让调用方弹分类选择器。
 * `asNormalIncome=true`（退款转普通收入）同样走普通收入校验，不豁免。
 */
class CaptureImportCategoryTest {

    private val categories = listOf(
        Category(id = 1, name = "工资", type = Bill.TYPE_INCOME),
        Category(id = 2, name = "其他", type = Bill.TYPE_INCOME),
        Category(id = 3, name = "三餐", type = Bill.TYPE_EXPENSE),
        Category(id = 4, name = "其他", type = Bill.TYPE_EXPENSE),
    )

    @Test
    fun normalIncomeWithoutCategory_neverFallsBackToOther() {
        assertNull(
            CaptureImportService.resolveImportCategory(
                categories,
                categoryId = null,
                categoryName = null,
                type = Bill.TYPE_INCOME,
            )
        )
        assertNull(
            CaptureImportService.resolveImportCategory(
                categories,
                categoryId = null,
                categoryName = "",
                type = Bill.TYPE_INCOME,
            )
        )
        assertNull(
            CaptureImportService.resolveImportCategory(
                categories,
                categoryId = null,
                categoryName = "   ",
                type = Bill.TYPE_INCOME,
            )
        )
    }

    @Test
    fun normalIncomeWithExplicitCategory_resolves() {
        assertEquals(
            "工资",
            CaptureImportService.resolveImportCategory(
                categories,
                categoryId = null,
                categoryName = "工资",
                type = Bill.TYPE_INCOME,
            )?.name,
        )
        // 显式选「其他」仍然有效：只有缺分类（不给）才拦截。
        assertEquals(
            "其他",
            CaptureImportService.resolveImportCategory(
                categories,
                categoryId = null,
                categoryName = "其他",
                type = Bill.TYPE_INCOME,
            )?.name,
        )
    }

    @Test
    fun normalIncomeWithUnknownCategoryName_returnsNull() {
        assertNull(
            CaptureImportService.resolveImportCategory(
                categories,
                categoryId = null,
                categoryName = "不存在的分类",
                type = Bill.TYPE_INCOME,
            )
        )
    }

    @Test
    fun categoryIdWinsOverName() {
        assertEquals(
            "工资",
            CaptureImportService.resolveImportCategory(
                categories,
                categoryId = 1L,
                categoryName = "其他",
                type = Bill.TYPE_INCOME,
            )?.name,
        )
    }

    @Test
    fun expenseWithoutCategory_returnsNull() {
        assertNull(
            CaptureImportService.resolveImportCategory(
                categories,
                categoryId = null,
                categoryName = null,
                type = Bill.TYPE_EXPENSE,
            )
        )
    }

    @Test
    fun transferNeverRequiresCategory() {
        assertNull(
            CaptureImportService.resolveImportCategory(
                categories,
                categoryId = null,
                categoryName = null,
                type = Bill.TYPE_TRANSFER,
            )
        )
    }

    @Test
    fun asNormalIncomeStillRequiresCategory() {
        // 退款 + asNormalIncome=true 先被决策为普通收入，之后共用普通收入分类校验。
        assertEquals(
            RefundImportAction.AS_NORMAL_INCOME,
            RefundImportPolicy.decide(
                isRefund = true,
                needsRefundLink = true,
                relatedBillId = null,
                asNormalIncome = true,
            ),
        )
        val resolved = CaptureImportService.resolveImportCategory(
            categories,
            categoryId = null,
            categoryName = null,
            type = Bill.TYPE_INCOME,
        )
        // 缺分类 -> null -> 上层抛 missing_category，不写 Other。
        assertNull(resolved)
    }
}
