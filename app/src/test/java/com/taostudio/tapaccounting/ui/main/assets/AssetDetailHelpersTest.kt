package com.taostudio.tapaccounting.ui.main.assets

import com.taostudio.tapaccounting.R
import com.taostudio.tapaccounting.data.local.entity.Bill
import com.taostudio.tapaccounting.logic.PaymentGroups
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [AssetDetailHelpers] 的纯 JVM 单测：只验证从 AssetDetailActivity 抽出的纯函数，
 * 不触碰 Context / View / Room。
 */
class AssetDetailHelpersTest {

    private fun bill(
        type: Int,
        amount: Double,
        subType: Int = Bill.SUBTYPE_NORMAL,
        accountId: Long? = 1L,
        toAccountId: Long? = null,
        currency: String = "CNY",
        exchangeRate: Double = 1.0,
        categoryName: String = "",
        accountName: String = "",
        toAccountName: String = "",
        bookName: String = "日常账本",
        time: Long = 0L,
        originalAmount: Double = amount,
        fee: Double = 0.0,
        remark: String = ""
    ): Bill = Bill(
        type = type,
        subType = subType,
        amount = amount,
        originalAmount = originalAmount,
        currency = currency,
        exchangeRate = exchangeRate,
        accountId = accountId,
        toAccountId = toAccountId,
        categoryName = categoryName,
        accountName = accountName,
        toAccountName = toAccountName,
        bookName = bookName,
        time = time,
        fee = fee,
        remark = remark
    )

    // ---------------------------------------------------------------- 搜索

    @Test
    fun billMatchesQuery_matchesEveryIndexedField() {
        val target = bill(
            type = Bill.TYPE_EXPENSE,
            amount = 1234.56,
            categoryName = "餐饮",
            accountName = "微信零钱",
            toAccountName = "招商银行",
            bookName = "家庭账本",
            remark = "周末聚餐"
        )

        assertTrue(AssetDetailHelpers.billMatchesQuery(target, "1234.56"))
        assertTrue(AssetDetailHelpers.billMatchesQuery(target, "餐饮"))
        assertTrue(AssetDetailHelpers.billMatchesQuery(target, "周末"))
        assertTrue(AssetDetailHelpers.billMatchesQuery(target, "微信"))
        assertTrue(AssetDetailHelpers.billMatchesQuery(target, "招商"))
        assertTrue(AssetDetailHelpers.billMatchesQuery(target, "家庭"))
        assertTrue(AssetDetailHelpers.billMatchesQuery(target, "cny"))
    }

    @Test
    fun billMatchesQuery_isCaseInsensitiveAndRejectsMisses() {
        val target = bill(
            type = Bill.TYPE_EXPENSE,
            amount = 10.0,
            categoryName = "Coffee",
            currency = "USD"
        )

        assertTrue(AssetDetailHelpers.billMatchesQuery(target, "coffee"))
        assertTrue(AssetDetailHelpers.billMatchesQuery(target, "usd"))
        assertFalse(AssetDetailHelpers.billMatchesQuery(target, "交通"))
        assertFalse(AssetDetailHelpers.billMatchesQuery(target, "10.01"))
    }

    // ------------------------------------------------------------ 退款前缀

    @Test
    fun stripRefundPrefix_removesBothSeparatorsAndTrims() {
        assertEquals("餐饮", AssetDetailHelpers.stripRefundPrefix("退款·餐饮"))
        assertEquals("餐饮", AssetDetailHelpers.stripRefundPrefix("退款：餐饮"))
        assertEquals("餐饮", AssetDetailHelpers.stripRefundPrefix("  餐饮  "))
        assertEquals("餐饮", AssetDetailHelpers.stripRefundPrefix("餐饮"))
    }

    @Test
    fun stripRefundPrefix_keepsPrefixWhenNotAtStart() {
        assertEquals("现金退款·餐饮", AssetDetailHelpers.stripRefundPrefix("现金退款·餐饮"))
    }

    // -------------------------------------------------------------- 退款金额

    @Test
    fun refundedAmountInBillCurrency_expenseWithPartialRefund() {
        val target = bill(type = Bill.TYPE_EXPENSE, amount = 70.0, originalAmount = 100.0)
        assertEquals(30.0, AssetDetailHelpers.refundedAmountInBillCurrency(target), 1e-9)
    }

    @Test
    fun refundedAmountInBillCurrency_isZeroForIncomeAndRefundRows() {
        assertEquals(
            0.0,
            AssetDetailHelpers.refundedAmountInBillCurrency(
                bill(type = Bill.TYPE_INCOME, amount = 100.0, originalAmount = 200.0)
            ),
            1e-9
        )
        assertEquals(
            0.0,
            AssetDetailHelpers.refundedAmountInBillCurrency(
                bill(
                    type = Bill.TYPE_INCOME,
                    subType = Bill.SUBTYPE_REFUND,
                    amount = 30.0,
                    originalAmount = 100.0
                )
            ),
            1e-9
        )
    }

    @Test
    fun refundedAmountInBillCurrency_neverGoesNegative() {
        val target = bill(type = Bill.TYPE_EXPENSE, amount = 120.0, originalAmount = 100.0)
        assertEquals(0.0, AssetDetailHelpers.refundedAmountInBillCurrency(target), 1e-9)
    }

    // ------------------------------------------------------------- 原始金额

    @Test
    fun baseOriginalAmount_prefersLargerOfOriginalAndAmount() {
        assertEquals(
            100.0,
            AssetDetailHelpers.baseOriginalAmount(
                bill(type = Bill.TYPE_EXPENSE, amount = 70.0, originalAmount = 100.0)
            ),
            1e-9
        )
        assertEquals(
            120.0,
            AssetDetailHelpers.baseOriginalAmount(
                bill(type = Bill.TYPE_EXPENSE, amount = 120.0, originalAmount = 100.0)
            ),
            1e-9
        )
        assertEquals(
            55.0,
            AssetDetailHelpers.baseOriginalAmount(
                bill(type = Bill.TYPE_EXPENSE, amount = 55.0, originalAmount = 0.0)
            ),
            1e-9
        )
    }

    // --------------------------------------------------------------- 退款文案

    @Test
    fun refundStatusText_fullRefund() {
        val target = bill(type = Bill.TYPE_EXPENSE, amount = 0.0, originalAmount = 100.0)
        assertEquals("已全额退款", AssetDetailHelpers.refundStatusText(target))
    }

    @Test
    fun refundStatusText_partialRefund() {
        val target = bill(type = Bill.TYPE_EXPENSE, amount = 70.0, originalAmount = 100.0)
        val text = AssetDetailHelpers.refundStatusText(target)
        assertTrue(text != null && text.startsWith("已退款"))
        assertTrue(text!!.contains("30"))
    }

    @Test
    fun refundStatusText_none() {
        assertNull(
            AssetDetailHelpers.refundStatusText(
                bill(type = Bill.TYPE_EXPENSE, amount = 100.0, originalAmount = 100.0)
            )
        )
        assertNull(
            AssetDetailHelpers.refundStatusText(
                bill(type = Bill.TYPE_INCOME, amount = 100.0, originalAmount = 200.0)
            )
        )
        assertNull(
            AssetDetailHelpers.refundStatusText(
                bill(
                    type = Bill.TYPE_INCOME,
                    subType = Bill.SUBTYPE_REFUND,
                    amount = 30.0,
                    originalAmount = 30.0
                )
            )
        )
    }

    // ------------------------------------------------------------- 资产归属

    @Test
    fun detailOwnerAssetId_expenseFallsBackToCurrentAsset() {
        assertEquals(
            5L,
            AssetDetailHelpers.detailOwnerAssetId(
                bill(type = Bill.TYPE_EXPENSE, amount = 10.0, accountId = 5L),
                assetId = 1L
            )
        )
        assertEquals(
            1L,
            AssetDetailHelpers.detailOwnerAssetId(
                bill(type = Bill.TYPE_EXPENSE, amount = 10.0, accountId = null),
                assetId = 1L
            )
        )
    }

    @Test
    fun detailOwnerAssetId_transferPrefersTheSideMatchingCurrentAsset() {
        assertEquals(
            1L,
            AssetDetailHelpers.detailOwnerAssetId(
                bill(type = Bill.TYPE_TRANSFER, amount = 10.0, accountId = 2L, toAccountId = 1L),
                assetId = 1L
            )
        )
        assertEquals(
            1L,
            AssetDetailHelpers.detailOwnerAssetId(
                bill(type = Bill.TYPE_TRANSFER, amount = 10.0, accountId = 1L, toAccountId = 2L),
                assetId = 1L
            )
        )
        assertEquals(
            3L,
            AssetDetailHelpers.detailOwnerAssetId(
                bill(type = Bill.TYPE_TRANSFER, amount = 10.0, accountId = 3L, toAccountId = 4L),
                assetId = 1L
            )
        )
        assertEquals(
            7L,
            AssetDetailHelpers.detailOwnerAssetId(
                bill(type = Bill.TYPE_TRANSFER, amount = 10.0, accountId = null, toAccountId = 7L),
                assetId = 1L
            )
        )
    }

    @Test
    fun detailOwnerAssetId_refundUsesAccount() {
        assertEquals(
            9L,
            AssetDetailHelpers.detailOwnerAssetId(
                bill(
                    type = Bill.TYPE_INCOME,
                    subType = Bill.SUBTYPE_REFUND,
                    amount = 30.0,
                    accountId = 9L
                ),
                assetId = 1L
            )
        )
    }

    // --------------------------------------------------------------- 资产流水

    @Test
    fun assetFlow_expenseIsOutflow() {
        val (inflow, outflow) = AssetDetailHelpers.assetFlow(
            bill(type = Bill.TYPE_EXPENSE, amount = 50.0, accountId = 1L),
            assetId = 1L,
            assetCurrency = "CNY"
        )
        assertEquals(0.0, inflow, 1e-9)
        assertEquals(50.0, outflow, 1e-9)
    }

    @Test
    fun assetFlow_incomeIsInflow() {
        val (inflow, outflow) = AssetDetailHelpers.assetFlow(
            bill(type = Bill.TYPE_INCOME, amount = 80.0, accountId = 1L),
            assetId = 1L,
            assetCurrency = "CNY"
        )
        assertEquals(80.0, inflow, 1e-9)
        assertEquals(0.0, outflow, 1e-9)
    }

    @Test
    fun assetFlow_refundIsInflow() {
        val (inflow, outflow) = AssetDetailHelpers.assetFlow(
            bill(
                type = Bill.TYPE_INCOME,
                subType = Bill.SUBTYPE_REFUND,
                amount = 30.0,
                accountId = 1L
            ),
            assetId = 1L,
            assetCurrency = "CNY"
        )
        assertEquals(30.0, inflow, 1e-9)
        assertEquals(0.0, outflow, 1e-9)
    }

    @Test
    fun assetFlow_transferInAndOut() {
        val (inflowIn, outflowIn) = AssetDetailHelpers.assetFlow(
            bill(type = Bill.TYPE_TRANSFER, amount = 100.0, accountId = 2L, toAccountId = 1L),
            assetId = 1L,
            assetCurrency = "CNY"
        )
        assertEquals(100.0, inflowIn, 1e-9)
        assertEquals(0.0, outflowIn, 1e-9)

        val (inflowOut, outflowOut) = AssetDetailHelpers.assetFlow(
            bill(type = Bill.TYPE_TRANSFER, amount = 100.0, accountId = 1L, toAccountId = 2L, fee = 5.0),
            assetId = 1L,
            assetCurrency = "CNY"
        )
        assertEquals(0.0, inflowOut, 1e-9)
        assertEquals(105.0, outflowOut, 1e-9)
    }

    @Test
    fun assetFlow_transferForOtherAssetsContributesNothing() {
        val (inflow, outflow) = AssetDetailHelpers.assetFlow(
            bill(type = Bill.TYPE_TRANSFER, amount = 100.0, accountId = 3L, toAccountId = 4L),
            assetId = 1L,
            assetCurrency = "CNY"
        )
        assertEquals(0.0, inflow, 1e-9)
        assertEquals(0.0, outflow, 1e-9)
    }

    @Test
    fun assetFlow_expenseOnOtherAssetContributesNothing() {
        val (inflow, outflow) = AssetDetailHelpers.assetFlow(
            bill(type = Bill.TYPE_EXPENSE, amount = 50.0, accountId = 9L),
            assetId = 1L,
            assetCurrency = "CNY"
        )
        assertEquals(0.0, inflow, 1e-9)
        assertEquals(0.0, outflow, 1e-9)
    }

    @Test
    fun assetFlow_legacyNullAccountIdStillCountsForCurrentAsset() {
        val (_, expenseOutflow) = AssetDetailHelpers.assetFlow(
            bill(type = Bill.TYPE_EXPENSE, amount = 40.0, accountId = null),
            assetId = 1L,
            assetCurrency = "CNY"
        )
        val (incomeInflow, _) = AssetDetailHelpers.assetFlow(
            bill(type = Bill.TYPE_INCOME, amount = 60.0, accountId = null),
            assetId = 1L,
            assetCurrency = "CNY"
        )
        val (refundInflow, _) = AssetDetailHelpers.assetFlow(
            bill(type = Bill.TYPE_INCOME, subType = Bill.SUBTYPE_REFUND, amount = 15.0, accountId = null),
            assetId = 1L,
            assetCurrency = "CNY"
        )
        assertEquals(40.0, expenseOutflow, 1e-9)
        assertEquals(60.0, incomeInflow, 1e-9)
        assertEquals(15.0, refundInflow, 1e-9)
    }

    // --------------------------------------------------------------- 金额换算

    @Test
    fun amountForAssetRow_usesTransferDirection() {
        assertEquals(
            100.0,
            AssetDetailHelpers.amountForAssetRow(
                bill(type = Bill.TYPE_TRANSFER, amount = 100.0, accountId = 2L, toAccountId = 1L),
                ownerAssetId = 1L,
                assetCurrency = "CNY"
            ),
            1e-9
        )
        assertEquals(
            30.0,
            AssetDetailHelpers.amountForAssetRow(
                bill(
                    type = Bill.TYPE_INCOME,
                    subType = Bill.SUBTYPE_REFUND,
                    amount = 30.0,
                    accountId = 1L
                ),
                ownerAssetId = 1L,
                assetCurrency = "CNY"
            ),
            1e-9
        )
    }

    // --------------------------------------------------------------- 详情公式

    @Test
    fun buildAssetDetailFormula_nullForPlainSameCurrencyExpense() {
        assertNull(
            AssetDetailHelpers.buildAssetDetailFormula(
                bill(type = Bill.TYPE_EXPENSE, amount = 100.0, accountId = 1L),
                ownerAssetId = 1L
            )
        )
    }

    @Test
    fun buildAssetDetailFormula_mentionsRefundAndActualSpend() {
        val text = AssetDetailHelpers.buildAssetDetailFormula(
            bill(type = Bill.TYPE_EXPENSE, amount = 70.0, originalAmount = 100.0, accountId = 1L),
            ownerAssetId = 1L
        )
        assertTrue(text != null && text.contains("退款"))
        assertTrue(text!!.contains("实际支出"))
    }

    @Test
    fun buildAssetDetailFormula_crossCurrencyUsesApproximation() {
        val text = AssetDetailHelpers.buildAssetDetailFormula(
            bill(
                type = Bill.TYPE_EXPENSE,
                amount = 100.0,
                currency = "USD",
                exchangeRate = 1.5,
                accountId = 1L
            ),
            ownerAssetId = 1L
        )
        assertTrue(text != null && text.startsWith("≈"))
    }

    // --------------------------------------------------------------- 合并拦截

    @Test
    fun mergeBlockReason_mapsEveryBlockToItsString() {
        assertEquals(
            R.string.payment_merge_too_few,
            AssetDetailHelpers.mergeBlockReason(PaymentGroups.MergeBlock.TOO_FEW)
        )
        assertEquals(
            R.string.payment_merge_not_income_expense,
            AssetDetailHelpers.mergeBlockReason(PaymentGroups.MergeBlock.NOT_INCOME_EXPENSE)
        )
        assertEquals(
            R.string.payment_merge_other_asset,
            AssetDetailHelpers.mergeBlockReason(PaymentGroups.MergeBlock.OTHER_ASSET)
        )
    }

    // --------------------------------------------------------------- 多选合计

    @Test
    fun buildSelectionSummary_sumsInflowAndOutflow() {
        val selected = listOf(
            bill(type = Bill.TYPE_EXPENSE, amount = 50.0, accountId = 1L),
            bill(type = Bill.TYPE_INCOME, amount = 80.0, accountId = 1L)
        )
        val text = AssetDetailHelpers.buildSelectionSummary(
            selected = selected,
            assetId = 1L,
            assetCurrency = "CNY",
            formatCurrency = "CNY"
        ) { count, outflowText, inflowText -> "$count|$outflowText|$inflowText" }

        assertTrue(text.startsWith("2|"))
        assertTrue(text.contains("50"))
        assertTrue(text.contains("80"))
    }

    @Test
    fun buildSelectionSummary_emptySelection() {
        val text = AssetDetailHelpers.buildSelectionSummary(
            selected = emptyList(),
            assetId = 1L,
            assetCurrency = null,
            formatCurrency = "CNY"
        ) { count, outflowText, inflowText -> "$count|$outflowText|$inflowText" }

        assertTrue(text.startsWith("0|"))
    }
}
