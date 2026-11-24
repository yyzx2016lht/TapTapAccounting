package com.taostudio.tapaccounting.capture.notify

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 切片 4：peek 生命周期状态机（截止调度、抑制引用计数、恢复规则、消退守卫）。
 *
 * 锁定的不变量（与 `CaptureBubbleManager` 原实现一字对齐）：
 * - 60 秒硬截止只在第一次出现时定，拖动/吸附/展开再收起都不续期；
 * - 普通收起剩余不足 20 秒续到 45 秒，AI 后台运行时不续期；
 * - 抑制压栈/弹栈对称，全部解除且未过期才恢复，过期直接消退；
 * - 选图 60 秒未返回自动销毁隐形窗口。
 * 用假时钟，不依赖 WindowManager。
 */
class BubblePeekControllerTest {

    private class FakeClock(var now: Long = 1_000_000L) {
        fun advance(ms: Long) {
            now += ms
        }
    }

    private fun controller(clock: FakeClock) = BubblePeekController(clock = { clock.now })

    // ── 截止调度 ──

    @Test
    fun `first peek gets sixty second deadline`() {
        val clock = FakeClock()
        val c = controller(clock)
        assertFalse(c.hasDeadline())
        c.ensureDeadline(isBusy = false)
        assertTrue(c.hasDeadline())
        assertEquals(60_000L, c.remainingMs())
    }

    @Test
    fun `ensureDeadline never renews an active deadline`() {
        val clock = FakeClock()
        val c = controller(clock)
        c.ensureDeadline(isBusy = false)
        clock.advance(10_000L)
        c.ensureDeadline(isBusy = false)
        assertEquals(50_000L, c.remainingMs())
    }

    @Test
    fun `renew threshold extends to forty five seconds when low`() {
        val clock = FakeClock()
        val c = controller(clock)
        c.ensureDeadline(isBusy = false)
        clock.advance(45_000L) // 剩余 15 秒 < 20 秒阈值
        c.ensureDeadline(isBusy = false)
        assertEquals(45_000L, c.remainingMs())
    }

    @Test
    fun `busy session does not renew`() {
        val clock = FakeClock()
        val c = controller(clock)
        c.ensureDeadline(isBusy = false)
        clock.advance(45_000L)
        c.ensureDeadline(isBusy = true)
        assertEquals(15_000L, c.remainingMs())
    }

    @Test
    fun `expiry detection and manual clear`() {
        val clock = FakeClock()
        val c = controller(clock)
        c.ensureDeadline(isBusy = false)
        assertFalse(c.isExpired())
        clock.advance(60_000L)
        assertTrue(c.isExpired())
        assertEquals(0L, c.remainingMs())
        c.clearDeadline()
        assertFalse(c.hasDeadline())
        assertFalse(c.isExpired())
    }

    // ── 抑制引用计数对称 ──

    @Test
    fun `suspend resume push pop symmetry`() {
        val c = controller(FakeClock())
        assertEquals(BubblePeekController.SuspendOutcome.HIDE, c.suspend("overlay"))
        // 同一 reason 重复压栈直接忽略。
        assertEquals(BubblePeekController.SuspendOutcome.IGNORED, c.suspend("overlay"))
        assertEquals(1, c.suppressorCount)
        // 第二个 reason 只抑制，不重复隐藏。
        assertEquals(BubblePeekController.SuspendOutcome.SUPPRESSED, c.suspend("picker"))
        assertEquals(2, c.suppressorCount)
        // 未压过的 reason 弹栈直接忽略。
        assertEquals(BubblePeekController.ResumeOutcome.Ignored, c.resume("unknown"))
        // 未清完保持隐藏。
        assertEquals(BubblePeekController.ResumeOutcome.StayHidden, c.resume("overlay"))
        assertEquals(1, c.suppressorCount)
        // 全部解除恢复显示。
        assertEquals(BubblePeekController.ResumeOutcome.Show, c.resume("picker"))
        assertEquals(0, c.suppressorCount)
    }

    @Test
    fun `resume without prior suspend is ignored`() {
        val c = controller(FakeClock())
        assertEquals(BubblePeekController.ResumeOutcome.Ignored, c.resume("overlay"))
        assertEquals(BubblePeekController.ResumeOutcome.Ignored, c.resume("picker"))
    }

    @Test
    fun `resume after expiry dismisses without flashing`() {
        val clock = FakeClock()
        val c = controller(clock)
        c.ensureDeadline(isBusy = false)
        c.suspend("picker")
        clock.advance(61_000L)
        // 过期后弹栈：直接走消退，deadline 一并清零。
        assertEquals(BubblePeekController.ResumeOutcome.ExpiredDismiss, c.resume("picker"))
        assertFalse(c.hasDeadline())
        assertEquals(0, c.suppressorCount)
    }

    @Test
    fun `fresh suspend resume cycle without deadline shows`() {
        val c = controller(FakeClock())
        c.suspend("overlay")
        assertEquals(BubblePeekController.ResumeOutcome.Show, c.resume("overlay"))
    }

    // ── 销毁排期决策 ──

    @Test
    fun `dismiss decision table`() {
        val clock = FakeClock()
        val c = controller(clock)
        // 无胶囊：保持。
        assertEquals(BubblePeekController.DismissDecision.Hold, c.peekDismissDecision(hasPeekView = false))
        // 未计时：保持。
        assertEquals(BubblePeekController.DismissDecision.Hold, c.peekDismissDecision(hasPeekView = true))
        c.ensureDeadline(isBusy = false)
        // 正常：按剩余排期。
        assertEquals(
            BubblePeekController.DismissDecision.Schedule(60_000L),
            c.peekDismissDecision(hasPeekView = true),
        )
        // 抑制中：保持。
        c.suspend("overlay")
        assertEquals(BubblePeekController.DismissDecision.Hold, c.peekDismissDecision(hasPeekView = true))
        c.resume("overlay")
        // 耗尽：立即消退。
        clock.advance(60_000L)
        assertEquals(BubblePeekController.DismissDecision.FireNow, c.peekDismissDecision(hasPeekView = true))
    }

    // ── 选图超时与卡片隐藏标记 ──

    @Test
    fun `picker timeout fires while hidden or suppressed`() {
        val c = controller(FakeClock())
        assertFalse(c.shouldDismissOnPickerTimeout())
        c.markCardHiddenForPicker(flagsBefore = 1)
        assertTrue(c.isCardHiddenForPicker())
        assertTrue(c.shouldDismissOnPickerTimeout())
        // 取回标记后恢复隐藏前 flags 并清除标记。
        assertEquals(1, c.consumeCardHiddenForPicker())
        assertFalse(c.isCardHiddenForPicker())
        assertFalse(c.shouldDismissOnPickerTimeout())
        // picker 抑制仍在也触发。
        c.suspend("picker")
        assertTrue(c.shouldDismissOnPickerTimeout())
        c.resume("picker")
        assertFalse(c.shouldDismissOnPickerTimeout())
        // 未隐藏返回 null。
        assertEquals(null, c.consumeCardHiddenForPicker())
    }

    @Test
    fun `suppress flags save and read back`() {
        val c = controller(FakeClock())
        assertEquals(0, c.flagsBeforeSuppress())
        c.saveFlagsBeforeSuppress(42)
        assertEquals(42, c.flagsBeforeSuppress())
    }

    // ── 生命周期清零 ──

    @Test
    fun `clearLifecycle resets deadline suppressors and card flag`() {
        val clock = FakeClock()
        val c = controller(clock)
        c.ensureDeadline(isBusy = false)
        c.suspend("overlay")
        c.markCardHiddenForPicker(flagsBefore = 8)
        c.clearLifecycle()
        assertFalse(c.hasDeadline())
        assertEquals(0, c.suppressorCount)
        assertFalse(c.isCardHiddenForPicker())
        assertEquals(null, c.consumeCardHiddenForPicker())
        assertFalse(c.shouldDismissOnPickerTimeout())
    }

    @Test
    fun `anchor defaults match geometry`() {
        val c = controller(FakeClock())
        assertEquals(BubbleWindowGeometry.DEFAULT_ANCHOR_RIGHT, c.anchoredRight)
        assertEquals(BubbleWindowGeometry.DEFAULT_VERTICAL_FRACTION, c.verticalFraction, 0f)
    }
}
