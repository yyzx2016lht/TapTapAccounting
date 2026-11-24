package com.taostudio.tapaccounting.capture.notify

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * 气泡窗口几何 + 状态机策略的纯逻辑单测。
 *
 * 覆盖 Batch 3 的 P0：竖→横 / 横→竖旋转后宽度与胶囊位置必须重新计算、
 * 胶囊始终保持左右贴边语义并留在安全区内、拖动关闭目标跟随新屏幕，
 * 以及「归类中可以收起」这条状态机策略。
 */
class BubbleWindowGeometryTest {

    private val density = 3.0f
    private val windowW = (104 * density).toInt()   // 312
    private val windowH = (50 * density).toInt()    // 150
    private val edgeMargin = (6 * density).toInt()  // 18
    private val safeTop = (24 * density).toInt()    // 72
    private val safeBottom = (24 * density).toInt() // 72

    @Test
    fun `portrait card width is about 92 percent of screen`() {
        val width = BubbleWindowGeometry.computeCardWidth(1080, density)

        assertEquals((1080 * 0.92f).toInt(), width)
        assertTrue(width in 972..1000)
    }

    @Test
    fun `landscape card width is capped at 420dp instead of being squeezed`() {
        // 2400 宽的横屏：92% 会得到 2208，必须封顶 420dp=1260，避免溢出。
        val width = BubbleWindowGeometry.computeCardWidth(2400, density)

        assertEquals(1260, width)
        assertTrue(width <= (420 * density).toInt() + 1)
        // 也不能瘦成 41% 怪窄条。
        assertTrue(width > 2400 * 0.5f)
    }

    @Test
    fun `card width is recomputed from real screen size instead of captured size`() {
        val portrait = BubbleWindowGeometry.computeCardWidth(1080, density)
        val landscape = BubbleWindowGeometry.computeCardWidth(2400, density)

        assertTrue(landscape > portrait)
    }

    @Test
    fun `right anchored pill stays on the right edge after portrait to landscape`() {
        val portrait = BubbleWindowGeometry.clampPeekPosition(
            anchorRight = true,
            verticalFraction = 0.9f,
            screenW = 1080,
            screenH = 2400,
            windowW = windowW,
            windowH = windowH,
            edgeMargin = edgeMargin,
            safeTop = safeTop,
            safeBottom = safeBottom,
        )
        assertEquals(1080 - windowW - edgeMargin, portrait.first)

        val landscape = BubbleWindowGeometry.clampPeekPosition(
            anchorRight = true,
            verticalFraction = 0.9f,
            screenW = 2400,
            screenH = 1080,
            windowW = windowW,
            windowH = windowH,
            edgeMargin = edgeMargin,
            safeTop = safeTop,
            safeBottom = safeBottom,
        )
        assertEquals(2400 - windowW - edgeMargin, landscape.first)
        assertTrue(landscape.second in safeTop..(1080 - windowH - safeBottom))
    }

    @Test
    fun `left anchored pill stays on the left edge after landscape to portrait`() {
        val landscape = BubbleWindowGeometry.clampPeekPosition(
            anchorRight = false,
            verticalFraction = 0.3f,
            screenW = 2400,
            screenH = 1080,
            windowW = windowW,
            windowH = windowH,
            edgeMargin = edgeMargin,
            safeTop = safeTop,
            safeBottom = safeBottom,
        )
        assertEquals(edgeMargin, landscape.first)

        val portrait = BubbleWindowGeometry.clampPeekPosition(
            anchorRight = false,
            verticalFraction = 0.3f,
            screenW = 1080,
            screenH = 2400,
            windowW = windowW,
            windowH = windowH,
            edgeMargin = edgeMargin,
            safeTop = safeTop,
            safeBottom = safeBottom,
        )
        assertEquals(edgeMargin, portrait.first)
        assertTrue(portrait.second in safeTop..(2400 - windowH - safeBottom))
    }

    @Test
    fun `pill never leaves the safe area even with out of range fraction`() {
        val top = BubbleWindowGeometry.clampPeekPosition(
            anchorRight = false,
            verticalFraction = -5f,
            screenW = 1080,
            screenH = 2400,
            windowW = windowW,
            windowH = windowH,
            edgeMargin = edgeMargin,
            safeTop = safeTop,
            safeBottom = safeBottom,
        )
        val bottom = BubbleWindowGeometry.clampPeekPosition(
            anchorRight = true,
            verticalFraction = 5f,
            screenW = 1080,
            screenH = 2400,
            windowW = windowW,
            windowH = windowH,
            edgeMargin = edgeMargin,
            safeTop = safeTop,
            safeBottom = safeBottom,
        )

        assertEquals(safeTop, top.second)
        assertEquals(2400 - windowH - safeBottom, bottom.second)
    }

    @Test
    fun `vertical fraction round trips through rotation`() {
        val portraitY = BubbleWindowGeometry.clampPeekPosition(
            anchorRight = true,
            verticalFraction = 0.62f,
            screenW = 1080,
            screenH = 2400,
            windowW = windowW,
            windowH = windowH,
            edgeMargin = edgeMargin,
            safeTop = safeTop,
            safeBottom = safeBottom,
        ).second

        val fraction = BubbleWindowGeometry.verticalFractionFor(
            centerY = portraitY + windowH / 2,
            screenH = 2400,
            windowH = windowH,
            safeTop = safeTop,
            safeBottom = safeBottom,
        )
        assertTrue(abs(fraction - 0.62f) < 0.01f)

        val landscapeY = BubbleWindowGeometry.clampPeekPosition(
            anchorRight = true,
            verticalFraction = fraction,
            screenW = 2400,
            screenH = 1080,
            windowW = windowW,
            windowH = windowH,
            edgeMargin = edgeMargin,
            safeTop = safeTop,
            safeBottom = safeBottom,
        ).second
        assertTrue(landscapeY in safeTop..(1080 - windowH - safeBottom))
    }

    @Test
    fun `drop target center follows the current screen size`() {
        val portrait = BubbleWindowGeometry.dropTargetCenter(1080, 2400, density)
        val landscape = BubbleWindowGeometry.dropTargetCenter(2400, 1080, density)

        assertEquals(540f, portrait.first, 0.001f)
        assertEquals(2148f, portrait.second, 0.001f)
        assertEquals(1200f, landscape.first, 0.001f)
        assertEquals(828f, landscape.second, 0.001f)
    }

    @Test
    fun `classifying state can collapse while busy`() {
        // P0-3：AI 归类中必须允许收起，busy 只阻止重复提交。
        assertTrue(BubbleStatePolicy.canCollapse(BubbleState.CLASSIFYING, busy = true))
        assertTrue(BubbleStatePolicy.canCollapse(BubbleState.CLASSIFYING))
        assertTrue(BubbleStatePolicy.canCollapse(BubbleState.SUMMARY))
        assertTrue(BubbleStatePolicy.canCollapse(BubbleState.INPUT))
        assertTrue(BubbleStatePolicy.canCollapse(BubbleState.RESULT, busy = true))
        assertFalse(BubbleStatePolicy.canCollapse(BubbleState.SPLIT))
        assertFalse(BubbleStatePolicy.canCollapse(BubbleState.RECORDED))
    }
}
