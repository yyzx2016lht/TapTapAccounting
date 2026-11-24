package com.taostudio.tapaccounting.capture.notify

import android.content.ComponentCallbacks
import android.content.Context
import android.content.res.Configuration
import android.view.View
import android.view.WindowManager

/**
 * 悬浮窗 `currentView` / `peekView` 的唯一 owner：挂载状态、移除补删、旋转回调。
 *
 * 由 `CaptureBubbleManager` 抽取，行为一字不差平移。
 * 内存安全：不持有任何 Context/Activity（方法全部以调用方传入的
 * applicationContext 工作）；`configCallbacksApp` 沿原实现保存调用方传入的
 * app（调用链上游一律已是 applicationContext），窗口全消失时即注销。
 */
internal class BubbleWindowManager {

    var currentView: View? = null
    var currentParams: WindowManager.LayoutParams? = null

    /** 收起后贴在屏幕边缘的小圈（显示金额），最多停留 60 秒（计时见 [BubblePeekController]）。 */
    var peekView: View? = null
    var peekParams: WindowManager.LayoutParams? = null
    var peekHintView: View? = null
    var peekHintParams: WindowManager.LayoutParams? = null

    /** 屏幕旋转监听；气泡/胶囊全部消失时注销，避免泄漏 applicationContext。 */
    private var configCallbacks: ComponentCallbacks? = null
    private var configCallbacksApp: Context? = null

    /** 极端情况下 removeView 失败留下的窗口，下次切换时补删。 */
    val staleWindows: MutableSet<View> = mutableSetOf()

    fun ensureConfigCallbacks(app: Context) {
        if (configCallbacks != null) return
        val callback = object : ComponentCallbacks {
            override fun onConfigurationChanged(newConfig: Configuration) {
                CaptureBubbleManager.onConfigurationChanged(app)
            }

            override fun onLowMemory() = Unit
        }
        runCatching { app.registerComponentCallbacks(callback) }
        configCallbacks = callback
        configCallbacksApp = app
    }

    fun releaseConfigCallbacksIfIdle() {
        if (currentView != null || peekView != null) return
        val callback = configCallbacks ?: return
        val app = configCallbacksApp
        configCallbacks = null
        configCallbacksApp = null
        if (app != null) runCatching { app.unregisterComponentCallbacks(callback) }
    }

    /**
     * 移除悬浮窗。removeViewImmediate 在部分 ROM 上会抛异常；
     * 这里不吞掉结果：确认视图真的脱离窗口才算成功，失败的留着下次补删。
     */
    fun removeWindow(app: Context, view: View): Boolean {
        if (!view.isAttachedToWindow) {
            staleWindows.remove(view)
            return true
        }
        val wm = app.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            ?: return false
        runCatching { wm.removeViewImmediate(view) }
        if (!view.isAttachedToWindow) {
            staleWindows.remove(view)
            return true
        }
        runCatching { wm.removeView(view) }
        if (!view.isAttachedToWindow) {
            staleWindows.remove(view)
            return true
        }
        staleWindows.add(view)
        return false
    }

    fun sweepStaleWindows(app: Context) {
        if (staleWindows.isEmpty()) return
        staleWindows.toList().forEach { removeWindow(app, it) }
    }

    /** OverlayService 判断自己是否还被气泡占用。 */
    fun isShowing(): Boolean = currentView != null || peekView != null

    /** 旋转后按新屏宽重算卡片宽度并保持贴底距离（调用方已按新 metrics 算好）。 */
    fun updateCardLayout(app: Context, width: Int, y: Int) {
        val view = currentView ?: return
        val params = currentParams ?: return
        params.width = width
        params.y = y
        val wm = app.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        runCatching { wm.updateViewLayout(view, params) }
    }

    /** 旋转后按吸附边 + 纵向比例还原胶囊位置（位置由调用方经 [BubbleWindowGeometry] 算好）。 */
    fun updatePeekLayout(app: Context, x: Int, y: Int) {
        val bubble = peekView ?: return
        val params = peekParams ?: return
        params.x = x
        params.y = y
        val wm = app.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        runCatching { wm.updateViewLayout(bubble, params) }
    }

    /** 提示层用 BOTTOM gravity，本来就是贴新底对齐；这里顺手刷新一次。 */
    fun refreshHintLayout(app: Context) {
        val hintParams = peekHintParams ?: return
        val hintView = peekHintView ?: return
        val wm = app.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        runCatching { wm.updateViewLayout(hintView, hintParams) }
    }
}
