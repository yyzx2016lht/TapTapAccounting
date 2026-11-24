package com.taostudio.tapaccounting.ui.common

import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.view.animation.Interpolator
import kotlin.math.abs
import kotlin.math.min

/**
 * 把任意顶部把手（或整个顶部拖拽区）绑定成真正的 drag-to-dismiss 手势。
 *
 * 普通 `Dialog` / `WindowManager` 浮层没有 `BottomSheetBehavior`，把手上如果没有
 * 手势监听就是「假拖拽条」。这里复刻 LedgerViewScopeDialog 的手写实现并补齐：
 * - 向下 1:1 跟手并轻微降低透明度；向上带 0.18 阻尼，避免把浮层拉离底部；
 * - 松手距离 ≥ `min(96dp, 高度 * 25%)` 或向下甩速 ≥ 900dp/s 才滑出关闭；
 * - 其余情况 180ms 减速回弹；`ACTION_CANCEL` 可靠复位，不留下半透明残影；
 * - 触摸监听的 DOWN 返回 true 以保证收到 MOVE/UP，但把手区域本身不含可点击子 View
 *   时不会影响卡片内其他控件的点击（子 View 优先拿到事件）。
 */
class SheetDragDismissHelper private constructor(
    private val handle: View,
    private val sheetView: View,
    private val onDismiss: () -> Unit,
) {

    private val density: Float = sheetView.resources.displayMetrics.density
    private val touchSlopPx: Float =
        ViewConfiguration.get(sheetView.context).scaledTouchSlop.toFloat()
    private val dismissDurationMs = 160L
    private val restoreDurationMs = 180L
    private val dismissInterpolator: Interpolator = AccelerateInterpolator(1.6f)
    private val restoreInterpolator: Interpolator = DecelerateInterpolator(1.4f)

    private var downRawY = 0f
    private var dragging = false
    private var tracker: VelocityTracker? = null

    init {
        @Suppress("ClickableViewAccessibility")
        handle.setOnTouchListener { _, event -> handleTouch(event) }
    }

    private fun handleTouch(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                sheetView.animate().cancel()
                downRawY = event.rawY
                dragging = false
                tracker?.recycle()
                tracker = VelocityTracker.obtain().also { it.addMovement(event) }
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val currentTracker = tracker ?: return true
                currentTracker.addMovement(event)
                val dy = event.rawY - downRawY
                if (!dragging && abs(dy) > touchSlopPx) dragging = true
                if (dragging) {
                    // 向上只给 0.18 阻尼（拉皮筋手感），向下 1:1 跟手。
                    sheetView.translationY = if (dy < 0f) dy * 0.18f else dy
                    val height = sheetView.height.coerceAtLeast(1)
                    val progress = (sheetView.translationY / height).coerceIn(0f, 1f)
                    sheetView.alpha = 1f - progress * 0.28f
                }
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val currentTracker = tracker
                tracker = null
                currentTracker?.addMovement(event)
                currentTracker?.computeCurrentVelocity(1000)
                val velocityY = currentTracker?.yVelocity ?: 0f
                currentTracker?.recycle()

                if (!dragging) {
                    resetSheet()
                    return true
                }
                val dragDistance = sheetView.translationY
                val dismiss = event.actionMasked == MotionEvent.ACTION_UP &&
                    shouldDismiss(
                        dragDistancePx = dragDistance,
                        velocityPxPerSec = velocityY,
                        sheetHeightPx = sheetView.height,
                        density = density,
                    )
                dragging = false
                if (dismiss) {
                    val target = sheetView.height.toFloat().coerceAtLeast(
                        dragDistance + 120f * density,
                    )
                    sheetView.alpha = 1f
                    sheetView.animate()
                        .translationY(target)
                        .setDuration(dismissDurationMs)
                        .setInterpolator(dismissInterpolator)
                        .withEndAction { onDismiss() }
                        .start()
                } else {
                    sheetView.animate()
                        .translationY(0f)
                        .alpha(1f)
                        .setDuration(restoreDurationMs)
                        .setInterpolator(restoreInterpolator)
                        .start()
                }
                return true
            }

            else -> return false
        }
    }

    private fun resetSheet() {
        sheetView.animate().cancel()
        sheetView.translationY = 0f
        sheetView.alpha = 1f
    }

    companion object {
        /** 向下甩速阈值（dp/s）。 */
        const val VELOCITY_DISMISS_DP_PER_SEC = 900f
        /** 下拉距离上限阈值（dp）。 */
        const val DISTANCE_DISMISS_DP = 96f

        fun attach(handle: View, sheetView: View, onDismiss: () -> Unit): SheetDragDismissHelper =
            SheetDragDismissHelper(handle, sheetView, onDismiss)

        /**
         * 纯函数便于单测：下拉距离达到 `min(96dp, 高度 * 25%)`，
         * 或向下速度达到 900dp/s 时判定为关闭。
         */
        fun shouldDismiss(
            dragDistancePx: Float,
            velocityPxPerSec: Float,
            sheetHeightPx: Int,
            density: Float,
        ): Boolean {
            val safeDensity = density.coerceAtLeast(0.1f)
            val height = sheetHeightPx.coerceAtLeast(1)
            val distanceThreshold = min(DISTANCE_DISMISS_DP * safeDensity, height * 0.25f)
                .coerceAtLeast(1f)
            val velocityThreshold = VELOCITY_DISMISS_DP_PER_SEC * safeDensity
            return dragDistancePx >= distanceThreshold || velocityPxPerSec >= velocityThreshold
        }
    }
}
