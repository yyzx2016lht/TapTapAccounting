package com.taostudio.tapaccounting.ui.dialog

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 左右弹窗共享外壳（StatsBottomSheetHost）高度口径回归：
 * 两张弹窗必须 100% 同高、同宽贴底，高度计算纯函数可单测。
 */
class StatsBottomSheetHostTest {

    @Test
    fun `sheet height uses 0_80 ratio on available area`() {
        // 1080x2400，状态栏 80，导航栏 120：可用 2200，0.8 -> 1760
        assertEquals(
            (2200 * 0.80f).toInt(),
            StatsBottomSheetHost.computeSheetHeightPx(2400, 80, 120)
        )
    }

    @Test
    fun `sheet height coerces tiny screens to at least ratio floor`() {
        // 可用高度被刘海吃掉时，按 0.8 屏保底，不会贴成一条缝。
        val h = StatsBottomSheetHost.computeSheetHeightPx(1000, 900, 200)
        assertEquals((1000 * 0.80f * 0.80f).toInt(), h)
        assertTrue(h >= 1)
    }

    @Test
    fun `sheet height rejects non-positive display`() {
        assertEquals(0, StatsBottomSheetHost.computeSheetHeightPx(0, 0, 0))
        assertEquals(0, StatsBottomSheetHost.computeSheetHeightPx(-100, 0, 0))
    }

    @Test
    fun `sheet height ratio is shared constant 0_80`() {
        assertEquals(0.80f, StatsBottomSheetHost.SHEET_HEIGHT_RATIO, 0.0001f)
        val left = StatsBottomSheetHost.computeSheetHeightPx(
            2400, 80, 120, StatsBottomSheetHost.SHEET_HEIGHT_RATIO
        )
        val right = StatsBottomSheetHost.computeSheetHeightPx(
            2400, 80, 120, StatsBottomSheetHost.SHEET_HEIGHT_RATIO
        )
        assertEquals(left, right)
    }
}
