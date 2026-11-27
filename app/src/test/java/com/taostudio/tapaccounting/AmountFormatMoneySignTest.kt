package com.taostudio.tapaccounting

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Wave 3 第 4 项：金额口径收口。
 *
 * 不变量：
 * - [AmountFormatHelper.formatMoney] 负号恒在币种符号前（`-¥11.00`，不是 `¥-11.00`），
 *   收入 `includePlus` 时为 `+¥11.00`；
 * - [AmountFormatHelper.formatCents] 与旧 `"¥%.2f"` 分转元口径一致（正数），
 *   负数同样保证负号前置。
 */
class AmountFormatMoneySignTest {

    @Test
    fun `formatMoney puts minus before symbol`() {
        assertEquals("-¥11.00", AmountFormatHelper.formatMoney(-11.0, "¥", useGrouping = false))
        assertEquals("¥11.00", AmountFormatHelper.formatMoney(11.0, "¥", useGrouping = false))
        assertEquals("¥0.00", AmountFormatHelper.formatMoney(0.0, "¥", useGrouping = false))
        assertEquals("-¥0.01", AmountFormatHelper.formatMoney(-0.01, "¥", useGrouping = false))
    }

    @Test
    fun `formatMoney includePlus`() {
        assertEquals("+¥11.00", AmountFormatHelper.formatMoney(11.0, "¥", includePlus = true, useGrouping = false))
        assertEquals("-¥11.00", AmountFormatHelper.formatMoney(-11.0, "¥", includePlus = true, useGrouping = false))
        assertEquals("¥0.00", AmountFormatHelper.formatMoney(0.0, "¥", includePlus = true, useGrouping = false))
    }

    @Test
    fun `formatMoney groups thousands`() {
        assertEquals("-¥1,420.19", AmountFormatHelper.formatMoney(-1420.19, "¥", useGrouping = true))
        assertEquals("¥1,420.19", AmountFormatHelper.formatMoney(1420.19, "¥", useGrouping = true))
    }

    @Test
    fun `formatCents matches yuan formatting`() {
        assertEquals("¥1.99", AmountFormatHelper.formatCents(199L, useGrouping = false))
        assertEquals("¥0.00", AmountFormatHelper.formatCents(0L, useGrouping = false))
        assertEquals("-¥1.99", AmountFormatHelper.formatCents(-199L, useGrouping = false))
    }
}
