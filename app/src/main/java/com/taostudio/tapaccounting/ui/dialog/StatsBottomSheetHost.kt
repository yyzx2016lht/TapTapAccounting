package com.taostudio.tapaccounting.ui.dialog

import android.annotation.SuppressLint
import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager.BadTokenException
import android.widget.FrameLayout
import androidx.core.view.WindowCompat
import com.taostudio.tapaccounting.ui.common.EdgeToEdgeInsets

/**
 * 统计页左右弹窗的共享全宽贴底外壳。
 *
 * 左（查看范围 LedgerViewScopeDialog）与右（筛选 showCustomFilterSheet）必须 100% 一致：
 * 裸 Dialog + 无标题 + 透明背景 + decor padding 清零 + BottomSheet 进出动画 +
 * EdgeToEdge（导航栏透明）+ Gravity.BOTTOM + MATCH_PARENT x 统一高度 +
 * 根布局 bg_stats_scope_sheet（28dp 顶部圆角）+ 仅底部操作栏一次 navInsets +
 * 顶部把手共享下拉关闭手势。
 */
object StatsBottomSheetHost {

    const val SHEET_HEIGHT_RATIO = 0.80f

    /** 纯函数：统一高度口径，可单测。 */
    fun computeSheetHeightPx(
        displayHeightPx: Int,
        statusBarPx: Int,
        navBarPx: Int,
        ratio: Float = SHEET_HEIGHT_RATIO
    ): Int {
        if (displayHeightPx <= 0) return 0
        val safeRatio = ratio.coerceIn(0.1f, 1.0f)
        val minAvailable = (displayHeightPx * safeRatio).toInt()
        val available = (displayHeightPx - statusBarPx.coerceAtLeast(0) - navBarPx.coerceAtLeast(0))
            .coerceAtLeast(minAvailable)
            .coerceAtLeast(1)
        return (available * safeRatio).toInt().coerceAtLeast(1)
    }

    fun sheetHeight(context: Context, ratio: Float = SHEET_HEIGHT_RATIO): Int {
        val metrics = context.resources.displayMetrics
        return computeSheetHeightPx(
            displayHeightPx = metrics.heightPixels,
            statusBarPx = systemBar(context, "status_bar_height"),
            navBarPx = systemBar(context, "navigation_bar_height"),
            ratio = ratio
        )
    }

    fun systemBar(context: Context, name: String): Int {
        val id = context.resources.getIdentifier(name, "dimen", "android")
        return if (id > 0) context.resources.getDimensionPixelSize(id) else 0
    }

    fun configureWindow(window: Window?, context: Context, heightPx: Int) {
        if (window == null) return
        window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        window.decorView.setPadding(0, 0, 0, 0)
        window.setWindowAnimations(com.google.android.material.R.style.Animation_Design_BottomSheetDialog)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.navigationBarColor = Color.TRANSPARENT
        window.statusBarColor = Color.TRANSPARENT
        runCatching {
            androidx.core.view.WindowInsetsControllerCompat(window, window.decorView)
                .isAppearanceLightNavigationBars = !EdgeToEdgeInsets.isNightMode(context)
        }
        window.setGravity(Gravity.BOTTOM)
        window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, heightPx)
    }

    /**
     * 显示全宽贴底弹窗。只对 [bottomActions] 加一次底部 navInsets，绝不对根布局重复加。
     * 失败时返回 null（BadToken / IllegalState 直接吞掉，与现有弹窗行为一致）。
     */
    fun show(
        context: Context,
        contentView: View,
        dragHeader: View?,
        bottomActions: View?,
        heightRatio: Float = SHEET_HEIGHT_RATIO
    ): Dialog? {
        val dialog = Dialog(context)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setContentView(
            contentView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        val targetHeight = sheetHeight(context, heightRatio)
        configureWindow(dialog.window, context, targetHeight)
        // 高度口径统一后只给底部操作栏加一次 nav padding；根布局不再加，避免把圆角顶起。
        bottomActions?.let { EdgeToEdgeInsets.applyBottomNavInsets(it) }
        if (dragHeader != null) {
            attachDragToDismiss(dragHeader, contentView) {
                runCatching { dialog.dismiss() }
            }
        }
        return try {
            dialog.show()
            // 部分 OEM/Android 版本在 show() 时会按默认 Dialog 主题重设左右边距或宽度，show() 后再落定一次保证满宽贴底。
            configureWindow(dialog.window, context, targetHeight)
            dialog
        } catch (_: BadTokenException) {
            null
        } catch (_: IllegalStateException) {
            null
        }
    }

    /** 普通 Dialog 没有 BottomSheet 的拖拽行为，只让顶部把手区域可下拉关闭，列表滚动不受影响。 */
    @SuppressLint("ClickableViewAccessibility")
    fun attachDragToDismiss(handle: View, sheet: View, onDismiss: () -> Unit) {
        val touchSlop = ViewConfiguration.get(sheet.context).scaledTouchSlop
        val flingVelocity = 1000f * sheet.resources.displayMetrics.density
        var downRawY = 0f
        var dragging = false
        var tracker: VelocityTracker? = null

        handle.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    sheet.animate().cancel()
                    downRawY = event.rawY
                    dragging = false
                    tracker?.recycle()
                    tracker = VelocityTracker.obtain().also { it.addMovement(event) }
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    tracker?.addMovement(event)
                    val dy = event.rawY - downRawY
                    if (!dragging && dy > touchSlop) dragging = true
                    if (dragging) sheet.translationY = dy.coerceAtLeast(0f)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    tracker?.addMovement(event)
                    tracker?.computeCurrentVelocity(1000)
                    val velocityY = tracker?.yVelocity ?: 0f
                    tracker?.recycle()
                    tracker = null
                    val shouldDismiss = event.actionMasked == MotionEvent.ACTION_UP && dragging &&
                        (sheet.translationY > sheet.height * 0.25f || velocityY > flingVelocity)
                    if (shouldDismiss) {
                        sheet.animate()
                            .translationY(sheet.height.toFloat())
                            .setDuration(180L)
                            .withEndAction(onDismiss)
                            .start()
                    } else {
                        sheet.animate().translationY(0f).setDuration(180L).start()
                    }
                    dragging = false
                    true
                }
                else -> false
            }
        }
    }
}
