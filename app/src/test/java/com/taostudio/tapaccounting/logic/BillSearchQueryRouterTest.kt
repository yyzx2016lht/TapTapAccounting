package com.taostudio.tapaccounting.logic

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wave 3 第 3 项：搜索关键词路由。
 *
 * 不变量：纯文本关键词永远不触发金额格式化匹配（Room 侧 `PRINTF/CAST`、
 * 内存侧 5 次 `String.format`），只有含数字/小数点的关键词才走金额分支。
 */
class BillSearchQueryRouterTest {

    @Test
    fun `pure text never matches amount`() {
        assertFalse(BillSearchQueryRouter.matchesAmountQuery(""))
        assertFalse(BillSearchQueryRouter.matchesAmountQuery("   "))
        assertFalse(BillSearchQueryRouter.matchesAmountQuery("餐饮"))
        assertFalse(BillSearchQueryRouter.matchesAmountQuery("星巴克"))
        assertFalse(BillSearchQueryRouter.matchesAmountQuery("退款：餐饮 - 午餐"))
        assertFalse(BillSearchQueryRouter.matchesAmountQuery("微信"))
    }

    @Test
    fun `digit or dot triggers amount branch`() {
        assertTrue(BillSearchQueryRouter.matchesAmountQuery("123"))
        assertTrue(BillSearchQueryRouter.matchesAmountQuery("12.5"))
        assertTrue(BillSearchQueryRouter.matchesAmountQuery(".5"))
        assertTrue(BillSearchQueryRouter.matchesAmountQuery("v2"))
        assertTrue(BillSearchQueryRouter.matchesAmountQuery("8块"))
        assertTrue(BillSearchQueryRouter.matchesAmountQuery("12,50"))
    }

    @Test
    fun `skip flag is and of both forms`() {
        // 纯文本：跳过金额格式化
        assertTrue(BillSearchQueryRouter.shouldSkipAmountMatch("餐饮", "餐饮"))
        // 任一形式含数字/小数点：不跳过
        assertFalse(BillSearchQueryRouter.shouldSkipAmountMatch("12", "12"))
        assertFalse(BillSearchQueryRouter.shouldSkipAmountMatch("餐饮", "12"))
        assertFalse(BillSearchQueryRouter.shouldSkipAmountMatch("12", "12.00"))
        assertFalse(BillSearchQueryRouter.shouldSkipAmountMatch("12,5", "12.5"))
        // 空关键词：过滤器短路在前，这里同样视为可跳过
        assertTrue(BillSearchQueryRouter.shouldSkipAmountMatch("", ""))
    }
}
