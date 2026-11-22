package com.taostudio.tapaccounting.ui.common

import android.content.res.Configuration
import android.graphics.Color
import android.view.View
import android.view.ViewGroup
import android.view.Window
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding

/**
 * 全面屏 Edge-to-Edge 与系统栏 Insets 统一底座。
 *
 * 集中处理：
 * - 状态栏反色（自动感知深/浅模式或自定义背景明暗）
 * - 顶部状态栏避让（paddingTop / marginTop / spacer height）
 * - 底部手势导航条与 IME 避让（BottomSheet / Dialog / 贴底多选栏）
 */
object EdgeToEdgeInsets {

    fun isNightMode(view: View): Boolean {
        val uiMode = view.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        return uiMode == Configuration.UI_MODE_NIGHT_YES
    }

    /**
     * 按当前页面主题自动设置状态栏颜色与图标反色。
     * 浅色背景 -> 黑色状态栏图标；深色背景 -> 白色状态栏图标。
     */
    fun applySurfaceStatusBar(
        window: Window,
        statusBarColor: Int = Color.TRANSPARENT,
        decorFitsSystemWindows: Boolean = false
    ) {
        if (statusBarColor != Color.TRANSPARENT) {
            StatusBarStyle.applyByColor(window, statusBarColor, decorFitsSystemWindows)
        } else {
            val isLight = !isNightMode(window.decorView)
            StatusBarStyle.apply(window, Color.TRANSPARENT, isLight, decorFitsSystemWindows)
        }
    }

    /**
     * 为顶部栏或根容器追加状态栏高度到 paddingTop，避免与状态栏重叠。
     */
    fun applyStatusBarTopPadding(view: View, extraTopPx: Int = 0) {
        val baseTop = view.paddingTop
        ViewCompat.setOnApplyWindowInsetsListener(view) { v, insets ->
            val top = insets.getInsets(WindowInsetsCompat.Type.statusBars()).top
            val target = baseTop + top + extraTopPx
            if (v.paddingTop != target) {
                v.updatePadding(top = target)
            }
            insets
        }
        ViewCompat.requestApplyInsets(view)
    }

    /**
     * 为状态栏占位 View 同步真实状态栏高度（回退默认 24dp）。
     */
    fun bindStatusBarSpacer(spacer: View, minHeightDp: Float = 24f) {
        val minPx = (minHeightDp * spacer.resources.displayMetrics.density).toInt()
        ViewCompat.setOnApplyWindowInsetsListener(spacer) { v, insets ->
            val top = insets.getInsets(WindowInsetsCompat.Type.statusBars()).top.coerceAtLeast(minPx)
            val lp = v.layoutParams
            if (lp != null && lp.height != top) {
                lp.height = top
                v.layoutParams = lp
            }
            insets
        }
        ViewCompat.requestApplyInsets(spacer)
    }

    /**
     * 为底部弹层 / Dialog / 贴底栏追加 navigationBars 底部避让。
     * 可选同时避让 IME（如底部带输入框的表单）。
     */
    fun applyBottomNavInsets(
        view: View,
        includeIme: Boolean = false,
        extraBottomPx: Int = 0
    ) {
        val baseBottom = view.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(view) { v, insets ->
            val navBottom = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
            val imeBottom = if (includeIme) insets.getInsets(WindowInsetsCompat.Type.ime()).bottom else 0
            val target = baseBottom + maxOf(navBottom, imeBottom) + extraBottomPx
            if (v.paddingBottom != target) {
                v.updatePadding(bottom = target)
            }
            insets
        }
        ViewCompat.requestApplyInsets(view)
    }

    /**
     * 为悬浮底栏追加 navigationBars 底部外边距。
     */
    fun applyBottomNavMargin(view: View) {
        val lp = view.layoutParams as? ViewGroup.MarginLayoutParams ?: return
        val baseBottomMargin = lp.bottomMargin
        ViewCompat.setOnApplyWindowInsetsListener(view) { v, insets ->
            val navBottom = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
            val currentLp = v.layoutParams as? ViewGroup.MarginLayoutParams
            if (currentLp != null) {
                val target = baseBottomMargin + navBottom
                if (currentLp.bottomMargin != target) {
                    currentLp.bottomMargin = target
                    v.layoutParams = currentLp
                }
            }
            insets
        }
        ViewCompat.requestApplyInsets(view)
    }

    /**
     * 让 BottomSheetDialog 的内部容器透明，从而完美呈现自定义 28dp 顶部双圆角，
     * 并开启 Edge-to-Edge，使底部导航栏 insets 正确下发到内容视图。
     */
    fun prepareBottomSheetWindow(window: Window?, contentView: View) {
        window?.let {
            WindowCompat.setDecorFitsSystemWindows(it, false)
            it.navigationBarColor = Color.TRANSPARENT
        }
        applyBottomNavInsets(contentView)
    }
}
