package com.taostudio.tapaccounting.ui.common

import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.view.View
import android.view.ViewGroup
import android.view.Window
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import com.taostudio.tapaccounting.R
import java.util.WeakHashMap

/**
 * 全面屏 Edge-to-Edge 与系统栏 Insets 统一底座。
 *
 * 集中处理：
 * - 状态栏反色（自动感知深/浅模式或自定义背景明暗）
 * - 顶部状态栏避让（paddingTop / marginTop / spacer height）
 * - 底部手势导航条与 IME 避让（BottomSheet / Dialog / 贴底多选栏）
 */
object EdgeToEdgeInsets {

    private val baseTopPaddings = WeakHashMap<View, Int>()
    private val baseBottomPaddings = WeakHashMap<View, Int>()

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
        val baseTop = baseTopPaddings.getOrPut(view) { view.paddingTop }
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
        val baseBottom = baseBottomPaddings.getOrPut(view) { view.paddingBottom }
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

    fun isNightMode(context: Context): Boolean {
        val uiMode = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        return uiMode == Configuration.UI_MODE_NIGHT_YES
    }

    fun applyBottomNavPadding(view: View, extraBottomPx: Int = 0, includeIme: Boolean = false) =
        applyBottomNavInsets(view, includeIme, extraBottomPx)

    fun applyBottomNavMargin(view: View, extraBottomPx: Int = 0) {
        val baseMargin = (view.layoutParams as? ViewGroup.MarginLayoutParams)?.bottomMargin ?: 0
        ViewCompat.setOnApplyWindowInsetsListener(view) { target, insets ->
            val navBottom = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
            val desired = baseMargin + navBottom + extraBottomPx
            val lp = target.layoutParams as? ViewGroup.MarginLayoutParams
            if (lp != null && lp.bottomMargin != desired) {
                target.updateLayoutParams<ViewGroup.MarginLayoutParams> { bottomMargin = desired }
            }
            insets
        }
        ViewCompat.requestApplyInsets(view)
    }

    fun applyStatusSpacerHeight(spacer: View, minHeightPx: Int = 0) {
        ViewCompat.setOnApplyWindowInsetsListener(spacer) { target, insets ->
            val desired = insets.getInsets(WindowInsetsCompat.Type.statusBars()).top.coerceAtLeast(minHeightPx)
            if (target.layoutParams?.height != desired) {
                target.layoutParams = target.layoutParams.apply { height = desired }
            }
            insets
        }
        ViewCompat.requestApplyInsets(spacer)
    }

    fun applyTopStatusPadding(view: View) {
        val baseTop = view.paddingTop
        ViewCompat.setOnApplyWindowInsetsListener(view) { target, insets ->
            val desired = baseTop + insets.getInsets(WindowInsetsCompat.Type.statusBars()).top
            if (target.paddingTop != desired) target.updatePadding(top = desired)
            insets
        }
        ViewCompat.requestApplyInsets(view)
    }

    fun prepareBottomSheetDialog(window: Window?, contentView: View, extraBottomPx: Int = 0) {
        window?.let { win ->
            WindowCompat.setDecorFitsSystemWindows(win, false)
            WindowInsetsControllerCompat(win, win.decorView).isAppearanceLightNavigationBars =
                !isNightMode(contentView.context)
        }
        applyBottomNavPadding(contentView, extraBottomPx = extraBottomPx, includeIme = true)
    }

    fun applyDefaultSurfaceStatusBar(window: Window, context: Context, decorFitsSystemWindows: Boolean? = false) {
        StatusBarStyle.apply(
            window = window,
            statusBarColor = ContextCompat.getColor(context, R.color.surface_card),
            isLightBackground = !isNightMode(context),
            decorFitsSystemWindows = decorFitsSystemWindows
        )
    }
}