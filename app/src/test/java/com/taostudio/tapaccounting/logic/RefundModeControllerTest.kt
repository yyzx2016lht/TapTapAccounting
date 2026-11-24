package com.taostudio.tapaccounting.logic

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 切片 2：退款模式 ↔ 原账单状态机转换表。
 *
 * 状态机语义（与 `AccountingFormController` 原实现一字对齐）：
 * 进入退款模式 → 未链时拦截保存（P0-4，禁止按普通收入落账）→ 关联原账单后放行 →
 * 显式清除/退出后回到普通模式。只有显式退出后才按普通收入走。
 */
class RefundModeControllerTest {

    @Test
    fun `initial state is normal mode without intercept`() {
        val controller = RefundModeController()
        assertFalse(controller.isInRefundMode())
        assertFalse(controller.shouldInterceptUnlinkedRefund(hasRefundSource = false))
        assertFalse(controller.shouldInterceptUnlinkedRefund(hasRefundSource = true))
    }

    @Test
    fun `enter refund mode intercepts unlinked save`() {
        val controller = RefundModeController()
        controller.enterRefundMode()
        assertTrue(controller.isInRefundMode())
        // 未选原账单：拦截，调用方弹选择器。
        assertTrue(controller.shouldInterceptUnlinkedRefund(hasRefundSource = false))
    }

    @Test
    fun `linked source releases intercept while staying in refund mode`() {
        val controller = RefundModeController()
        controller.enterRefundMode()
        // 选中原账单（调用方落 selectedRefundSourceBill）：放行，但仍在退款模式。
        assertFalse(controller.shouldInterceptUnlinkedRefund(hasRefundSource = true))
        assertTrue(controller.isInRefundMode())
    }

    @Test
    fun `exit refund mode returns to normal income path`() {
        val controller = RefundModeController()
        controller.enterRefundMode()
        controller.exitRefundMode()
        assertFalse(controller.isInRefundMode())
        // 显式退出后按普通收入走，不再拦截。
        assertFalse(controller.shouldInterceptUnlinkedRefund(hasRefundSource = false))
    }

    @Test
    fun `enter is idempotent and exit without enter is safe`() {
        val controller = RefundModeController()
        controller.exitRefundMode()
        assertFalse(controller.isInRefundMode())
        controller.enterRefundMode()
        controller.enterRefundMode()
        assertTrue(controller.isInRefundMode())
        assertTrue(controller.shouldInterceptUnlinkedRefund(hasRefundSource = false))
    }

    @Test
    fun `companion truth table matches P0-4`() {
        // 退款模式 + 无源单 → 拦截。
        assertTrue(RefundModeController.shouldInterceptUnlinkedRefund(true, false))
        // 退款模式 + 有源单 → 放行。
        assertFalse(RefundModeController.shouldInterceptUnlinkedRefund(true, true))
        // 非退款模式 → 一律放行（是否曾经选过源单都不拦截）。
        assertFalse(RefundModeController.shouldInterceptUnlinkedRefund(false, false))
        assertFalse(RefundModeController.shouldInterceptUnlinkedRefund(false, true))
    }
}
