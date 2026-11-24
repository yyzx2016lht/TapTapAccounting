package com.taostudio.tapaccounting.capture.notify

import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import com.taostudio.tapaccounting.capture.CaptureApp
import com.taostudio.tapaccounting.capture.CaptureInboxEvents
import com.taostudio.tapaccounting.capture.contract.CaptureStatus
import com.taostudio.tapaccounting.capture.data.PaymentCapture
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 付款瞬间的底部微胶囊气泡。
 *
 * 三态：
 * - 摘要态：[智能记账] [详细修改] [跳过] + ✕
 * - 输入态：[保存备注] [记这笔]
 * - 结果态：归类：水果 [记这笔] [修改] / ✓ 已记
 *
 * 直接写账只走普通收支：转账/还款/退款、金额缺失、资产未映射、可能已记、
 * 暂时无法写入账单或归类失败都会转交敲敲记账悬浮窗修改。
 *
 * 本对象只保留对外 API、窗口生命周期与 peek 调度门面：
 * 主卡片渲染/按钮见 [BubbleMainCardRenderer]（`BubbleMainCardRenderer.kt`），
 * 拆分流程见 `BubbleSplitFlowController.kt`，归类/入账见 `BubbleImportCoordinator.kt`，
 * peek 窗口动作见 `BubblePeekRenderer.kt`，数据模型见 `BubbleModels.kt`。
 */
object CaptureBubbleManager {

    private val runtime = BubbleRuntime()

    /** OverlayService 用来在气泡消失后判断自己是否该停掉。 */
    var onDismissed: (() -> Unit)?
        get() = runtime.onDismissed
        set(value) {
            runtime.onDismissed = value
        }

    fun canDrawOverlays(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(context)

    private fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density + 0.5f).toInt()

    // ------------------------------------------------- 屏幕旋转 / 实时尺寸
    // 回调注册与窗口移除见 BubbleWindowManager（windows.currentView/windows.peekView 的唯一 owner）。

    /**
     * 横竖屏切换：卡片按新屏宽重算宽度并保持输入态/摘要态各自的贴底距离；
     * 胶囊按吸附边 + 纵向比例还原；拖动关闭目标保持底部居中。
     */
    fun onConfigurationChanged(context: Context) {
        val app = context.applicationContext
        val metrics = app.resources.displayMetrics
        runtime.mainHandler.post {
            val state = runtime.session?.state
            runtime.windows.updateCardLayout(
                app = app,
                width = BubbleWindowGeometry.computeCardWidth(metrics.widthPixels, metrics.density),
                y = if (state == BubbleState.INPUT) dp(app, 14) else dp(app, 68),
            )
            runtime.windows.peekParams?.let { peekParams ->
                val (x, y) = BubbleWindowGeometry.clampPeekPosition(
                    anchorRight = runtime.peekLifecycle.anchoredRight,
                    verticalFraction = runtime.peekLifecycle.verticalFraction,
                    screenW = metrics.widthPixels,
                    screenH = metrics.heightPixels,
                    windowW = peekParams.width,
                    windowH = peekParams.height,
                    edgeMargin = dp(app, 6),
                    safeTop = dp(app, 24),
                    safeBottom = dp(app, 24),
                )
                runtime.windows.updatePeekLayout(app, x, y)
            }
            // 提示层用 BOTTOM gravity，本来就是贴新底对齐；这里顺手刷新一次宽度口径。
            runtime.windows.refreshHintLayout(app)
        }
    }

    // 窗口移除与补删见 BubbleWindowManager.removeWindow/sweepStaleWindows（唯一 owner）。

    /** OverlayService 判断自己是否还被气泡占用（状态归 [BubbleWindowManager]）。 */
    fun isShowing(): Boolean = runtime.windows.isShowing()

    /** 当前是否只剩右侧小圈（胶囊）；完整摘要卡不算。 */
    fun isPeeking(): Boolean = runtime.isPeeking && runtime.windows.peekView != null

    /**
     * 新事件到达时让胶囊先 pulse 一下，再弹最新摘要：
     * 用户能感知「有新增」，而不是胶囊无声被替换。
     *
     * 1.18 倍缩放几乎看不出来，这里放大到 1.35 并轻微透明 + 文案临时换成「新待记」，
     * 保证在小胶囊上看得出「刚刚来了一笔」。
     */
    fun pulsePeek(context: Context) = runtime.pulsePeek(context.applicationContext)

    /**
     * 气泡已经在屏幕上时，后续同一笔支付的其它事件只更新“待记 N 笔”，
     * 不再 dismiss 重建成第二个气泡。
     */
    fun updatePendingCount(count: Int) {
        val current = runtime.session ?: return
        current.pendingCount = count
        runtime.mainHandler.post {
            if (runtime.session === current) {
                current.renderSummary()
                if (runtime.isPeeking) runtime.updatePeekBadge(current)
            }
        }
    }

    /**
     * 任何地方（收件箱 / 悬浮窗 / 通知）把这笔记下或不计，都要立刻收掉胶囊；
     * 这也是「一分钟内只有记下或不计能结束小球」的另一半。
     */
    private fun ensureInboxWatcher(app: Context) {
        if (runtime.inboxWatcherJob?.isActive == true) return
        runtime.inboxWatcherJob = runtime.scope.launch {
            CaptureInboxEvents.changes.collect {
                val s = runtime.session ?: return@collect
                val repo = CaptureApp.from(s.app).repository
                val latest = withContext(Dispatchers.IO) {
                    repo.findById(s.capture.id)
                } ?: return@collect
                if (latest.status != CaptureStatus.PENDING) {
                    runtime.dismissImmediate(s.app, notifyDismissed = true)
                } else {
                    val count = withContext(Dispatchers.IO) { repo.countPending() }
                    updatePendingCount(count.coerceAtLeast(1))
                }
            }
        }
    }

    fun showBubble(context: Context, capture: PaymentCapture, pendingCount: Int) {
        val app = context.applicationContext
        if (!canDrawOverlays(app)) return
        runtime.mainHandler.post {
            showBubbleOnMain(app, capture, pendingCount)
        }
    }

    /**
     * 连续多笔付款不串号：当前是摘要态或已收起胶囊（且没有 AI 在跑）时，
     * 直接换成最新一笔并刷新金额 / 商户 / 渠道徽标 / 笔数，而不是永远停在第一笔。
     */
    private fun tryMergeNewCapture(app: Context, capture: PaymentCapture, pendingCount: Int): Boolean {
        val s = runtime.session ?: return false
        if (s.busy) {
            // AI 正在跑：绝不能 dismiss 重建把后台任务杀掉，只把笔数刷新一下。
            s.pendingCount = pendingCount.coerceAtLeast(s.pendingCount)
            s.renderSummary()
            if (runtime.isPeeking) runtime.updatePeekBadge(s)
            return true
        }
        val mergeable = if (runtime.isPeeking) true else s.state == BubbleState.SUMMARY
        if (!mergeable) return false
        if (s.capture.id == capture.id && s.pendingCount == pendingCount) return false
        s.capture = capture
        s.pendingCount = pendingCount.coerceAtLeast(1)
        s.inputStatusOverride = null
        s.refundSource = null
        s.backgroundStatus = PeekBgStatus.IDLE
        s.onCaptureReplaced?.invoke(capture)
        s.renderSummary()
        if (runtime.isPeeking) {
            // 胶囊态收到新一笔：回到摘要语义，点开就是最新这笔。
            s.state = BubbleState.SUMMARY
            s.applyVisibility()
            // 已收起时不要把「2 秒自动收起」定时器挂上，否则点开瞬间又被缩回。
            runtime.cancelAutoDismiss()
            runtime.updatePeekBadge(s)
            pulsePeek(app)
        }
        ensureInboxWatcher(app)
        return true
    }

    private fun showBubbleOnMain(app: Context, capture: PaymentCapture, pendingCount: Int) {
        if (tryMergeNewCapture(app, capture, pendingCount)) return
        runtime.dismissImmediate(app, notifyDismissed = false)
        runtime.windows.sweepStaleWindows(app)
        ensureInboxWatcher(app)
        val wm = app.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        runtime.windows.ensureConfigCallbacks(app)

        val card = BubbleMainCardRenderer.build(runtime, app, wm, capture, pendingCount)
        val s = card.session

        val params = WindowManager.LayoutParams().apply {
            width = BubbleWindowGeometry.computeCardWidth(
                app.resources.displayMetrics.widthPixels,
                app.resources.displayMetrics.density,
            )
            height = WindowManager.LayoutParams.WRAP_CONTENT
            type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            }
            flags = BubbleWindowFlags.FLAGS_PASSIVE_WINDOW
            format = PixelFormat.TRANSLUCENT
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = dp(app, 68)
        }

        try {
            card.root.alpha = 0f
            card.root.translationY = dp(app, 24).toFloat()
            wm.addView(card.root, params)
            runtime.windows.currentView = card.root
            runtime.windows.currentParams = params
            runtime.session = s
            (card.root.parent as? View)?.setOnTouchListener { _, event ->
                if (event.action == MotionEvent.ACTION_OUTSIDE && s.state == BubbleState.SUMMARY) {
                    runtime.enterPeek(app)
                    true
                } else {
                    false
                }
            }
            card.root.animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(220L)
                .start()

            if (card.isRefund) {
                card.loadRefundSourceAsync()
            }
        } catch (_: Throwable) {
            runtime.windows.currentView = null
            runtime.windows.currentParams = null
            runtime.session = null
            runtime.windows.releaseConfigCallbacksIfIdle()
        }
    }

    // ------------------------------------------------------- 临时隐藏（敲击页面 / 选图）

    /** 敲击记账页面打开：胶囊先隐藏，关页面再恢复，60 秒计时照走。 */
    fun suspendPeekForOverlay(context: Context) =
        runtime.suspendPeekForOverlay(context.applicationContext)

    fun resumePeekAfterOverlay(context: Context) =
        runtime.resumePeekAfterOverlay(context.applicationContext)

    /** 系统选图期间隐藏，避免悬浮窗盖住选择器。 */
    fun suspendPeekForPicker(context: Context) =
        runtime.suspendPeekForPicker(context.applicationContext)

    fun resumePeekFromPicker(context: Context) =
        runtime.resumePeekFromPicker(context.applicationContext)

    /** 选图期间连卡片一起藏起来并放掉触摸，回来再恢复；60 秒未返回则自动销毁隐形窗口释放状态锁。 */
    fun suspendForPicker(context: Context) =
        runtime.suspendForPicker(context.applicationContext)

    fun resumeFromPicker(context: Context) =
        runtime.resumeFromPicker(context.applicationContext)

    /** 到期/主动关闭时：胶囊淡出，只留悬浮窗。 */
    fun fadePeekOut(context: Context, notifyDismissed: Boolean = false) =
        runtime.fadePeekOut(context.applicationContext, notifyDismissed)

    fun dismissImmediate(context: Context, notifyDismissed: Boolean = true) =
        runtime.dismissImmediate(context.applicationContext, notifyDismissed)
}
