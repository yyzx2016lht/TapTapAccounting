package com.taostudio.tapaccounting.capture.notify

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.taostudio.tapaccounting.R
import com.taostudio.tapaccounting.capture.contract.CaptureSource

/**
 * 气泡 peek（收起小圈）的窗口渲染与生命周期生效动作。
 *
 * 由 `CaptureBubbleManager` 抽取：判定仍归 [BubblePeekController]，
 * `currentView` / `peekView` 仍由 [BubbleWindowManager] 唯一持有；
 * 本文件只把「状态机的判定结果」落到 View / 窗口操作上。
 */
private fun dp(context: Context, value: Int): Int =
    (value * context.resources.displayMetrics.density + 0.5f).toInt()

internal fun BubbleRuntime.scheduleAutoPeek(app: Context, delayMs: Long) {
    cancelAutoDismiss()
    val runnable = Runnable { enterPeek(app) }
    dismissRunnable = runnable
    mainHandler.postDelayed(runnable, delayMs)
}

/** 剩余销毁倒计时（判定归 [BubblePeekController]，此处仅转发）。 */
internal fun BubbleRuntime.peekRemainingMs(): Long = peekLifecycle.remainingMs()

/** 胶囊续期：AI 后台完成或展开再收起时，把倒计时推到 45 秒（规则见 [BubblePeekController]）。 */
internal fun BubbleRuntime.extendPeekDeadline() = peekLifecycle.extendDeadline()

/**
 * 胶囊的 60 秒是硬计时：只在第一次出现时定 deadline，
 * 拖动、吸附、展开再收起都不续期。排期决策见 [BubblePeekController]。
 */
internal fun BubbleRuntime.schedulePeekDismiss(app: Context) {
    cancelPeekDismiss()
    when (val decision = peekLifecycle.peekDismissDecision(hasPeekView = windows.peekView != null)) {
        BubblePeekController.DismissDecision.Hold -> return
        BubblePeekController.DismissDecision.FireNow -> {
            fadePeekOut(app, notifyDismissed = true)
            return
        }
        is BubblePeekController.DismissDecision.Schedule -> {
            val runnable = Runnable { fadePeekOut(app, notifyDismissed = true) }
            peekDismissRunnable = runnable
            mainHandler.postDelayed(runnable, decision.remainMs)
        }
    }
}

internal fun BubbleRuntime.cancelPeekDismiss() {
    peekDismissRunnable?.let { mainHandler.removeCallbacks(it) }
    peekDismissRunnable = null
}

internal fun BubbleRuntime.cancelPeekEntrance(): Boolean {
    val pending = peekEntranceRunnable != null
    peekEntranceRunnable?.let { mainHandler.removeCallbacks(it) }
    peekEntranceRunnable = null
    return pending
}

private fun BubbleRuntime.suspendPeek(app: Context, reason: String) {
    val wm = app.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
    // 压栈对称性与首抑制判定见 BubblePeekController；重复压栈直接忽略（不重排计时）。
    when (peekLifecycle.suspend(reason)) {
        BubblePeekController.SuspendOutcome.IGNORED -> return
        BubblePeekController.SuspendOutcome.SUPPRESSED -> {
            cancelPeekDismiss()
            return
        }
        BubblePeekController.SuspendOutcome.HIDE -> cancelPeekDismiss()
    }
    val view = windows.peekView ?: return
    view.animate().cancel()
    val params = windows.peekParams ?: return
    peekLifecycle.saveFlagsBeforeSuppress(params.flags)
    params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
    runCatching { wm.updateViewLayout(view, params) }
    view.visibility = View.INVISIBLE
}

private fun BubbleRuntime.resumePeek(app: Context, reason: String) {
    // 弹栈规则见 BubblePeekController：未压过忽略、未清完保持隐藏、过期直接收掉。
    when (peekLifecycle.resume(reason)) {
        BubblePeekController.ResumeOutcome.Ignored,
        BubblePeekController.ResumeOutcome.StayHidden,
        -> return
        BubblePeekController.ResumeOutcome.ExpiredDismiss -> {
            val wm = app.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
            val view = windows.peekView ?: return
            // 已经过了 60 秒：直接收掉，别先闪一下再淡出。
            windows.peekView = null
            windows.peekParams = null
            isPeeking = false
            windows.removeWindow(app, view)
            session = null
            onDismissed?.invoke()
            return
        }
        BubblePeekController.ResumeOutcome.Show -> Unit
    }
    val wm = app.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
    val view = windows.peekView ?: return
    windows.peekParams?.let { params ->
        if (peekLifecycle.flagsBeforeSuppress() != 0) {
            params.flags = peekLifecycle.flagsBeforeSuppress()
            runCatching { wm.updateViewLayout(view, params) }
        }
    }
    view.alpha = 1f
    view.scaleX = 1f
    view.scaleY = 1f
    view.visibility = View.VISIBLE
    schedulePeekDismiss(app)
}

/** 敲击记账页面打开：胶囊先隐藏，关页面再恢复，60 秒计时照走。 */
internal fun BubbleRuntime.suspendPeekForOverlay(app: Context) = suspendPeek(app, "overlay")

internal fun BubbleRuntime.resumePeekAfterOverlay(app: Context) = resumePeek(app, "overlay")

/** 系统选图期间隐藏，避免悬浮窗盖住选择器。 */
internal fun BubbleRuntime.suspendPeekForPicker(app: Context) = suspendPeek(app, "picker")

internal fun BubbleRuntime.resumePeekFromPicker(app: Context) = resumePeek(app, "picker")

/** 选图期间连卡片一起藏起来并放掉触摸，回来再恢复；60 秒未返回则自动销毁隐形窗口释放状态锁。 */
internal fun BubbleRuntime.suspendForPicker(app: Context) {
    suspendPeekForPicker(app)
    schedulePickerTimeout(app)
    val view = windows.currentView ?: return
    val params = windows.currentParams ?: return
    if (peekLifecycle.isCardHiddenForPicker()) return
    peekLifecycle.markCardHiddenForPicker(params.flags)
    params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
    val wm = app.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
    runCatching { wm?.updateViewLayout(view, params) }
    view.visibility = View.INVISIBLE
}

internal fun BubbleRuntime.resumeFromPicker(app: Context) {
    cancelPickerTimeout()
    peekLifecycle.consumeCardHiddenForPicker()?.let { flagsBefore ->
        val view = windows.currentView
        val params = windows.currentParams
        if (view != null && params != null) {
            params.flags = flagsBefore
            val wm = app.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            runCatching { wm?.updateViewLayout(view, params) }
            view.visibility = View.VISIBLE
        }
    }
    resumePeekFromPicker(app)
}

private fun BubbleRuntime.schedulePickerTimeout(app: Context) {
    cancelPickerTimeout()
    val runnable = Runnable {
        pickerTimeoutRunnable = null
        if (peekLifecycle.shouldDismissOnPickerTimeout()) {
            dismissImmediate(app)
        }
    }
    pickerTimeoutRunnable = runnable
    mainHandler.postDelayed(runnable, BubblePeekController.PICKER_SUSPEND_TIMEOUT_MS)
}

private fun BubbleRuntime.cancelPickerTimeout() {
    pickerTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
    pickerTimeoutRunnable = null
}

/** 摘要 / 输入 / 归类中 / 结果态都可以向下拖动把手：整张卡滑向右边缘、缩成胶囊。 */
internal fun BubbleRuntime.enterPeek(app: Context, baseCenterYOverride: Int? = null) {
    val s = session ?: return
    val view = windows.currentView ?: return
    // busy 只阻止重复提交，不阻止收起；归类中收起后 AI 继续在后台跑。
    if (!BubbleStatePolicy.canCollapse(s.state, s.busy)) return
    if (collapsing) return
    // 已经过了 60 秒：这一轮不再生成胶囊，卡片回弹即可（判定见 BubblePeekController）。
    if (peekLifecycle.isExpired()) {
        view.animate().translationY(0f).alpha(1f)
            .scaleX(1f).scaleY(1f)
            .setDuration(180L)
            .setInterpolator(DecelerateInterpolator())
            .start()
        return
    }
    collapsing = true
    cancelAutoDismiss()
    if (cancelPeekEntrance()) {
        // 入场动画还没跑就被收起：先把卡片摆正，拖动过程才看得见。
        view.alpha = 1f
        view.scaleX = 1f
        view.scaleY = 1f
    }
    if (s.state == BubbleState.INPUT) {
        // 收起时把键盘一起收掉，回来再点输入框继续写。
        hideInput(app, s.noteInput)
    }
    val screenH = app.resources.displayMetrics.heightPixels

    // 卡片被拖动时 translationY 已经偏离原位：用「未位移」的基准算，
    // 再把终点夹进屏幕，胶囊就会落在手指松开的位置，而不是跳回原位。
    val baseCenterY = baseCenterYOverride ?: run {
        val loc = IntArray(2)
        view.getLocationOnScreen(loc)
        loc[1] - view.translationY.toInt() + view.height / 2
    }
    val currentCenterY = baseCenterY + view.translationY.toInt()
    val peekHalf = dp(app, 25)
    val targetCenterY = currentCenterY.coerceIn(
        dp(app, 40) + peekHalf,
        screenH - dp(app, 40) - peekHalf,
    )
    // 缩到 12% 后，卡片视觉中心会被右侧 pivot 拉走；
    // 补一个平移，让它正好落到胶囊出现的位置，看起来像「卡片变成了胶囊」。
    val loc = IntArray(2)
    view.getLocationOnScreen(loc)
    val capsuleCenterX = app.resources.displayMetrics.widthPixels -
        dp(app, 6) - dp(app, 104) / 2f
    val targetTranslationX =
        capsuleCenterX - (loc[0] - view.translationX) - view.width + view.width * 0.06f

    view.animate().cancel()
    view.pivotX = view.width.toFloat()
    view.pivotY = view.height / 2f
    view.animate()
        .translationX(targetTranslationX)
        .translationY((targetCenterY - baseCenterY).toFloat())
        .scaleX(0.12f)
        .scaleY(0.12f)
        .alpha(0f)
        .setDuration(210L)
        .setInterpolator(AccelerateInterpolator())
        .withLayer()
        .withEndAction {
            collapsing = false
            if (session !== s || windows.currentView !== view) {
                // 被新会话/新窗口顶掉：如果卡片还挂着，先还原，别留一张半透明的卡挡点击。
                if (view.isAttachedToWindow) {
                    view.animate().translationX(0f).translationY(0f)
                        .scaleX(1f).scaleY(1f).alpha(1f)
                        .setDuration(180L)
                        .start()
                }
                return@withEndAction
            }
            // 只有确认卡片真的离开窗口，才显示胶囊；否则两张窗会叠在一起。
            if (!windows.removeWindow(app, view)) {
                view.animate().translationX(0f).translationY(0f)
                    .scaleX(1f).scaleY(1f).alpha(1f)
                    .setDuration(180L)
                    .setInterpolator(DecelerateInterpolator())
                    .start()
                return@withEndAction
            }
            windows.currentView = null
            view.scaleX = 1f
            view.scaleY = 1f
            view.alpha = 1f
            view.translationX = 0f
            view.translationY = 0f
            showPeek(app, s)
        }
        .start()
}

private fun BubbleRuntime.showPeek(app: Context, s: BubbleSession) {
    val wm = app.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
    // 任何残留的胶囊/目标先清掉，避免叠出第二颗。
    windows.sweepStaleWindows(app)
    windows.peekView?.let { windows.removeWindow(app, it) }
    windows.peekView = null
    windows.peekParams = null
    isPeeking = false
    if (windows.peekHintView != null) hideDropHint(app)
    val density = app.resources.displayMetrics.density
    fun dp(v: Int): Int = (v * density + 0.5f).toInt()
    // 每次实时读取当前屏幕尺寸，旋转后不沿用旧值。
    val screenW = app.resources.displayMetrics.widthPixels
    val screenH = app.resources.displayMetrics.heightPixels
    val windowW = dp(104)
    val windowH = dp(50)
    val edgeMargin = dp(6)
    val safeTop = dp(24)
    val safeBottom = dp(24)
    // 第一次出现给 60 秒；普通收起剩余不足 20 秒时续到 45 秒；
    // AI 后台运行中不启动销毁倒计时，完成后由 runBusy 续期并开始计时（规则见 BubblePeekController）。
    peekLifecycle.ensureDeadline(isBusy = s.busy)
    windows.ensureConfigCallbacks(app)

    val bubble = FrameLayout(app).apply {
        setPadding(dp(5), dp(5), dp(5), dp(5))
    }

    val sourceColor = when (s.capture.source) {
        CaptureSource.WECHAT -> ContextCompat.getColor(app, R.color.wechat_brand)
        CaptureSource.ALIPAY -> ContextCompat.getColor(app, R.color.alipay_brand)
        else -> Color.parseColor(BubbleStyle.NEUTRAL_BADGE)
    }
    val pill = LinearLayout(app).apply {
        tag = "peek_pill"
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(12), 0, dp(14), 0)
        background = GradientDrawable().apply {
            setColor(Color.parseColor(BubbleStyle.PEEK_BG))
            cornerRadius = dp(999).toFloat()
            setStroke(dp(1), Color.parseColor(BubbleStyle.PEEK_STROKE))
        }
        elevation = dp(8).toFloat()
    }
    val dot = View(app).apply {
        tag = "peek_dot"
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(sourceColor)
        }
    }
    pill.addView(dot, LinearLayout.LayoutParams(dp(8), dp(8)).apply { marginEnd = dp(8) })

    val label = TextView(app).apply {
        tag = "peek_label"
        text = "待记 ${s.pendingCount.coerceAtLeast(1)}"
        textSize = 12f
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(Color.parseColor(BubbleStyle.CARD_TEXT_PRIMARY))
        isSingleLine = true
    }
    pill.addView(label)
    bubble.addView(
        pill,
        FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            dp(36),
            Gravity.CENTER,
        ),
    )
    bubble.contentDescription = "待记 ${s.pendingCount.coerceAtLeast(1)} 笔，点按展开，向下拖动可关闭提醒"

    val (initialX, initialY) = BubbleWindowGeometry.clampPeekPosition(
        anchorRight = peekLifecycle.anchoredRight,
        verticalFraction = peekLifecycle.verticalFraction,
        screenW = screenW,
        screenH = screenH,
        windowW = windowW,
        windowH = windowH,
        edgeMargin = edgeMargin,
        safeTop = safeTop,
        safeBottom = safeBottom,
    )
    val params = WindowManager.LayoutParams(
        windowW,
        windowH,
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        },
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
        PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        x = initialX
        y = initialY
    }

    // 命中区和 ✕ 的视觉大小对齐：横向宽、纵向紧，松手范围好判断。
    val dropHalfW = dp(88)
    val dropHalfH = dp(34)
    val dropHalfWOut = dp(98)
    val dropHalfHOut = dp(46)
    var dropShown = false
    var dropArmed = false

    var downRawX = 0f
    var downRawY = 0f
    var startX = 0
    var startY = 0
    var dragging = false
    var velocity: VelocityTracker? = null
    val touchSlop = ViewConfiguration.get(app).scaledTouchSlop.toFloat()

    fun insideDrop(halfW: Int, halfH: Int): Boolean {
        // 中心点按当前屏幕实时算，旋转后拖动关闭目标跟着底部走。
        val metrics = app.resources.displayMetrics
        val (dropCenterX, dropCenterY) = BubbleWindowGeometry.dropTargetCenter(
            metrics.widthPixels,
            metrics.heightPixels,
            metrics.density,
        )
        val cx = params.x + windowW / 2f
        val cy = params.y + windowH / 2f
        return Math.abs(cx - dropCenterX) <= halfW &&
            Math.abs(cy - dropCenterY) <= halfH
    }

    fun refreshDropTarget() {
        // 先向下拖一点，或已经贴着目标，才把 ✕ 露出来；
        // 只是横向把胶囊挪到另一边时，不打扰用户。
        val near = params.y - startY > dp(16) ||
            insideDrop(dropHalfWOut + dp(6), dropHalfHOut + dp(6))
        if (near != dropShown) {
            dropShown = near
            if (near) showDropHint(app) else hideDropHint(app)
        }
        if (!near) {
            if (dropArmed) {
                dropArmed = false
                setHintHot(app, false)
            }
            bubble.scaleX = 1f
            bubble.scaleY = 1f
            return
        }
        // 外圈进、更外圈才算退出：留迟滞，手抖不会把 ✕ 反复点亮。
        val armed = if (dropArmed) {
            insideDrop(dropHalfWOut, dropHalfHOut)
        } else {
            insideDrop(dropHalfW, dropHalfH)
        }
        if (armed != dropArmed) {
            dropArmed = armed
            setHintHot(app, armed)
            bubble.performHapticFeedback(
                if (armed) HapticFeedbackConstants.LONG_PRESS
                else HapticFeedbackConstants.CONTEXT_CLICK,
            )
        }
        bubble.scaleX = if (dropArmed) 0.84f else 0.94f
        bubble.scaleY = bubble.scaleX
    }

    bubble.setOnTouchListener { _, event ->
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downRawX = event.rawX
                downRawY = event.rawY
                startX = params.x
                startY = params.y
                dragging = false
                dropArmed = false
                velocity?.recycle()
                velocity = VelocityTracker.obtain().also { it.addMovement(event) }
                cancelPeekDismiss()
                // 按下先轻微压缩：既是按压反馈，也提示「这颗胶囊可以拖」。
                bubble.animate().cancel()
                bubble.animate().scaleX(0.94f).scaleY(0.94f)
                    .setDuration(90L).start()
                true
            }

            MotionEvent.ACTION_MOVE -> {
                velocity?.addMovement(event)
                val dx = event.rawX - downRawX
                val dy = event.rawY - downRawY
                if (!dragging &&
                    Math.hypot(dx.toDouble(), dy.toDouble()) > touchSlop
                ) {
                    dragging = true
                    bubble.animate().cancel()
                    bubble.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                }
                if (dragging) {
                    // 边界按当前屏幕实时夹紧：旋转后拖动也不会出屏。
                    val metrics = app.resources.displayMetrics
                    val liveW = metrics.widthPixels
                    val liveH = metrics.heightPixels
                    params.x = (startX + dx).toInt()
                        .coerceIn(edgeMargin, (liveW - windowW - edgeMargin).coerceAtLeast(edgeMargin))
                    params.y = (startY + dy).toInt()
                        .coerceIn(safeTop, (liveH - windowH - safeBottom).coerceAtLeast(safeTop))
                    runCatching { wm.updateViewLayout(bubble, params) }
                    refreshDropTarget()
                }
                true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                // 先把 tracker 收干净：后面的分支可能立刻移除视图。
                val tracker = velocity
                velocity = null
                tracker?.addMovement(event)
                tracker?.computeCurrentVelocity(1000)
                val vx = tracker?.xVelocity ?: 0f
                tracker?.recycle()
                val wasDragging = dragging
                // 以松手时的实际位置判定，不依赖最后一帧 MOVE 是否到达。
                val releasedArmed = wasDragging && dropShown &&
                    insideDrop(dropHalfWOut, dropHalfHOut)
                dragging = false
                dropArmed = false
                dropShown = false
                hideDropHint(app)
                if (wasDragging) {
                    // 记住吸附边与纵向比例，旋转后按新屏幕还原。
                    val metrics = app.resources.displayMetrics
                    peekLifecycle.anchoredRight = params.x + windowW / 2 >= metrics.widthPixels / 2
                    peekLifecycle.verticalFraction = BubbleWindowGeometry.verticalFractionFor(
                        centerY = params.y + windowH / 2,
                        screenH = metrics.heightPixels,
                        windowH = windowH,
                        safeTop = safeTop,
                        safeBottom = safeBottom,
                    )
                }

                if (wasDragging && releasedArmed &&
                    event.actionMasked == MotionEvent.ACTION_UP
                ) {
                    // 关掉前先把胶囊吸进 ✕，动作有落点，而不是原地淡出。
                    cancelPeekDismiss()
                    bubble.setOnTouchListener { _, _ -> true }
                    val metrics = app.resources.displayMetrics
                    val (dropCenterX, dropCenterY) = BubbleWindowGeometry.dropTargetCenter(
                        metrics.widthPixels,
                        metrics.heightPixels,
                        metrics.density,
                    )
                    val tx = dropCenterX - (params.x + windowW / 2f)
                    val ty = dropCenterY - (params.y + windowH / 2f)
                    bubble.animate().cancel()
                    bubble.animate()
                        .translationX(tx)
                        .translationY(ty)
                        .scaleX(0.18f)
                        .scaleY(0.18f)
                        .alpha(0f)
                        .setDuration(170L)
                        .setInterpolator(AccelerateInterpolator())
                        .withEndAction {
                            finishPeekDismiss(app, bubble, notifyDismissed = true)
                        }
                        .start()
                } else if (wasDragging) {
                    snapPeekToEdge(
                        app, wm, bubble, params,
                        app.resources.displayMetrics.widthPixels,
                        edgeMargin, windowW,
                        vx,
                    )
                    bubble.animate().scaleX(1f).scaleY(1f).alpha(1f)
                        .setDuration(140L).start()
                    schedulePeekDismiss(app)
                } else {
                    exitPeek(app)
                }
                true
            }

            else -> false
        }
    }

    try {
        bubble.alpha = 0f
        bubble.scaleX = 0.86f
        bubble.scaleY = 0.86f
        wm.addView(bubble, params)
        windows.peekView = bubble
        windows.peekParams = params
        isPeeking = true
        updatePeekBadge(s)
        bubble.animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(160L)
            .setInterpolator(DecelerateInterpolator())
            .start()
        // AI 后台运行中先不启动销毁倒计时，完成后再计时。
        if (!s.busy) schedulePeekDismiss(app)
    } catch (_: Throwable) {
        windows.peekView = null
        windows.peekParams = null
        isPeeking = false
        windows.releaseConfigCallbacksIfIdle()
    }
}

private fun BubbleRuntime.snapPeekToEdge(
    app: Context,
    wm: WindowManager,
    view: View,
    params: WindowManager.LayoutParams,
    screenW: Int,
    margin: Int,
    windowSize: Int,
    velocityX: Float,
) {
    val fling = dp(app, 420).toFloat()
    val target = when {
        velocityX < -fling -> margin
        velocityX > fling -> screenW - windowSize - margin
        params.x + windowSize / 2 < screenW / 2 -> margin
        else -> screenW - windowSize - margin
    }
    peekLifecycle.anchoredRight = target + windowSize / 2 >= screenW / 2
    ValueAnimator.ofInt(params.x, target).apply {
        duration = 180L
        interpolator = DecelerateInterpolator()
        addUpdateListener {
            params.x = it.animatedValue as Int
            runCatching { wm.updateViewLayout(view, params) }
        }
        start()
    }
}

/** 关闭目标：底部居中的小胶囊 ✕。只有把胶囊拖到它上面松手才会关闭。 */
private fun BubbleRuntime.showDropHint(app: Context) {
    if (windows.peekHintView != null) return
    val wm = app.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return

    val target = TextView(app).apply {
        tag = "peek_drop_target"
        text = "✕ 拖到此处关闭"
        textSize = 12.5f
        gravity = Gravity.CENTER
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(Color.parseColor(BubbleStyle.CARD_TEXT_PRIMARY))
        background = GradientDrawable().apply {
            setColor(Color.parseColor(BubbleStyle.PEEK_BG))
            cornerRadius = dp(app, 999).toFloat()
            setStroke(dp(app, 1), Color.parseColor(BubbleStyle.PEEK_STROKE))
        }
        elevation = dp(app, 8).toFloat()
    }

    val params = WindowManager.LayoutParams(
        dp(app, 156),
        dp(app, 40),
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        },
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
        PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        y = dp(app, 64)
    }
    try {
        target.alpha = 0f
        target.translationY = dp(app, 10).toFloat()
        wm.addView(target, params)
        windows.peekHintView = target
        windows.peekHintParams = params
        target.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(150L)
            .start()
    } catch (_: Throwable) {
        windows.peekHintView = null
        windows.peekHintParams = null
    }
}

/** 只在「进 / 出目标」这一刻调用，避免拖动时每一帧都重建 drawable。 */
private fun BubbleRuntime.setHintHot(app: Context, hot: Boolean) {
    val target = windows.peekHintView as? TextView ?: return
    target.text = if (hot) "松手关闭" else "✕ 拖到此处关闭"
    target.setTextColor(if (hot) Color.WHITE else Color.parseColor(BubbleStyle.CARD_TEXT_PRIMARY))
    target.background = GradientDrawable().apply {
        setColor(Color.parseColor(if (hot) BubbleStyle.HOT_BG else BubbleStyle.PEEK_BG))
        cornerRadius = dp(app, 999).toFloat()
        setStroke(
            dp(app, 1),
            if (hot) ContextCompat.getColor(app, R.color.danger_color) else Color.parseColor(BubbleStyle.PEEK_STROKE),
        )
    }
    target.animate()
        .scaleX(if (hot) 1.06f else 1f)
        .scaleY(if (hot) 1.06f else 1f)
        .setDuration(120L)
        .start()
    // 胶囊边框同步变红，明确“松手就关”。
    val pill = windows.peekView?.findViewWithTag<View>("peek_pill")
    if (pill != null) {
        pill.background = GradientDrawable().apply {
            setColor(Color.parseColor(BubbleStyle.PEEK_BG))
            cornerRadius = dp(app, 999).toFloat()
            setStroke(
                dp(app, 1),
                if (hot) ContextCompat.getColor(app, R.color.danger_color) else Color.parseColor(BubbleStyle.PEEK_STROKE),
            )
        }
    }
}

private fun BubbleRuntime.hideDropHint(app: Context) {
    val hint = windows.peekHintView ?: return
    windows.peekHintView = null
    windows.peekHintParams = null
    hint.animate().alpha(0f).setDuration(100L)
        .withEndAction { windows.removeWindow(app, hint) }
        .start()
}

/**
 * 新事件到达时让胶囊先 pulse 一下，再弹最新摘要：
 * 用户能感知「有新增」，而不是胶囊无声被替换。
 */
internal fun BubbleRuntime.pulsePeek(app: Context) {
    mainHandler.post {
        val view = windows.peekView ?: return@post
        val label = view.findViewWithTag<TextView>("peek_label")
        view.animate().cancel()
        view.animate()
            .scaleX(1.35f)
            .scaleY(1.35f)
            .alpha(0.88f)
            .setDuration(180L)
            .setInterpolator(DecelerateInterpolator())
            .withEndAction {
                if (windows.peekView !== view) return@withEndAction
                view.animate()
                    .scaleX(1f)
                    .scaleY(1f)
                    .alpha(1f)
                    .setDuration(200L)
                    .setInterpolator(OvershootInterpolator(1.2f))
                    .start()
            }
            .start()
        // 数字变化太小，短暂换成「新待记」，看完再回到实时状态文案。
        if (label != null) {
            label.text = "新待记"
            mainHandler.postDelayed({
                if (windows.peekView === view) session?.let { updatePeekBadge(it) }
            }, 900L)
        }
    }
}

internal fun BubbleRuntime.updatePeekBadge(s: BubbleSession) {
    val view = windows.peekView ?: return
    val label = view.findViewWithTag<TextView>("peek_label") ?: return
    val dot = view.findViewWithTag<View>("peek_dot")
    val sourceColor = when (s.capture.source) {
        CaptureSource.WECHAT -> ContextCompat.getColor(s.app, R.color.wechat_brand)
        CaptureSource.ALIPAY -> ContextCompat.getColor(s.app, R.color.alipay_brand)
        else -> Color.parseColor(BubbleStyle.NEUTRAL_BADGE)
    }
    val (text, color) = when (s.backgroundStatus) {
        PeekBgStatus.WORKING -> "归类中…" to ContextCompat.getColor(s.app, R.color.ai_accent)
        PeekBgStatus.READY -> "已归类" to ContextCompat.getColor(s.app, R.color.income_color)
        PeekBgStatus.ERROR -> "待重试" to ContextCompat.getColor(s.app, R.color.danger_color)
        PeekBgStatus.IDLE -> "待记 ${s.pendingCount.coerceAtLeast(1)}" to sourceColor
    }
    label.text = text
    dot?.background = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color)
    }
    view.contentDescription = when (s.backgroundStatus) {
        PeekBgStatus.WORKING -> "AI 归类中，点按展开"
        PeekBgStatus.READY -> "已归类，点按确认入账"
        PeekBgStatus.ERROR -> "归类失败，点按重试"
        PeekBgStatus.IDLE -> "待记 ${s.pendingCount.coerceAtLeast(1)} 笔，点按展开，向下拖动可关闭提醒"
    }
}

private fun refreshActionButtonsAfterPeek(s: BubbleSession) {
    val idle = !s.busy
    s.inputRecordButton.isEnabled = idle
    s.inputRecordButton.alpha = if (idle) 1f else 0.6f
    s.resultAdjustButton.isEnabled = idle
    s.resultAdjustButton.alpha = if (idle) 1f else 0.6f
    val blocked = BubbleRecordPolicy.isResultConfirmDisabledForMissingCategory(s.capture)
    s.resultRecordButton.isEnabled = idle && !blocked
    s.resultRecordButton.alpha = when {
        !idle -> 0.6f
        blocked -> 0.45f
        else -> 1f
    }
}

private fun BubbleRuntime.exitPeek(app: Context) {
    val bubble = windows.peekView ?: return
    val wm = app.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
    val s = session ?: return
    val root = s.root
    val params = windows.currentParams ?: return
    cancelPeekDismiss()
    bubble.animate().cancel()
    bubble.setOnTouchListener(null)
    // 先确认胶囊真的能移除，再去加卡片；删不掉就保持胶囊原样，
    // 绝不让「卡片 + 胶囊」叠在一起，把下面的按钮点不到。
    if (!windows.removeWindow(app, bubble)) {
        bubble.animate().alpha(1f).scaleX(1f).scaleY(1f)
            .setDuration(120L).start()
        schedulePeekDismiss(app)
        return
    }
    windows.peekView = null
    windows.peekParams = null
    isPeeking = false
    collapsing = false
    if (windows.currentView != null) return

    cancelPeekEntrance()
    // 胶囊期间 runBusy 可能已结束，但那时不会重走 applyState：展开前按当前 busy / 缺分类状态
    // 重刷按钮，避免「记账」键停在 isEnabled=false 点不动。
    refreshActionButtonsAfterPeek(s)
    // 展开前按当前屏幕重算宽度与贴底距离，避免横竖屏切换后沿用旧值。
    val metrics = app.resources.displayMetrics
    params.width = BubbleWindowGeometry.computeCardWidth(metrics.widthPixels, metrics.density)
    params.y = if (s.state == BubbleState.INPUT) dp(app, 14) else dp(app, 68)
    root.animate().cancel()
    root.alpha = 0f
    root.scaleX = 0.12f
    root.scaleY = 0.12f
    root.translationX = 0f
    root.translationY = 0f
    // 收起输入态时 hideInput 把窗口改成了 NOT_FOCUSABLE，而这边复用的是同一个
    // LayoutParams。重新拉起后必须按当前状态恢复 flags，否则输入框看得见却拿不到
    // 窗口焦点，点它不会弹输入法。
    if (s.state == BubbleState.INPUT) {
        params.flags = BubbleWindowFlags.FLAGS_FOCUSABLE_WINDOW
        params.softInputMode = BubbleWindowFlags.INPUT_SOFT_INPUT_MODE
    } else {
        params.flags = BubbleWindowFlags.FLAGS_PASSIVE_WINDOW
    }
    try {
        wm.addView(root, params)
        windows.currentView = root
        val runnable = Runnable {
            peekEntranceRunnable = null
            if (windows.currentView !== root || !root.isAttachedToWindow) return@Runnable
            root.pivotX = root.width.toFloat()
            root.pivotY = root.height / 2f
            root.animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(240L)
                .setInterpolator(DecelerateInterpolator())
                .start()
            // 按当前状态恢复窗口焦点与定时器：
            when (s.state) {
                BubbleState.INPUT -> enableWindowFocus(app)
                BubbleState.SUMMARY -> scheduleAutoPeek(app, 2_500L)
                // CLASSIFYING 保持等待态，AI 继续跑；退路按钮一直在卡片上。
                else -> Unit
            }
        }
        peekEntranceRunnable = runnable
        root.post(runnable)
    } catch (_: Throwable) {
        windows.currentView = null
        windows.releaseConfigCallbacksIfIdle()
    }
}

/** 到期/主动关闭时：胶囊淡出，只留悬浮窗。 */
internal fun BubbleRuntime.fadePeekOut(app: Context, notifyDismissed: Boolean = false) {
    val bubble = windows.peekView ?: return
    cancelPeekDismiss()
    hideDropHint(app)
    isPeeking = false
    // 淡出期间不再响应点击，避免又弹回卡片。
    bubble.setOnTouchListener { _, _ -> true }
    bubble.animate().cancel()
    bubble.animate()
        .alpha(0f)
        .scaleX(0.7f)
        .scaleY(0.7f)
        .setDuration(180L)
        .withEndAction { finishPeekDismiss(app, bubble, notifyDismissed) }
        .start()
}

/** 胶囊离场（淡出或吸进 ✕）后的统一收尾。 */
private fun BubbleRuntime.finishPeekDismiss(app: Context, bubble: View, notifyDismissed: Boolean) {
    // 动画期间可能已经有新的气泡顶上来：只有「这颗还是当前胶囊」才清状态，
    // 否则会把新会话一起清掉。
    val wasCurrent = windows.peekView === bubble
    if (wasCurrent) {
        cancelPeekDismiss()
        hideDropHint(app)
    }
    val removed = windows.removeWindow(app, bubble)
    if (removed && wasCurrent) {
        windows.peekView = null
        windows.peekParams = null
        isPeeking = false
    } else if (!removed) {
        // 极端 ROM 上第一次删不掉，隔一帧再补一刀。
        mainHandler.postDelayed({ windows.removeWindow(app, bubble) }, 300L)
    }
    if (removed && notifyDismissed && wasCurrent) {
        session?.workJob?.cancel()
        session = null
        peekLifecycle.clearDeadline()
        windows.releaseConfigCallbacksIfIdle()
        onDismissed?.invoke()
    } else if (removed && wasCurrent) {
        windows.releaseConfigCallbacksIfIdle()
    }
}

internal fun BubbleRuntime.scheduleAutoDismiss(app: Context, delayMs: Long) {
    cancelAutoDismiss()
    val runnable = Runnable { dismissImmediate(app) }
    dismissRunnable = runnable
    mainHandler.postDelayed(runnable, delayMs)
}

internal fun BubbleRuntime.cancelAutoDismiss() {
    dismissRunnable?.let { mainHandler.removeCallbacks(it) }
    dismissRunnable = null
}

internal fun BubbleRuntime.dismissImmediate(app: Context, notifyDismissed: Boolean = true) {
    collapsing = false
    // 关掉气泡必须终止后台任务：否则点了 ✕ 还会偷偷归类/入账。
    session?.workJob?.cancel()
    session?.workJob = null
    cancelAutoDismiss()
    cancelPeekDismiss()
    cancelPeekEntrance()
    cancelPickerTimeout()
    hideDropHint(app)
    val hadPeek = windows.peekView != null
    windows.peekView?.let { windows.removeWindow(app, it) }
    windows.peekView = null
    windows.peekParams = null
    isPeeking = false
    // peek 计时/抑制/选图隐藏标记清零（窗口移除动作仍在上下文本函数内执行）。
    peekLifecycle.clearLifecycle()
    val view = windows.currentView ?: run {
        windows.sweepStaleWindows(app)
        session = null
        windows.releaseConfigCallbacksIfIdle()
        if (notifyDismissed && hadPeek) onDismissed?.invoke()
        return
    }
    windows.currentView = null
    windows.currentParams = null
    session = null
    windows.removeWindow(app, view)
    windows.sweepStaleWindows(app)
    windows.releaseConfigCallbacksIfIdle()
    if (notifyDismissed) {
        onDismissed?.invoke()
    }
}

internal fun BubbleRuntime.enableWindowFocus(app: Context) {
    val wm = app.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
    val view = windows.currentView ?: return
    val params = windows.currentParams ?: return
    params.flags = BubbleWindowFlags.FLAGS_FOCUSABLE_WINDOW
    // 只把窗口变成可聚焦，不主动弹键盘：点「智能记账」时整张卡被键盘顶高太突兀，
    // 让用户点输入框再弹，动作发生在预期里。
    params.softInputMode = BubbleWindowFlags.INPUT_SOFT_INPUT_MODE
    // 输入态贴底 14dp：软键盘弹起时 ADJUST_RESIZE 让整卡停在键盘上方，不会被顶出屏幕。
    params.y = dp(app, 14)
    runCatching { wm.updateViewLayout(view, params) }
}

internal fun BubbleRuntime.hideInput(app: Context, targetEdit: android.widget.EditText) {
    val imm = app.getSystemService(Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
    imm?.hideSoftInputFromWindow(targetEdit.windowToken, 0)
    targetEdit.clearFocus()
    val wm = app.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
    val view = windows.currentView ?: return
    val params = windows.currentParams ?: return
    params.flags = BubbleWindowFlags.FLAGS_PASSIVE_WINDOW
    runCatching { wm.updateViewLayout(view, params) }
}
