package com.taostudio.tapaccounting

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.provider.Settings
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import androidx.appcompat.view.ContextThemeWrapper
import android.widget.TextView

/**
 * AI 面板收起后的常驻小圆 / 拖拽关闭区。
 *
 * 只负责 WindowManager 增删改、拖拽/边缘吸附触摸状态与小圆外观；
 * 面板本身的显示/隐藏仍由 [AiInputDialogController] 与本类协作完成。
 *
 * 所有 WindowManager 都来自 `applicationContext`，不持有 Activity；
 * 深色药丸是刻意的固定浮层色板，不跟随系统夜间模式。
 */
internal class AiOverlayBubbleController(private val host: AiAssistant) {

    companion object {
        /** F08: 收起后常驻胶囊的尺寸（dp），和待记胶囊保持一致。 */
        private const val MINI_BUBBLE_W_DP = 104
        private const val MINI_BUBBLE_H_DP = 50
        private const val MINI_BUBBLE_EDGE_MARGIN_DP = 6
        /** 没保存过位置时胶囊距离屏幕顶部的比例。 */
        private const val MINI_BUBBLE_DEFAULT_Y_RATIO = 0.42f
        private const val MINI_BUBBLE_ANIM_MS = 140L

        /**
         * 悬浮拖拽关闭区 / 常驻小圆的固定深色浮层色板，与 `CaptureBubbleManager.BubbleStyle`
         * 同源（暖曜石）；Intentional fixed floating overlay palette, does not follow
         * system night mode. 热态高亮分支的字面量一并收敛为命名常量。
         */
        private const val OVERLAY_TEXT = "#E2E8F0"
        private const val OVERLAY_BG = "#D90F172A"
        private const val OVERLAY_STROKE = "#52FFFFFF"
        private const val OVERLAY_HOT_BG = "#F2EF4444"
        private const val OVERLAY_HOT_STROKE = "#FFC9C9"
        private const val MINI_PILL_BG = "#EE1E1E1C"
        private const val MINI_PILL_STROKE = "#33FFFFFF"
        private const val MINI_LABEL_TEXT = "#F4F3EE"
        private const val MINI_BADGE_DOT = "#34D399"
        private const val MINI_BADGE_STROKE = "#0F172A"
    }

    /** 常驻小圆；非 null 时面板一定处于 dialog.hide() 的收起状态。 */
    private var miniBubble: View? = null
    private var miniBubbleWindowManager: WindowManager? = null
    private var miniBubbleParams: WindowManager.LayoutParams? = null
    private var miniBubbleBadge: View? = null

    private var dismissZoneView: View? = null
    private var isBubbleInDismissZone: Boolean = false

    private var bubbleTouchDownRawX = 0f
    private var bubbleTouchDownRawY = 0f
    private var bubbleTouchStartX = 0
    private var bubbleTouchStartY = 0
    private var bubbleTouchMoved = false
    private var bubbleDropShown = false
    private var bubbleDropArmed = false
    private var bubbleVelocity: VelocityTracker? = null

    val isActive: Boolean get() = miniBubble != null

    fun canUseFloatingBubble(): Boolean {
        // 应用内弹窗（Activity 上下文）不缩小为桌面小圆，只在系统悬浮窗服务（OverlayService）中使用
        if (host.ctx is Activity) return false
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        return Settings.canDrawOverlays(host.ctx)
    }

    fun showMiniBubble(): Boolean {
        if (miniBubble != null) return true
        if (!canUseFloatingBubble()) return false
        val wm = host.ctx.applicationContext.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return false
        // 和待记胶囊同一套外观：深色药丸 + 左侧圆点 + 文案。
        val width = host.dp(MINI_BUBBLE_W_DP)
        val height = host.dp(MINI_BUBBLE_H_DP)
        val bubble = buildMiniBubble()

        val params = WindowManager.LayoutParams().apply {
            this.width = width
            this.height = height
            type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            }
            flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
            format = PixelFormat.TRANSLUCENT
            // 固定 LEFT：x 就是屏幕左边缘像素值，避免 RTL 下 START 解析到右边
            gravity = Gravity.TOP or Gravity.LEFT
            x = initialBubbleX(width)
            y = initialBubbleY(height)
            windowAnimations = 0
        }
        bubble.setOnTouchListener { _, event -> handleBubbleTouch(bubble, params, wm, event) }
        try {
            wm.addView(bubble, params)
        } catch (e: Exception) {
            Logger.e(host.ctx, "AiAssistant", "showMiniBubble addView failed: ${e.message}")
            miniBubbleBadge = null
            return false
        }
        miniBubble = bubble
        miniBubbleWindowManager = wm
        miniBubbleParams = params
        bubble.alpha = 0f
        bubble.scaleX = 0.86f
        bubble.scaleY = 0.86f
        bubble.animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(MINI_BUBBLE_ANIM_MS)
            .start()
        return true
    }

    private fun buildMiniBubble(): View {
        val appCtx = host.ctx.applicationContext
        val bubble = android.widget.FrameLayout(appCtx).apply {
            setPadding(host.dp(5), host.dp(5), host.dp(5), host.dp(5))
            contentDescription = "AI 记账，点按展开，向下拖动可关闭"
        }
        val pill = android.widget.LinearLayout(appCtx).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(host.dp(12), 0, host.dp(12), 0)
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.parseColor(MINI_PILL_BG))
                cornerRadius = host.dp(999).toFloat()
                setStroke(host.dp(1), Color.parseColor(MINI_PILL_STROKE))
            }
            elevation = host.dp(8).toFloat()
        }
        val dot = View(appCtx).apply {
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(appCtx.getColor(R.color.ai_accent))
            }
        }
        pill.addView(dot, android.widget.LinearLayout.LayoutParams(host.dp(8), host.dp(8)).apply {
            marginEnd = host.dp(8)
        })
        val label = TextView(appCtx).apply {
            text = "AI 记账"
            textSize = 12f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(Color.parseColor(MINI_LABEL_TEXT))
            isSingleLine = true
        }
        pill.addView(label)
        val badge = View(appCtx).apply {
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(Color.parseColor(MINI_BADGE_DOT))
                setStroke(host.dp(1), Color.parseColor(MINI_BADGE_STROKE))
            }
            visibility = View.GONE
        }
        pill.addView(badge, android.widget.LinearLayout.LayoutParams(host.dp(8), host.dp(8)).apply {
            marginStart = host.dp(6)
        })
        miniBubbleBadge = badge
        bubble.addView(
            pill,
            android.widget.FrameLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                host.dp(36),
                Gravity.CENTER,
            ),
        )
        return bubble
    }

    /** 屏幕旋转：小圆夹回新屏幕内，避免出屏后点不到、服务也无法按 idle 退出。 */
    fun onConfigurationChanged() {
        val bubble = miniBubble ?: return
        val params = miniBubbleParams ?: return
        val wm = miniBubbleWindowManager ?: return
        val metrics = host.ctx.resources.displayMetrics
        val margin = host.dp(MINI_BUBBLE_EDGE_MARGIN_DP)
        val maxX = (metrics.widthPixels - params.width - margin).coerceAtLeast(margin)
        val maxY = (metrics.heightPixels - params.height - margin).coerceAtLeast(margin)
        params.x = params.x.coerceIn(margin, maxX)
        params.y = params.y.coerceIn(margin, maxY)
        runCatching { wm.updateViewLayout(bubble, params) }
    }

    fun removeMiniBubble() {
        val bubble = miniBubble
        val wm = miniBubbleWindowManager
        miniBubble = null
        miniBubbleWindowManager = null
        miniBubbleParams = null
        miniBubbleBadge = null
        if (wm != null) {
            removeDismissZone(wm)
        }
        if (bubble != null) {
            bubble.animate().cancel()
            runCatching { wm?.removeView(bubble) }
        }
    }

    fun showBubbleBadge() {
        miniBubbleBadge?.visibility = View.VISIBLE
    }

    private fun initialBubbleX(width: Int): Int {
        val margin = host.dp(MINI_BUBBLE_EDGE_MARGIN_DP)
        val right = (host.ctx.resources.displayMetrics.widthPixels - width - margin).coerceAtLeast(margin)
        return if (Prefs.getAiPanelBubbleSide(host.ctx) == Prefs.AI_BUBBLE_SIDE_LEFT) margin else right
    }

    private fun initialBubbleY(height: Int): Int {
        val maxY = maxBubbleY(height)
        val saved = Prefs.getAiPanelBubbleY(host.ctx)
        if (saved in 0..maxY) return saved
        return (host.ctx.resources.displayMetrics.heightPixels * MINI_BUBBLE_DEFAULT_Y_RATIO)
            .toInt()
            .coerceIn(0, maxY)
    }

    private fun maxBubbleX(width: Int): Int =
        (host.ctx.resources.displayMetrics.widthPixels - width).coerceAtLeast(0)

    private fun maxBubbleY(height: Int): Int =
        (host.ctx.resources.displayMetrics.heightPixels - height).coerceAtLeast(0)

    private fun handleBubbleTouch(
        bubble: View,
        params: WindowManager.LayoutParams,
        wm: WindowManager,
        event: MotionEvent
    ): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                bubbleTouchDownRawX = event.rawX
                bubbleTouchDownRawY = event.rawY
                bubbleTouchStartX = params.x
                bubbleTouchStartY = params.y
                bubbleTouchMoved = false
                bubbleDropShown = false
                bubbleDropArmed = false
                bubbleVelocity?.recycle()
                bubbleVelocity = android.view.VelocityTracker.obtain().also {
                    it.addMovement(event)
                }
                bubble.animate().cancel()
                bubble.animate().scaleX(0.94f).scaleY(0.94f)
                    .setDuration(90L).start()
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                bubbleVelocity?.addMovement(event)
                val dx = event.rawX - bubbleTouchDownRawX
                val dy = event.rawY - bubbleTouchDownRawY
                if (!bubbleTouchMoved) {
                    val slop = ViewConfiguration.get(host.ctx).scaledTouchSlop
                    bubbleTouchMoved = Math.hypot(dx.toDouble(), dy.toDouble()) > slop
                    if (bubbleTouchMoved) {
                        bubble.animate().cancel()
                        bubble.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                    }
                }
                if (bubbleTouchMoved) {
                    val margin = host.dp(MINI_BUBBLE_EDGE_MARGIN_DP)
                    params.x = (bubbleTouchStartX + dx.toInt())
                        .coerceIn(margin, (maxBubbleX(params.width) - margin).coerceAtLeast(margin))
                    params.y = (bubbleTouchStartY + dy.toInt())
                        .coerceIn(host.dp(24), (maxBubbleY(params.height) - host.dp(24)).coerceAtLeast(host.dp(24)))
                    runCatching { wm.updateViewLayout(bubble, params) }

                    val near = params.y - bubbleTouchStartY > host.dp(16) ||
                        insideDropTarget(params, host.dp(98) + host.dp(6), host.dp(46) + host.dp(6))
                    if (near != bubbleDropShown) {
                        bubbleDropShown = near
                        if (near) ensureDismissZone(wm) else removeDismissZone(wm)
                    }
                    if (!near) {
                        if (bubbleDropArmed) {
                            bubbleDropArmed = false
                            setDismissZoneHot(false)
                        }
                        bubble.scaleX = 1f
                        bubble.scaleY = 1f
                    } else {
                        val armed = if (bubbleDropArmed) {
                            insideDropTarget(params, host.dp(98), host.dp(46))
                        } else {
                            insideDropTarget(params, host.dp(88), host.dp(34))
                        }
                        if (armed != bubbleDropArmed) {
                            bubbleDropArmed = armed
                            setDismissZoneHot(armed)
                            bubble.performHapticFeedback(
                                if (armed) HapticFeedbackConstants.LONG_PRESS
                                else HapticFeedbackConstants.CONTEXT_CLICK,
                            )
                        }
                        bubble.scaleX = if (bubbleDropArmed) 0.84f else 0.94f
                        bubble.scaleY = bubble.scaleX
                    }
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                val tracker = bubbleVelocity
                bubbleVelocity = null
                tracker?.addMovement(event)
                tracker?.computeCurrentVelocity(1000)
                val vx = tracker?.xVelocity ?: 0f
                tracker?.recycle()
                val releasedArmed = bubbleTouchMoved && bubbleDropShown &&
                    insideDropTarget(params, host.dp(98), host.dp(46))
                removeDismissZone(wm)
                bubbleDropShown = false
                bubbleDropArmed = false
                if (!bubbleTouchMoved) {
                    // 轻点/慢速点击（即使超过长按阈值）都应展开面板：
                    // 之前慢点会被静默丢弃，用户以为“点不动”。
                    host.expandFromBubble()
                    return true
                }
                if (releasedArmed) {
                    val targetX = host.ctx.resources.displayMetrics.widthPixels / 2f
                    val targetY = dropTargetCenterY()
                    val tx = targetX - (params.x + params.width / 2f)
                    val ty = targetY - (params.y + params.height / 2f)
                    bubble.setOnTouchListener { _, _ -> true }
                    bubble.animate().cancel()
                    bubble.animate()
                        .translationX(tx)
                        .translationY(ty)
                        .scaleX(0.18f)
                        .scaleY(0.18f)
                        .alpha(0f)
                        .setDuration(170L)
                        .withEndAction { host.closePanel() }
                        .start()
                } else {
                    snapBubbleToEdge(bubble, params, wm, vx)
                    bubble.animate().scaleX(1f).scaleY(1f).alpha(1f)
                        .setDuration(140L).start()
                }
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                bubbleVelocity?.recycle()
                bubbleVelocity = null
                removeDismissZone(wm)
                bubbleDropShown = false
                bubbleDropArmed = false
                bubble.animate().scaleX(1f).scaleY(1f).alpha(1f).start()
                return true
            }
        }
        return false
    }

    private fun snapBubbleToEdge(
        bubble: View,
        params: WindowManager.LayoutParams,
        wm: WindowManager,
        velocityX: Float = 0f,
    ) {
        val screenWidth = host.ctx.resources.displayMetrics.widthPixels
        val margin = host.dp(MINI_BUBBLE_EDGE_MARGIN_DP)
        val fling = host.dp(420).toFloat()
        val side = when {
            velocityX < -fling -> Prefs.AI_BUBBLE_SIDE_LEFT
            velocityX > fling -> Prefs.AI_BUBBLE_SIDE_RIGHT
            params.x + params.width / 2 < screenWidth / 2 -> Prefs.AI_BUBBLE_SIDE_LEFT
            else -> Prefs.AI_BUBBLE_SIDE_RIGHT
        }
        params.x = if (side == Prefs.AI_BUBBLE_SIDE_LEFT) {
            margin
        } else {
            (screenWidth - params.width - margin).coerceAtLeast(margin)
        }
        params.y = params.y.coerceIn(host.dp(24), (maxBubbleY(params.height) - host.dp(24)).coerceAtLeast(host.dp(24)))
        runCatching { wm.updateViewLayout(bubble, params) }
        Prefs.setAiPanelBubbleSide(host.ctx, side)
        Prefs.setAiPanelBubbleY(host.ctx, params.y)
    }

    private fun dropTargetCenterY(): Float =
        host.ctx.resources.displayMetrics.heightPixels - host.dp(84).toFloat()

    private fun insideDropTarget(
        params: WindowManager.LayoutParams,
        halfW: Int,
        halfH: Int,
    ): Boolean {
        val cx = params.x + params.width / 2f
        val cy = params.y + params.height / 2f
        return Math.abs(cx - host.ctx.resources.displayMetrics.widthPixels / 2f) <= halfW &&
            Math.abs(cy - dropTargetCenterY()) <= halfH
    }

    private fun ensureDismissZone(wm: WindowManager) {
        if (dismissZoneView != null) return
        val zone = TextView(ContextThemeWrapper(host.ctx.applicationContext, R.style.Theme_TapAccounting)).apply {
            text = "✕ 拖到此处关闭"
            textSize = 12.5f
            gravity = Gravity.CENTER
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(Color.parseColor(OVERLAY_TEXT))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.parseColor(OVERLAY_BG))
                cornerRadius = host.dp(20).toFloat()
                setStroke(host.dp(1), Color.parseColor(OVERLAY_STROKE))
            }
            elevation = host.dp(8).toFloat()
        }
        val params = WindowManager.LayoutParams().apply {
            width = host.dp(156)
            height = host.dp(40)
            type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            }
            flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
            format = PixelFormat.TRANSLUCENT
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = host.dp(64)
            windowAnimations = 0
        }
        runCatching {
            zone.alpha = 0f
            wm.addView(zone, params)
            zone.animate().alpha(1f).setDuration(150L).start()
            dismissZoneView = zone
        }
    }

    private fun setDismissZoneHot(hot: Boolean) {
        val zone = dismissZoneView as? TextView ?: return
        zone.text = if (hot) "松手关闭" else "✕ 拖到此处关闭"
        zone.setTextColor(if (hot) Color.WHITE else Color.parseColor(OVERLAY_TEXT))
        zone.background = android.graphics.drawable.GradientDrawable().apply {
            setColor(Color.parseColor(if (hot) OVERLAY_HOT_BG else OVERLAY_BG))
            cornerRadius = host.dp(20).toFloat()
            setStroke(
                host.dp(1),
                Color.parseColor(if (hot) OVERLAY_HOT_STROKE else OVERLAY_STROKE),
            )
        }
        zone.animate()
            .scaleX(if (hot) 1.06f else 1f)
            .scaleY(if (hot) 1.06f else 1f)
            .setDuration(120L)
            .start()
    }

    private fun removeDismissZone(wm: WindowManager) {
        val zone = dismissZoneView ?: return
        dismissZoneView = null
        isBubbleInDismissZone = false
        zone.animate().cancel()
        runCatching { wm.removeView(zone) }
    }
}
