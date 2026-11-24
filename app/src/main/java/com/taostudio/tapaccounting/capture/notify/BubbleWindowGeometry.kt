package com.taostudio.tapaccounting.capture.notify

import kotlin.math.roundToInt

/**
 * 付款气泡 / 收起胶囊 / 拖动关闭目标的窗口几何计算。
 *
 * 抽成纯函数是为了两件事：
 * 1. 横竖屏切换时每次都按当前屏幕尺寸重新算，绝不沿用创建窗口时锁死的宽高；
 * 2. 可以在 JVM 单测里直接验证旋转前后的边界与贴边语义，不需要真机。
 */
internal object BubbleWindowGeometry {

    /** 竖屏取屏幕 92%，横屏封顶 420dp，避免横屏时被拉成一条窄带。 */
    const val CARD_WIDTH_RATIO = 0.92f
    const val CARD_MAX_WIDTH_DP = 420f

    /** 胶囊默认贴右边缘。 */
    const val DEFAULT_ANCHOR_RIGHT = true

    /** 胶囊默认纵向位置：接近屏幕下方但不贴底（与旧版「离底约 84dp」观感一致）。 */
    const val DEFAULT_VERTICAL_FRACTION = 0.9f

    /** 拖动关闭目标离屏幕底部的高度。 */
    const val DROP_TARGET_BOTTOM_DP = 84f

    fun computeCardWidth(screenWidthPx: Int, density: Float): Int {
        val byRatio = (screenWidthPx * CARD_WIDTH_RATIO).toInt()
        val byMaxDp = (CARD_MAX_WIDTH_DP * density + 0.5f).toInt()
        return minOf(byRatio, byMaxDp).coerceAtLeast(1)
    }

    /**
     * 按「吸附边 + 纵向比例」还原胶囊位置，并夹紧在安全区内。
     *
     * 纵向比例 0 表示安全区顶部、1 表示安全区底部，
     * 这样竖→横、横→竖都不会因为沿用绝对像素而跑到屏幕外。
     */
    fun clampPeekPosition(
        anchorRight: Boolean,
        verticalFraction: Float,
        screenW: Int,
        screenH: Int,
        windowW: Int,
        windowH: Int,
        edgeMargin: Int,
        safeTop: Int,
        safeBottom: Int,
    ): Pair<Int, Int> {
        val maxX = (screenW - windowW).coerceAtLeast(0)
        val x = if (anchorRight) {
            (screenW - windowW - edgeMargin).coerceIn(0, maxX)
        } else {
            edgeMargin.coerceIn(0, maxX)
        }

        val top = safeTop.coerceAtLeast(0)
        val maxY = (screenH - windowH - safeBottom.coerceAtLeast(0)).coerceAtLeast(top)
        val usable = (maxY - top).coerceAtLeast(0)
        val fraction = verticalFraction.coerceIn(0f, 1f)
        val y = if (usable == 0) top else top + (usable * fraction).roundToInt()
        return x to y.coerceIn(top, maxY)
    }

    /** 把当前胶囊中心 y 换算成 0..1 的纵向比例，供旋转后还原。 */
    fun verticalFractionFor(
        centerY: Int,
        screenH: Int,
        windowH: Int,
        safeTop: Int,
        safeBottom: Int,
    ): Float {
        val top = safeTop.coerceAtLeast(0)
        val maxY = (screenH - windowH - safeBottom.coerceAtLeast(0)).coerceAtLeast(top)
        val usable = maxY - top
        if (usable <= 0) return 0f
        return ((centerY - windowH / 2 - top).toFloat() / usable).coerceIn(0f, 1f)
    }

    /** 拖动关闭目标的中心点：每次按当前屏幕实时计算，旋转后自动回到新底部。 */
    fun dropTargetCenter(screenW: Int, screenH: Int, density: Float): Pair<Float, Float> {
        val bottomOffset = (DROP_TARGET_BOTTOM_DP * density + 0.5f).toInt()
        return screenW / 2f to (screenH - bottomOffset).toFloat()
    }
}
