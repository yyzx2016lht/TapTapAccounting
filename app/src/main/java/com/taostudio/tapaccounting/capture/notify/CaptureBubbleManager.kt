package com.taostudio.tapaccounting.capture.notify

import android.animation.ValueAnimator
import android.content.ComponentCallbacks
import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.taostudio.tapaccounting.ImagePickerActivity
import com.taostudio.tapaccounting.capture.CaptureApp
import com.taostudio.tapaccounting.capture.CaptureInboxEvents
import com.taostudio.tapaccounting.capture.bridge.CaptureBridgeClient
import com.taostudio.tapaccounting.capture.bridge.CaptureNoteClassifier
import com.taostudio.tapaccounting.capture.bridge.RuleLearningManager
import com.taostudio.tapaccounting.capture.contract.CaptureSource
import com.taostudio.tapaccounting.capture.contract.CaptureSources
import com.taostudio.tapaccounting.capture.contract.CaptureStatus
import com.taostudio.tapaccounting.capture.contract.ImportBill
import com.taostudio.tapaccounting.capture.contract.ImportItemStatus
import com.taostudio.tapaccounting.capture.contract.LocalBillType
import com.taostudio.tapaccounting.capture.data.CaptureMerchant
import com.taostudio.tapaccounting.capture.data.CaptureTypeRules
import com.taostudio.tapaccounting.capture.data.CategorySource
import com.taostudio.tapaccounting.capture.data.PaymentCapture
import com.taostudio.tapaccounting.capture.ui.TransferConfirmSheet
import com.taostudio.tapaccounting.data.local.AppDatabase
import com.taostudio.tapaccounting.capture.ui.SplitConfirmSheet
import com.taostudio.tapaccounting.R
import com.taostudio.tapaccounting.ui.dialog.OverlayDialogs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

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
 */
object CaptureBubbleManager {

    /**
     * 输入态窗口必须去掉 FLAG_NOT_FOCUSABLE：输入框拿不到窗口焦点时，
     * 点它不会唤起输入法。摘要/结果态则保持不可聚焦，不抢宿主 App 的输入焦点。
     */
    private val FLAGS_FOCUSABLE_WINDOW: Int =
        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
    private val FLAGS_PASSIVE_WINDOW: Int =
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
    private val INPUT_SOFT_INPUT_MODE: Int =
        WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN or
            WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE

    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** 普通 AI 归类 / 入账的客户端超时；图片拆单另用 60 秒。 */
    private const val AI_TIMEOUT_MS = 25_000L
    private const val IMAGE_SPLIT_TIMEOUT_MS = 60_000L
    /** 胶囊续期：普通收起剩太少时续到 45 秒；AI 后台完成也开始 45 秒倒计时。 */
    private const val PEEK_EXTEND_MS = 45_000L
    private const val PEEK_RENEW_THRESHOLD_MS = 20_000L

    private var currentView: View? = null
    private var currentParams: WindowManager.LayoutParams? = null
    private var dismissRunnable: Runnable? = null
    private var session: BubbleSession? = null

    /** 收起后贴在屏幕右上角的小圈（显示金额），最多停留 60 秒。 */
    private var peekView: View? = null
    private var peekParams: WindowManager.LayoutParams? = null
    private var peekDismissRunnable: Runnable? = null
    private var peekHintView: View? = null
    private var peekHintParams: WindowManager.LayoutParams? = null
    /** 胶囊当前吸附边（默认右侧）与纵向比例：旋转后按新屏幕尺寸还原。 */
    private var peekAnchoredRight: Boolean = BubbleWindowGeometry.DEFAULT_ANCHOR_RIGHT
    private var peekVerticalFraction: Float = BubbleWindowGeometry.DEFAULT_VERTICAL_FRACTION
    /** 屏幕旋转监听；气泡/胶囊全部消失时注销，避免泄漏 applicationContext。 */
    private var configCallbacks: ComponentCallbacks? = null
    private var configCallbacksApp: Context? = null
    /** 「重新拉起卡片」的入场动画；下一次收起前必须取消，避免和收起动画打架。 */
    private var peekEntranceRunnable: Runnable? = null
    /** 极端情况下 removeView 失败留下的窗口，下次切换时补删。 */
    private val staleWindows = mutableSetOf<View>()
    /** 收起动画进行中：防止自动收起和手势收起同时跑两遍。 */
    private var collapsing = false
    /** 胶囊第一次出现就定死的 60 秒硬截止时间（elapsedRealtime）。 */
    private var peekDeadlineAt = 0L
    /** 胶囊被临时隐藏的原因（敲击页面 / 图片选择），全部解除才恢复。 */
    private val peekSuppressors = mutableSetOf<String>()
    private var peekFlagsBeforeSuppress = 0
    private var cardHiddenForPicker = false
    private var cardFlagsBeforePicker = 0
    private var pickerTimeoutRunnable: Runnable? = null
    private const val PICKER_SUSPEND_TIMEOUT_MS = 60_000L
    private var inboxWatcherJob: Job? = null
    @Volatile
    private var isPeeking: Boolean = false

    /** OverlayService 用来在气泡消失后判断自己是否该停掉。 */
    @Volatile
    var onDismissed: (() -> Unit)? = null


    private class BubbleSession(
        val app: Context,
        val root: LinearLayout,
        val amountText: TextView,
        val subText: TextView,
        val countText: TextView,
        val sourceBadge: TextView,
        val statusText: TextView,
        val noteRow: LinearLayout,
        val noteInput: EditText,
        var splitEnabled: Boolean,
        val summaryActions: LinearLayout,
        val inputActions: LinearLayout,
        val resultActions: LinearLayout,
        val classifyingActions: LinearLayout,
        val bookRow: LinearLayout,
        val inputRecordButton: TextView,
        val resultRecordButton: TextView,
        val resultAdjustButton: TextView,
        var capture: PaymentCapture,
        var pendingCount: Int,
        var refundSource: com.taostudio.tapaccounting.data.local.entity.Bill? = null,
        var busy: Boolean = false,
        var state: BubbleState = BubbleState.SUMMARY,
        /** 归类失败时保留在输入态的自定义提示；成功/重新打开输入时清空。 */
        var inputStatusOverride: String? = null,
        /** 当前 AI / 拆分任务的 Job：主动取消 / 关闭气泡时必须一起取消。 */
        var workJob: Job? = null,
        /** 收起成胶囊后的后台状态，决定圆点颜色与文案。 */
        var backgroundStatus: PeekBgStatus = PeekBgStatus.IDLE,
        /** 连续多笔待记到来时，用它刷新渠道徽标 / 金额 / 商户与账本 chip。 */
        var onCaptureReplaced: ((PaymentCapture) -> Unit)? = null,
    ) {
        /** 只切换各区块可见性（不含定时器/焦点），供收起态合并新待记时同步 UI。 */
        fun applyVisibility() {
            noteRow.visibility = if (state == BubbleState.INPUT) View.VISIBLE else View.GONE
            inputActions.visibility = if (state == BubbleState.INPUT) View.VISIBLE else View.GONE
            summaryActions.visibility = if (state == BubbleState.SUMMARY) View.VISIBLE else View.GONE
            resultActions.visibility = if (state == BubbleState.RESULT) View.VISIBLE else View.GONE
            classifyingActions.visibility = if (state == BubbleState.CLASSIFYING) View.VISIBLE else View.GONE
            statusText.visibility = if (state == BubbleState.SUMMARY) View.GONE else View.VISIBLE
            bookRow.visibility = if (state == BubbleState.RESULT) View.VISIBLE else View.GONE
        }

        fun renderSummary() {
            val item = capture
            val refund = item.subType == LocalBillType.SUBTYPE_REFUND || item.needsRefundLink
            val income = item.billType == LocalBillType.TYPE_INCOME
            val transfer = BubbleRecordPolicy.isTransfer(item)
            val amountPrefix = if (income || refund) "+¥" else "¥"
            val amountStr = item.amountCents?.let {
                String.format(Locale.CHINA, "%s%.2f", amountPrefix, it / 100.0)
            } ?: "金额待补"
            amountText.text = amountStr
            countText.text = "待记 ${pendingCount.coerceAtLeast(1)} 笔"
            // 转账要让人一眼看出钱从哪走到哪，只显示转出账户等于没信息。
            val assetStr = if (transfer) {
                listOfNotNull(item.assetName ?: item.paymentMethodRaw, item.toAssetName)
                    .filter { it.isNotBlank() }
                    .joinToString(" → ")
                    .takeIf { it.isNotEmpty() }
            } else {
                item.assetName ?: item.paymentMethodRaw
            }
            val assetLimit = if (transfer) 18 else 8
            if (refund) {
                val source = refundSource
                subText.maxLines = 2
                subText.text = buildString {
                    if (source != null) {
                        val sourceTime = if (source.time in 1..9_999_999_999L) source.time * 1000L else source.time
                        val date = SimpleDateFormat("MM-dd", Locale.getDefault()).format(Date(sourceTime))
                        append("已匹配原账单：")
                        append(source.categoryName.takeIf { it.isNotBlank() } ?: "支出")
                        append(" ")
                        val sourceAmount = source.originalAmount.takeIf { it > 0.0 } ?: source.amount
                        append(String.format(Locale.CHINA, "¥%.2f", sourceAmount))
                        append(" ")
                        append(date)
                    } else {
                        append("未匹配原账单，点开去关联")
                    }
                }
            } else {
                subText.maxLines = 1
                subText.text = buildString {
                    CaptureMerchant.preferred(item)?.takeIf { it.isNotBlank() }?.let { append(it.take(16)) }
                    val method = assetStr
                    if (!method.isNullOrBlank()) {
                        if (isNotEmpty()) append(" · ")
                        append(method.take(assetLimit))
                    }
                    if (isEmpty()) append(if (income) "收入待记" else "付款待记")
                }
            }
        }
    }

    fun canDrawOverlays(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(context)

    private fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density + 0.5f).toInt()

    // ------------------------------------------------- 屏幕旋转 / 实时尺寸

    private fun ensureConfigCallbacks(app: Context) {
        if (configCallbacks != null) return
        val callback = object : ComponentCallbacks {
            override fun onConfigurationChanged(newConfig: Configuration) {
                onConfigurationChanged(app)
            }

            override fun onLowMemory() = Unit
        }
        runCatching { app.registerComponentCallbacks(callback) }
        configCallbacks = callback
        configCallbacksApp = app
    }

    private fun releaseConfigCallbacksIfIdle() {
        if (currentView != null || peekView != null) return
        val callback = configCallbacks ?: return
        val app = configCallbacksApp
        configCallbacks = null
        configCallbacksApp = null
        if (app != null) runCatching { app.unregisterComponentCallbacks(callback) }
    }

    /**
     * 横竖屏切换：卡片按新屏宽重算宽度并保持输入态/摘要态各自的贴底距离；
     * 胶囊按吸附边 + 纵向比例还原；拖动关闭目标保持底部居中。
     */
    fun onConfigurationChanged(context: Context) {
        val app = context.applicationContext
        val wm = app.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        val metrics = app.resources.displayMetrics
        mainHandler.post {
            val view = currentView
            val params = currentParams
            if (view != null && params != null) {
                val state = session?.state
                params.width = BubbleWindowGeometry.computeCardWidth(metrics.widthPixels, metrics.density)
                params.y = if (state == BubbleState.INPUT) dp(app, 14) else dp(app, 68)
                runCatching { wm.updateViewLayout(view, params) }
            }
            val bubble = peekView
            val peekParams = peekParams
            if (bubble != null && peekParams != null) {
                val (x, y) = BubbleWindowGeometry.clampPeekPosition(
                    anchorRight = peekAnchoredRight,
                    verticalFraction = peekVerticalFraction,
                    screenW = metrics.widthPixels,
                    screenH = metrics.heightPixels,
                    windowW = peekParams.width,
                    windowH = peekParams.height,
                    edgeMargin = dp(app, 6),
                    safeTop = dp(app, 24),
                    safeBottom = dp(app, 24),
                )
                peekParams.x = x
                peekParams.y = y
                runCatching { wm.updateViewLayout(bubble, peekParams) }
            }
            // 提示层用 BOTTOM gravity，本来就是贴新底对齐；这里顺手刷新一次宽度口径。
            peekHintParams?.let { hintParams ->
                peekHintView?.let { runCatching { wm.updateViewLayout(it, hintParams) } }
            }
        }
    }

    /**
     * 移除悬浮窗。removeViewImmediate 在部分 ROM 上会抛异常；
     * 这里不吞掉结果：确认视图真的脱离窗口才算成功，失败的留着下次补删。
     */
    private fun removeWindow(app: Context, view: View): Boolean {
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

    private fun sweepStaleWindows(app: Context) {
        if (staleWindows.isEmpty()) return
        staleWindows.toList().forEach { removeWindow(app, it) }
    }

    private fun cancelPeekEntrance(): Boolean {
        val pending = peekEntranceRunnable != null
        peekEntranceRunnable?.let { mainHandler.removeCallbacks(it) }
        peekEntranceRunnable = null
        return pending
    }

    /** OverlayService 判断自己是否还被气泡占用。 */
    fun isShowing(): Boolean = currentView != null || peekView != null

    /** 当前是否只剩右侧小圈（胶囊）；完整摘要卡不算。 */
    fun isPeeking(): Boolean = isPeeking && peekView != null

    /**
     * 新事件到达时让胶囊先 pulse 一下，再弹最新摘要：
     * 用户能感知「有新增」，而不是胶囊无声被替换。
     *
     * 1.18 倍缩放几乎看不出来，这里放大到 1.35 并轻微透明 + 文案临时换成「新待记」，
     * 保证在小胶囊上看得出「刚刚来了一笔」。
     */
    fun pulsePeek(context: Context) {
        val app = context.applicationContext
        mainHandler.post {
            val view = peekView ?: return@post
            val label = view.findViewWithTag<TextView>("peek_label")
            view.animate().cancel()
            view.animate()
                .scaleX(1.35f)
                .scaleY(1.35f)
                .alpha(0.88f)
                .setDuration(180L)
                .setInterpolator(DecelerateInterpolator())
                .withEndAction {
                    if (peekView !== view) return@withEndAction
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
                    if (peekView === view) session?.let { updatePeekBadge(it) }
                }, 900L)
            }
        }
    }

    /**
     * 气泡已经在屏幕上时，后续同一笔支付的其它事件只更新“待记 N 笔”，
     * 不再 dismiss 重建成第二个气泡。
     */
    fun updatePendingCount(count: Int) {
        val current = session ?: return
        current.pendingCount = count
        mainHandler.post {
            if (session === current) {
                current.renderSummary()
                if (isPeeking) updatePeekBadge(current)
            }
        }
    }

    /**
     * 任何地方（收件箱 / 悬浮窗 / 通知）把这笔记下或不计，都要立刻收掉胶囊；
     * 这也是「一分钟内只有记下或不计能结束小球」的另一半。
     */
    private fun ensureInboxWatcher(app: Context) {
        if (inboxWatcherJob?.isActive == true) return
        inboxWatcherJob = scope.launch {
            CaptureInboxEvents.changes.collect {
                val s = session ?: return@collect
                val repo = CaptureApp.from(s.app).repository
                val latest = withContext(Dispatchers.IO) {
                    repo.findById(s.capture.id)
                } ?: return@collect
                if (latest.status != CaptureStatus.PENDING) {
                    dismissImmediate(s.app, notifyDismissed = true)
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
        mainHandler.post {
            showBubbleOnMain(app, capture, pendingCount)
        }
    }

    /**
     * 连续多笔付款不串号：当前是摘要态或已收起胶囊（且没有 AI 在跑）时，
     * 直接换成最新一笔并刷新金额 / 商户 / 渠道徽标 / 笔数，而不是永远停在第一笔。
     */
    private fun tryMergeNewCapture(app: Context, capture: PaymentCapture, pendingCount: Int): Boolean {
        val s = session ?: return false
        if (s.busy) {
            // AI 正在跑：绝不能 dismiss 重建把后台任务杀掉，只把笔数刷新一下。
            s.pendingCount = pendingCount.coerceAtLeast(s.pendingCount)
            s.renderSummary()
            if (isPeeking) updatePeekBadge(s)
            return true
        }
        val mergeable = if (isPeeking) true else s.state == BubbleState.SUMMARY
        if (!mergeable) return false
        if (s.capture.id == capture.id && s.pendingCount == pendingCount) return false
        s.capture = capture
        s.pendingCount = pendingCount.coerceAtLeast(1)
        s.inputStatusOverride = null
        s.refundSource = null
        s.backgroundStatus = PeekBgStatus.IDLE
        s.onCaptureReplaced?.invoke(capture)
        s.renderSummary()
        if (isPeeking) {
            // 胶囊态收到新一笔：回到摘要语义，点开就是最新这笔。
            s.state = BubbleState.SUMMARY
            s.applyVisibility()
            // 已收起时不要把「2 秒自动收起」定时器挂上，否则点开瞬间又被缩回。
            cancelAutoDismiss()
            updatePeekBadge(s)
            pulsePeek(app)
        }
        ensureInboxWatcher(app)
        return true
    }

    private fun showBubbleOnMain(app: Context, capture: PaymentCapture, pendingCount: Int) {
        if (tryMergeNewCapture(app, capture, pendingCount)) return
        dismissImmediate(app, notifyDismissed = false)
        sweepStaleWindows(app)
        ensureInboxWatcher(app)
        val wm = app.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        ensureConfigCallbacks(app)

        val density = app.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density + 0.5f).toInt()

        // 任何一次触摸都取消「2 秒自动收起」，否则用户手指刚落到按钮上，卡片就自己缩了。
        val root = object : LinearLayout(app) {
            override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
                if (ev.actionMasked == MotionEvent.ACTION_DOWN) cancelAutoDismiss()
                return super.dispatchTouchEvent(ev)
            }
        }.apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(12))
            background = GradientDrawable().apply {
                setColor(Color.parseColor(BubbleStyle.CARD_BG))
                cornerRadius = dp(20).toFloat()
                setStroke(dp(1), Color.parseColor(BubbleStyle.CARD_STROKE))
            }
            elevation = dp(10).toFloat()
        }

        // 第 1 行：渠道徽标 + 大号金额 + 待记笔数胶囊 + 关闭
        val topRow = LinearLayout(app).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val isRefund = capture.subType == LocalBillType.SUBTYPE_REFUND || capture.needsRefundLink
        val isIncome = capture.billType == LocalBillType.TYPE_INCOME
        val typeSuffix = when {
            isRefund -> "·退款"
            isIncome -> "·收入"
            capture.billType == LocalBillType.TYPE_TRANSFER -> "·转账"
            else -> ""
        }
        fun badgeColorOf(source: String?): String = when (source) {
            CaptureSource.WECHAT -> BubbleStyle.WECHAT
            CaptureSource.ALIPAY -> BubbleStyle.ALIPAY
            else -> BubbleStyle.NEUTRAL_BADGE
        }
        val badge = TextView(app).apply {
            text = CaptureSources.displayName(capture.source) + typeSuffix
            textSize = 10.5f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor(BubbleStyle.CARD_TEXT_PRIMARY))
            setPadding(dp(7), dp(3), dp(7), dp(3))
            background = GradientDrawable().apply {
                setColor(Color.parseColor(badgeColorOf(capture.source)))
                cornerRadius = dp(6).toFloat()
            }
        }
        topRow.addView(badge)

        // 金额：18sp 粗体、等宽数字，绝不再和后面的元素抢同一行基线。
        val tvAmount = TextView(app).apply {
            textSize = 18f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor(BubbleStyle.CARD_TEXT_PRIMARY))
            maxLines = 1
            isSingleLine = true
            ellipsize = android.text.TextUtils.TruncateAt.END
            fontFeatureSettings = "tnum"
            setPadding(dp(10), 0, dp(8), 0)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        topRow.addView(tvAmount)

        val tvCount = TextView(app).apply {
            text = "待记 ${pendingCount.coerceAtLeast(1)} 笔"
            textSize = 10.5f
            setTextColor(Color.parseColor(BubbleStyle.CARD_TEXT_SECONDARY))
            background = GradientDrawable().apply {
                setColor(Color.parseColor(BubbleStyle.COUNT_PILL_BG))
                cornerRadius = dp(999).toFloat()
            }
            setPadding(dp(8), dp(3), dp(8), dp(3))
        }
        topRow.addView(tvCount)

        val btnClose = FrameLayout(app).apply {
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(36)).apply { marginStart = dp(2) }
            isClickable = true
            contentDescription = "关闭待记气泡"
            addView(
                ImageView(app).apply {
                    setImageDrawable(
                        androidx.core.content.ContextCompat.getDrawable(app, R.drawable.ic_close)
                            ?.mutate()?.apply {
                                setTint(Color.parseColor(BubbleStyle.CARD_TEXT_SECONDARY))
                            },
                    )
                    scaleType = ImageView.ScaleType.FIT_CENTER
                },
                FrameLayout.LayoutParams(dp(14), dp(14), Gravity.CENTER),
            )
        }
        topRow.addView(btnClose)

        // 第 2 行：商户 · 支付方式（超长单行省略）
        val tvSub = TextView(app).apply {
            textSize = 12.5f
            setTextColor(Color.parseColor(BubbleStyle.CARD_TEXT_SECONDARY))
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(dp(1), dp(6), dp(1), 0)
        }

        // 顶部小把手：32dp 高触摸区，内部 36×4 视觉条，横屏竖屏都拉得动。
        val grabber = FrameLayout(app)
        grabber.addView(
            View(app).apply {
                background = GradientDrawable().apply {
                    setColor(Color.parseColor(BubbleStyle.GRABBER))
                    cornerRadius = dp(2).toFloat()
                }
            },
            FrameLayout.LayoutParams(dp(36), dp(4), Gravity.CENTER),
        )
        root.addView(
            grabber,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(32)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(2)
            },
        )
        root.addView(topRow)
        root.addView(tvSub)

        val tvStatus = TextView(app).apply {
            textSize = 13f
            setTextColor(Color.parseColor(BubbleStyle.CARD_TEXT_SECONDARY))
            setPadding(dp(2), dp(8), dp(2), 0)
            maxLines = 4
            visibility = View.GONE
        }
        root.addView(tvStatus)

        // 账本 chip：默认跟 App 当前选中；还款优先默认账本。点开可改，改完写回这条待记。
        var currentBook = com.taostudio.tapaccounting.BookAccountManager
            .resolveImportBook(
                app,
                capture.bookName,
                preferDefaultBook = CaptureTypeRules.isRepayment(capture.billType, capture.subType),
            )
        val bookRow = LinearLayout(app).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        lateinit var chipBook: TextView
        fun styleBookChip(book: String) {
            chipBook.text = "账本 · $book"
            chipBook.setTextColor(Color.parseColor(BubbleStyle.CHIP_TEXT))
            chipBook.background = GradientDrawable().apply {
                setColor(Color.parseColor(BubbleStyle.CHIP_BG))
                cornerRadius = dp(10).toFloat()
                setStroke(dp(1), Color.parseColor(BubbleStyle.CHIP_STROKE))
            }
        }
        chipBook = TextView(app).apply {
            textSize = 12f
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(6), dp(12), dp(6))
        }
        styleBookChip(currentBook)
        bookRow.addView(chipBook)
        root.addView(bookRow)

        val noteRow = LinearLayout(app).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(0, dp(10), 0, 0)
        }
        val etNote = EditText(app).apply {
            hint = "补一句备注，方便以后查找"
            setHintTextColor(Color.parseColor(BubbleStyle.INPUT_HINT))
            setTextColor(Color.parseColor(BubbleStyle.CARD_TEXT_PRIMARY))
            textSize = 14f
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = EditorInfo.IME_ACTION_DONE
            setPadding(dp(12), dp(9), dp(12), dp(9))
            background = GradientDrawable().apply {
                setColor(Color.parseColor(BubbleStyle.INPUT_BG))
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), Color.parseColor(BubbleStyle.INPUT_STROKE))
            }
        }
        etNote.setText(capture.note.orEmpty())
        etNote.setOnClickListener {
            val imm = app.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.showSoftInput(etNote, InputMethodManager.SHOW_IMPLICIT)
        }
        noteRow.addView(etNote)

        // 拆分/选图放在同一行：拆分为单选按钮式开关，图片只在拆分开启后出现，
        // 两者高度一致，窗口不会因为文案变化而抖。
        val splitRow = LinearLayout(app).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        val chipSplit = TextView(app).apply {
            textSize = 12f
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(6), dp(12), dp(6))
        }
        val chipImage = TextView(app).apply {
            text = "选图"
            textSize = 12f
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor(BubbleStyle.CHIP_TEXT))
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = GradientDrawable().apply {
                setColor(Color.parseColor(BubbleStyle.CHIP_BG))
                cornerRadius = dp(10).toFloat()
                setStroke(dp(1), Color.parseColor(BubbleStyle.CHIP_STROKE))
            }
            visibility = View.GONE
        }
        // 用矢量图标替代 📷 emoji；图标跟随文字色。
        applyChipIcon(app, chipImage, R.drawable.ic_image, BubbleStyle.CHIP_TEXT)
        splitRow.addView(chipSplit)
        // 仅退款显示「关联退款」；普通收入也有拆分和选图，和支出保持一致。
        val chipRefund = TextView(app).apply {
            text = "关联退款"
            textSize = 12f
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor(BubbleStyle.CHIP_WARN_TEXT))
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = GradientDrawable().apply {
                setColor(Color.parseColor(BubbleStyle.CHIP_WARN_BG))
                cornerRadius = dp(10).toFloat()
                setStroke(dp(1), Color.parseColor(BubbleStyle.CHIP_WARN_STROKE))
            }
            visibility = View.GONE
        }
        splitRow.addView(
            chipRefund,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        splitRow.addView(
            chipImage,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = dp(6) },
        )
        noteRow.addView(splitRow)
        root.addView(noteRow)

        fun actionRow(): LinearLayout = LinearLayout(app).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(0, dp(10), 0, 0)
        }

        fun actionButton(
            text: String,
            textColor: String,
            bgColor: String,
            strokeColor: String? = null,
        ): TextView = TextView(app).apply {
            this.text = text
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor(textColor))
            setPadding(dp(10), dp(11), dp(10), dp(11))
            minHeight = dp(40)
            background = GradientDrawable().apply {
                setColor(Color.parseColor(bgColor))
                cornerRadius = dp(12).toFloat()
                strokeColor?.let { setStroke(dp(1), Color.parseColor(it)) }
            }
        }

        val primaryBg = BubbleStyle.PRIMARY_BTN_BG
        val primaryText = BubbleStyle.PRIMARY_BTN_TEXT
        val secondaryBg = BubbleStyle.SECONDARY_BTN_BG
        val secondaryText = BubbleStyle.CARD_TEXT_PRIMARY
        val secondaryStroke = BubbleStyle.SECONDARY_BTN_STROKE
        val weakBg = BubbleStyle.WEAK_BTN_BG
        val weakText = BubbleStyle.WEAK_BTN_TEXT

        val summaryActions = actionRow()
        // 转账/还款不需要分类：气泡只给「直接计入 / 不计」，不引导补备注、智能归类或拆分。
        val summaryTransfer = BubbleRecordPolicy.isTransfer(capture)
        val summaryRefund = BubbleRecordPolicy.isRefund(capture)
        val btnDirect = actionButton("直接计入", primaryText, primaryBg)
        val btnRefundList = actionButton("退款清单", primaryText, primaryBg)
        val btnSmartIncome = actionButton("智能记账", primaryText, primaryBg)
        val btnAdjust = actionButton("详细修改", secondaryText, secondaryBg, secondaryStroke)
        val btnIgnore = actionButton("跳过", weakText, weakBg)
        val btnRefundAsIncome = actionButton("按普通收入记", secondaryText, secondaryBg, secondaryStroke)
        if (summaryTransfer) {
            summaryActions.addView(
                btnDirect,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.25f).apply { marginEnd = dp(6) },
            )
            summaryActions.addView(
                btnIgnore,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.7f),
            )
        } else if (summaryRefund) {
            // 退款：退款清单（悬浮窗退款模式）/ 智能记账（普通收入态，可再切退款）/ 不计
            summaryActions.addView(
                btnRefundList,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.15f).apply { marginEnd = dp(6) },
            )
            summaryActions.addView(
                btnSmartIncome,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.15f).apply { marginEnd = dp(6) },
            )
            summaryActions.addView(
                btnIgnore,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.7f),
            )
        } else {
            summaryActions.addView(
                btnSmartIncome,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.25f).apply { marginEnd = dp(6) },
            )
            summaryActions.addView(
                btnAdjust,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.8f).apply { marginEnd = dp(6) },
            )
            summaryActions.addView(
                btnIgnore,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.7f),
            )
        }
        root.addView(summaryActions)

        val inputActions = actionRow()
        val btnSaveOnly = actionButton("保存备注", secondaryText, secondaryBg, secondaryStroke)
        val btnRecordInput = actionButton("记这笔", primaryText, primaryBg)
        inputActions.addView(
            btnSaveOnly,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) },
        )
        inputActions.addView(
            btnRecordInput,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.2f),
        )
        root.addView(inputActions)

        val resultActions = actionRow()
        val btnRecordResult = actionButton("记这笔", primaryText, primaryBg)
        val btnAdjustResult = actionButton("修改", secondaryText, secondaryBg, secondaryStroke)
        resultActions.addView(
            btnRecordResult,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.2f).apply { marginEnd = dp(8) },
        )
        resultActions.addView(
            btnAdjustResult,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        root.addView(resultActions)

        // 归类中态：明确给出「收起到角落（AI 后台继续）」与「取消（保留备注）」两条退路。
        val classifyingActions = actionRow()
        val btnCollapseWhileBusy = actionButton("收起到角落", secondaryText, secondaryBg, secondaryStroke)
        val btnCancelClassify = actionButton("取消", weakText, weakBg)
        classifyingActions.addView(
            btnCollapseWhileBusy,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) },
        )
        classifyingActions.addView(
            btnCancelClassify,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.7f),
        )
        root.addView(classifyingActions)

        val s = BubbleSession(
            app = app,
            root = root,
            amountText = tvAmount,
            subText = tvSub,
            countText = tvCount,
            sourceBadge = badge,
            statusText = tvStatus,
            noteRow = noteRow,
            noteInput = etNote,
            splitEnabled = capture.splitRequested,
            summaryActions = summaryActions,
            inputActions = inputActions,
            resultActions = resultActions,
            classifyingActions = classifyingActions,
            bookRow = bookRow,
            inputRecordButton = btnRecordInput,
            resultRecordButton = btnRecordResult,
            resultAdjustButton = btnAdjustResult,
            capture = capture,
            pendingCount = pendingCount,
        )

        fun isActive(): Boolean = session === s

        fun setStatus(text: String, color: String = BubbleStyle.CARD_TEXT_PRIMARY) {
            tvStatus.text = text
            tvStatus.setTextColor(Color.parseColor(color))
            tvStatus.visibility = View.VISIBLE
        }

        fun toast(message: String) {
            Toast.makeText(app, message, Toast.LENGTH_SHORT).show()
        }

        chipBook.setOnClickListener {
            val books = runCatching {
                com.taostudio.tapaccounting.BookAccountManager.getBookAccounts(app)
            }.getOrDefault(emptyList())
                .filter { it != com.taostudio.tapaccounting.BookAccountManager.ALL_BOOK }
            OverlayDialogs.showBookPickerDialog(
                ctx = app,
                books = (books + currentBook).distinct(),
                currentBook = currentBook,
            ) { chosen ->
                currentBook = com.taostudio.tapaccounting.BookAccountManager
                    .resolveImportBook(app, chosen)
                s.capture = s.capture.copy(bookName = currentBook)
                styleBookChip(currentBook)
                scope.launch {
                    withContext(Dispatchers.IO) {
                        runCatching {
                            CaptureApp.from(app).repository
                                .updateBookName(s.capture.id, currentBook)
                        }
                    }
                    CaptureNotifier.refreshAllAsync(app)
                }
                toast("账本已切换：$currentBook")
            }
        }

        fun styleSplitChip(active: Boolean) {
            chipSplit.text = if (active) "✓ 拆分" else "拆分"
            chipSplit.setTextColor(Color.parseColor(if (active) BubbleStyle.PRIMARY_BTN_TEXT else BubbleStyle.CHIP_TEXT))
            chipSplit.background = GradientDrawable().apply {
                if (active) {
                    setColor(Color.parseColor(BubbleStyle.PRIMARY_BTN_BG))
                } else {
                    setColor(Color.parseColor(BubbleStyle.CHIP_BG))
                    setStroke(dp(1), Color.parseColor(BubbleStyle.CHIP_STROKE))
                }
                cornerRadius = dp(10).toFloat()
            }
            // 图片入口只在拆分开启后出现；和拆分按钮同一行，窗口高度不变。
            chipImage.visibility = if (active) View.VISIBLE else View.GONE
        }

        chipSplit.setOnClickListener {
            s.splitEnabled = !s.splitEnabled
            s.capture = s.capture.copy(splitRequested = s.splitEnabled)
            styleSplitChip(s.splitEnabled)
            scope.launch {
                withContext(Dispatchers.IO) {
                    runCatching {
                        CaptureApp.from(app).repository
                            .updateSplitRequested(s.capture.id, s.splitEnabled)
                    }
                }
            }
        }
        styleSplitChip(s.splitEnabled)

        /**
         * 退款显示「关联退款」并隐藏拆分；普通收入/支出都显示「拆分」，
         * 拆分开启后再出现「选图」。与悬浮窗口径一致：只有退款不能拆。
         */
        fun refreshLinkSplitRow() {
            val linked = s.capture.refundSourceBillId != null
            styleSplitChip(s.splitEnabled)
            val chips = splitRowVisibility(
                isRefund = BubbleRecordPolicy.isRefund(s.capture),
                splitEnabled = s.splitEnabled,
            )
            chipRefund.text = if (linked) "更换关联" else "关联退款"
            chipRefund.visibility = if (chips.showRefundLink) View.VISIBLE else View.GONE
            chipSplit.visibility = if (chips.showSplit) View.VISIBLE else View.GONE
            chipImage.visibility = if (chips.showImage) View.VISIBLE else View.GONE
        }

        refreshLinkSplitRow()

        s.onCaptureReplaced = { newCapture ->
            currentBook = com.taostudio.tapaccounting.BookAccountManager.resolveImportBook(
                app,
                newCapture.bookName,
                preferDefaultBook = CaptureTypeRules.isRepayment(newCapture.billType, newCapture.subType),
            )
            styleBookChip(currentBook)
            val newIsRefund = newCapture.subType == LocalBillType.SUBTYPE_REFUND || newCapture.needsRefundLink
            val newIsIncome = newCapture.billType == LocalBillType.TYPE_INCOME
            badge.text = CaptureSources.displayName(newCapture.source) + when {
                newIsRefund -> "·退款"
                newIsIncome -> "·收入"
                newCapture.billType == LocalBillType.TYPE_TRANSFER -> "·转账"
                else -> ""
            }
            (badge.background as? GradientDrawable)?.setColor(Color.parseColor(badgeColorOf(newCapture.source)))
            s.splitEnabled = newCapture.splitRequested
            refreshLinkSplitRow()
        }

        var imageSplitHandler: ((List<Uri>) -> Unit)? = null
        chipImage.setOnClickListener {
            if (!s.splitEnabled) return@setOnClickListener
            val amountCents = s.capture.amountCents ?: 0L
            val billType = s.capture.billType ?: LocalBillType.TYPE_EXPENSE
            if (amountCents <= 0L) {
                toast("金额缺失，无法拆单")
                return@setOnClickListener
            }
            if (billType != LocalBillType.TYPE_EXPENSE && billType != LocalBillType.TYPE_INCOME) {
                toast("图片拆单只支持普通支出/收入")
                return@setOnClickListener
            }
            suspendForPicker(app)
            ImagePickerActivity.launch(
                context = app,
                maxItems = 5,
                onPicked = { uris ->
                    resumeFromPicker(app)
                    imageSplitHandler?.invoke(uris)
                },
                onCancelled = {
                    resumeFromPicker(app)
                    toast("已取消选图，待记仍保留")
                },
            )
        }

        fun applyState(state: BubbleState) {
            val previous = s.state
            s.state = state
            s.noteRow.visibility = if (state == BubbleState.INPUT) View.VISIBLE else View.GONE
            s.inputActions.visibility = if (state == BubbleState.INPUT) View.VISIBLE else View.GONE
            s.summaryActions.visibility = if (state == BubbleState.SUMMARY) View.VISIBLE else View.GONE
            s.resultActions.visibility = if (state == BubbleState.RESULT) View.VISIBLE else View.GONE
            s.classifyingActions.visibility = if (state == BubbleState.CLASSIFYING) View.VISIBLE else View.GONE
            s.statusText.visibility = if (state == BubbleState.SUMMARY) View.GONE else View.VISIBLE
            // 只在最终确认页显示账本，不在汇总/输入/归类过程中常驻。
            bookRow.visibility = if (state == BubbleState.RESULT) View.VISIBLE else View.GONE
            s.inputRecordButton.isEnabled = !s.busy
            s.resultRecordButton.isEnabled = !s.busy
            s.resultAdjustButton.isEnabled = !s.busy

            if (state != BubbleState.INPUT && previous == BubbleState.INPUT) {
                hideInput(app, etNote)
                // 退出输入态恢复正常贴底距离，软键盘收起后卡片回到底部。
                currentParams?.let { params ->
                    params.y = dp(app, 68)
                    currentView?.let { view -> runCatching { wm.updateViewLayout(view, params) } }
                }
            }
            when (state) {
                BubbleState.SUMMARY -> {
                    // 2 秒无操作自动缩成胶囊；用户也可以手动下滑或点窗口外提前收。
                    scheduleAutoPeek(app, 2_000L)
                }

                BubbleState.INPUT -> {
                    cancelAutoDismiss()
                    val override = s.inputStatusOverride
                    setStatus(
                        override ?: "补一句备注，自动归类",
                        if (override != null) BubbleStyle.CARD_TEXT_WARN else BubbleStyle.CARD_TEXT_SECONDARY,
                    )
                    if (previous != BubbleState.INPUT) enableWindowFocus(app)
                    refreshLinkSplitRow()
                }

                BubbleState.CLASSIFYING -> {
                    cancelAutoDismiss()
                    setStatus("正在智能归类…\n可以收起到角落，AI 会继续在后台跑", BubbleStyle.CARD_TEXT_SECONDARY)
                    s.backgroundStatus = PeekBgStatus.WORKING
                    if (isPeeking) updatePeekBadge(s)
                }

                BubbleState.SPLIT -> {
                    cancelAutoDismiss()
                }

                BubbleState.RESULT -> {
                    cancelAutoDismiss()
                    s.backgroundStatus = PeekBgStatus.READY
                    if (isPeeking) {
                        extendPeekDeadline()
                        updatePeekBadge(s)
                        pulsePeek(app)
                    }
                }

                BubbleState.RECORDED -> {
                    cancelAutoDismiss()
                    scheduleAutoDismiss(app, 2_500L)
                }
            }
        }

        // 收起手势：只认「拖够距离」或「向下甩」。
        // 原来的 40dp 死阈值太容易误触，手指抖一下卡片就没了。
        var grabberDownY = 0f
        var grabberBaseCenterY = 0
        var grabberActive = false
        var grabberArmed = false
        var grabberVelocity: VelocityTracker? = null
        val touchSlop = ViewConfiguration.get(app).scaledTouchSlop.toFloat()

        // 卡片高度不同，阈值跟着高度走：夹在 48~72dp 之间。
        fun collapseThreshold(): Float {
            val h = root.height.coerceAtLeast(dp(160))
            return (h * 0.26f).coerceIn(dp(48).toFloat(), dp(72).toFloat())
        }

        grabber.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    grabberDownY = event.rawY
                    val loc = IntArray(2)
                    root.getLocationOnScreen(loc)
                    grabberBaseCenterY = loc[1] - root.translationY.toInt() + root.height / 2
                    grabberActive = false
                    grabberArmed = false
                    // 手势级 tracker：用一次就回收，绝不跨「收起 → 重新拉起」复用。
                    grabberVelocity?.recycle()
                    grabberVelocity = VelocityTracker.obtain().also { it.addMovement(event) }
                    root.animate().cancel()
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    grabberVelocity?.addMovement(event)
                    val rawDy = event.rawY - grabberDownY
                    if (rawDy < 0f) {
                        // 把手只负责「收起」，往上拉只给 20% 阻尼，回弹时更有边界感。
                        root.translationY = rawDy * 0.2f
                        root.alpha = 1f
                        root.scaleX = 1f
                        root.scaleY = 1f
                        grabberArmed = false
                        return@setOnTouchListener true
                    }
                    if (!grabberActive && rawDy > touchSlop) {
                        grabberActive = true
                        root.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                    }
                    val threshold = collapseThreshold()
                    // 过了阈值再拉只剩 35% 位移，像拉皮筋：拉不动了，但还跟着手。
                    val overshoot = (rawDy - threshold).coerceAtLeast(0f)
                    val shown = rawDy - overshoot * 0.65f
                    root.translationY = shown
                    val squish = (shown / root.height.coerceAtLeast(dp(160)))
                        .coerceIn(0f, 1f)
                    root.alpha = 1f - squish * 0.45f
                    root.scaleX = 1f - squish * 0.04f
                    root.scaleY = 1f - squish * 0.04f
                    val armed = rawDy >= threshold
                    if (armed != grabberArmed) {
                        grabberArmed = armed
                        root.performHapticFeedback(
                            if (armed) HapticFeedbackConstants.LONG_PRESS
                            else HapticFeedbackConstants.CONTEXT_CLICK,
                        )
                    }
                    true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val tracker = grabberVelocity
                    grabberVelocity = null
                    tracker?.addMovement(event)
                    tracker?.computeCurrentVelocity(1000)
                    val vy = tracker?.yVelocity ?: 0f
                    tracker?.recycle()
                    val travel = event.rawY - grabberDownY
                    // 快甩也要先过 slop，否则一次点击就会被当成收起。
                    val flung = vy > dp(1100) && travel > touchSlop * 2
                    // busy 只阻止重复提交，不再封锁收起：归类中也能收起到角落。
                    val canCollapse = BubbleStatePolicy.canCollapse(s.state, s.busy)
                    if (canCollapse && grabberActive && (grabberArmed || flung)) {
                        enterPeek(app, grabberBaseCenterY)
                    } else {
                        root.animate().translationY(0f).alpha(1f)
                            .scaleX(1f).scaleY(1f)
                            .setDuration(180L)
                            .setInterpolator(DecelerateInterpolator())
                            .start()
                    }
                    true
                }

                else -> false
            }
        }

        suspend fun persistNote(noteText: String?): PaymentCapture? {
            val repository = CaptureApp.from(app).repository
            return withContext(Dispatchers.IO) {
                val existing = repository.findById(s.capture.id) ?: return@withContext null
                val normalized = noteText?.trim().orEmpty()
                if (normalized == existing.note?.trim().orEmpty()) {
                    existing
                } else {
                    repository.updateNoteAndReclassify(app, existing.id, normalized)
                }
            }
        }

        fun showSummary() {
            s.renderSummary()
            applyState(BubbleState.SUMMARY)
        }

        suspend fun fineTune(noteText: String?, reason: String?) {
            if (!isActive()) return
            val repository = CaptureApp.from(app).repository
            val latest = persistNote(noteText) ?: s.capture
            s.capture = latest
            CaptureNotifier.refreshAll(app)
            val accepted = runCatching {
                CaptureBridgeClient(app).openQuickRecord(
                    buildPrefill(latest, app),
                    latest.id,
                    UUID.randomUUID().toString(),
                )
            }.getOrDefault(false)
            if (accepted) {
                toast("已交给悬浮窗${reason?.let { "（$it）" } ?: ""}")
                dismissImmediate(app)
            } else {
                toast("${reason ?: "无法直接入账"}；敲敲记账悬浮窗不可用，已保留待记")
                if (isActive()) showSummary()
            }
        }

        /** 退款分支的智能记账：去掉退款标记，按普通收入态打开悬浮窗。 */
        suspend fun fineTuneAsNormalIncome(noteText: String?) {
            if (!isActive()) return
            val latest = persistNote(noteText) ?: s.capture
            s.capture = latest
            CaptureNotifier.refreshAll(app)
            val prefill = buildPrefill(latest, app).apply {
                put("type", LocalBillType.TYPE_INCOME)
                put("subType", LocalBillType.SUBTYPE_NORMAL)
                remove("refund_mode")
                remove("refund_source_bill_id")
                remove("relatedBillId")
            }
            val accepted = runCatching {
                CaptureBridgeClient(app).openQuickRecord(
                    prefill,
                    latest.id,
                    UUID.randomUUID().toString(),
                )
            }.getOrDefault(false)
            if (accepted) {
                toast("已交给悬浮窗")
                dismissImmediate(app)
            } else {
                toast("敲敲记账悬浮窗不可用，已保留待记")
                if (isActive()) showSummary()
            }
        }

        suspend fun importGroupAndToast(
            capture: PaymentCapture,
            items: List<CaptureBridgeClient.SplitItem>,
            totalCents: Long,
        ) {
            val result = CaptureBridgeClient(app).importBillGroup(
                capture = capture,
                items = items,
                requestId = UUID.randomUUID().toString(),
            )
            if (result == null) {
                toast("暂时无法写入账单，拆分结果已保留在待记")
                return
            }
            if (result.ok || result.duplicate) {
                withContext(Dispatchers.IO) {
                    CaptureApp.from(app).repository
                        .updateStatus(capture.id, CaptureStatus.RECORDED)
                }
                if (!result.duplicate) {
                    val billType = capture.billType ?: LocalBillType.TYPE_EXPENSE
                    com.taostudio.tapaccounting.logic.RuleAskCoordinator.showIfNeeded(
                        app,
                        items.map {
                            RuleLearningManager.RuleLearnEntry(
                                note = it.name,
                                categoryName = it.categoryName.orEmpty(),
                                billType = billType,
                            )
                        },
                    )
                }
                CaptureNotifier.refreshAll(app)
                toast(
                    if (result.duplicate) {
                        "这笔已入账，未重复建单"
                    } else {
                        "已拆成 ${items.size} 笔；账单页显示明细，资产详情按 " +
                            "¥" + String.format(Locale.CHINA, "%.2f", totalCents / 100.0) +
                            " 合并显示"
                    }
                )
            } else {
                toast("拆分入账失败：${humanizeSplitError(result.error, result.message)}")
            }
        }

        fun showSplitConfirm(base: PaymentCapture, preview: CaptureBridgeClient.SplitPreviewResult) {
            if (!isActive()) return
            cancelAutoDismiss()
            s.state = BubbleState.SPLIT
            s.root.removeAllViews()
            s.root.setPadding(0, 0, 0, 0)
            s.root.background = null
            s.root.addView(
                SplitConfirmSheet.buildOverlayContent(
                    context = app,
                    capture = base,
                    preview = preview,
                    onCancel = { dismissImmediate(app) },
                    onEdit = {
                        dismissImmediate(app)
                        toast("已保留待记，可在待记列表改备注后重试")
                    },
                    onConfirm = { items ->
                        val total = base.amountCents ?: 0L
                        dismissImmediate(app)
                        scope.launch { importGroupAndToast(base, items, total) }
                    },
                )
            )
        }

        /**
         * 勾选拆分时：调用 App 只拆条目/金额，再弹确认页；不勾选不会走这里。
         * 取消确认页只关闭气泡，待记保持 PENDING。
         */
        suspend fun previewSplitThenConfirm(base: PaymentCapture) {
            val amountCents = base.amountCents ?: 0L
            val billType = base.billType ?: LocalBillType.TYPE_EXPENSE
            if (amountCents <= 0L) {
                fineTune(base.note, BubbleRecordPolicy.Block.AMOUNT_MISSING.message)
                return
            }
            if (isActive()) setStatus("正在按备注拆分，最多 45 秒…", BubbleStyle.CARD_TEXT_SECONDARY)
            val preview = CaptureBridgeClient(app).previewSplit(
                captureId = base.id,
                note = base.note,
                totalCents = amountCents,
                billType = billType,
            )
            if (!preview.ok) {
                if (isActive()) {
                    setStatus(
                        "拆分未完成：${humanizeSplitError(preview.error, preview.message)}",
                        BubbleStyle.DANGER,
                    )
                    s.backgroundStatus = PeekBgStatus.ERROR
                    applyState(BubbleState.INPUT)
                }
                return
            }
            showSplitConfirm(base, preview)
        }

        /** 图片拆单：把当前待记按小票识别成多条明细，再走同一个确认页。 */
        suspend fun previewImageSplitThenConfirm(base: PaymentCapture, imageUris: List<Uri>) {
            val amountCents = base.amountCents ?: 0L
            val billType = base.billType ?: LocalBillType.TYPE_EXPENSE
            if (amountCents <= 0L) {
                fineTune(base.note, BubbleRecordPolicy.Block.AMOUNT_MISSING.message)
                return
            }
            if (billType != LocalBillType.TYPE_EXPENSE && billType != LocalBillType.TYPE_INCOME) {
                toast("图片拆单只支持普通支出/收入")
                return
            }
            if (isActive()) setStatus("正在识别图片并拆分…", BubbleStyle.CARD_TEXT_SECONDARY)
            val preview = withTimeoutOrNull(IMAGE_SPLIT_TIMEOUT_MS) {
                CaptureBridgeClient(app).previewImageSplitMulti(
                    captureId = base.id,
                    totalCents = amountCents,
                    billType = billType,
                    imageUris = imageUris,
                )
            }
            if (preview == null) {
                if (isActive()) {
                    setStatus(
                        "图片拆单超时，备注已保留，可重试或先「保存备注」",
                        BubbleStyle.CARD_TEXT_WARN,
                    )
                    s.backgroundStatus = PeekBgStatus.ERROR
                    applyState(BubbleState.INPUT)
                }
                return
            }
            if (!preview.ok) {
                if (isActive()) {
                    setStatus(
                        "拆分未完成：${humanizeSplitError(preview.error, preview.message)}",
                        BubbleStyle.DANGER,
                    )
                    s.backgroundStatus = PeekBgStatus.ERROR
                    applyState(BubbleState.INPUT)
                }
                return
            }
            showSplitConfirm(base, preview)
        }

        suspend fun classifyThenResult() {
            val noteText = etNote.text?.toString()?.trim().orEmpty()
            val repository = CaptureApp.from(app).repository
            val bridge = CaptureBridgeClient(app)

            val ping = bridge.pingDetail()
            if (!ping.ok) {
                fineTune(noteText, BubbleRecordPolicy.Block.BRIDGE_UNAVAILABLE.message)
                return
            }

            val base = persistNote(noteText) ?: s.capture
            s.capture = base
            val earlyBlock = BubbleRecordPolicy.preClassificationBlock(base, bridgeAvailable = true)
            if (earlyBlock != null) {
                if (earlyBlock == BubbleRecordPolicy.Block.UNSAFE_BILL_TYPE) {
                    chipRefund.performClick()
                } else {
                    fineTune(noteText, earlyBlock.message)
                }
                return
            }

            if (s.splitEnabled) {
                previewSplitThenConfirm(base)
                return
            }

            // 已关联退款：分类继承原账单，不跑归类，直接进确认。
            val linkedRefundSourceId = if (BubbleRecordPolicy.isRefund(base)) base.refundSourceBillId else null
            var category = base.categoryName?.takeIf { it.isNotBlank() }
            var categoryFromSource = false
            if (category == null && linkedRefundSourceId != null) {
                val source = s.refundSource?.takeIf { it.id == linkedRefundSourceId }
                    ?: withContext(Dispatchers.IO) {
                        AppDatabase.getDatabase(app).billDao().getBillById(linkedRefundSourceId)
                    }?.also { s.refundSource = it }
                category = source?.categoryName?.takeIf { it.isNotBlank() }
                categoryFromSource = category != null
            }
            if (category == null && !base.note.isNullOrBlank()) {
                val classified = withContext(Dispatchers.IO) {
                    CaptureNoteClassifier.classifyAndApply(
                        context = app,
                        client = bridge,
                        repository = repository,
                        captureId = base.id,
                    )
                }
                category = classified?.categoryName?.takeIf { it.isNotBlank() }
                s.capture = classified ?: base
            }
            if (category.isNullOrBlank()) {
                // AI 超时/没给出结果时不要把用户直接甩进悬浮窗：
                // 备注还留在输入框里，点「记这笔」即可重试，或先「保存备注」。
                if (isActive()) {
                    s.inputStatusOverride =
                        "AI 归类超时或没给出结果，点「记这笔」重试；也可以先「保存备注」"
                    s.backgroundStatus = PeekBgStatus.ERROR
                    applyState(BubbleState.INPUT)
                }
                return
            }

            s.capture = withContext(Dispatchers.IO) { repository.findById(base.id) } ?: s.capture
            if (isActive()) {
                s.inputStatusOverride = null
                setStatus(if (categoryFromSource) "原账单分类：$category" else "归类：$category")
                applyState(BubbleState.RESULT)
            }
        }

        suspend fun importFromResult(dismissImmediatelyOnSuccess: Boolean = false) {
            val repository = CaptureApp.from(app).repository
            val latest = withContext(Dispatchers.IO) { repository.findById(s.capture.id) } ?: s.capture
            s.capture = latest

            val bridge = CaptureBridgeClient(app)
            val bridgeOk = bridge.pingDetail().ok
            val block = BubbleRecordPolicy.importBlock(latest, bridgeAvailable = bridgeOk)
            if (block != null) {
                if (block == BubbleRecordPolicy.Block.UNSAFE_BILL_TYPE) {
                    chipRefund.performClick()
                } else {
                    fineTune(latest.note, block.message)
                }
                return
            }

            val result = bridge.importBills(listOf(latest.toImportBill()), UUID.randomUUID().toString())
            if (result == null) {
                if (isActive()) {
                    setStatus("入账失败：暂时无法写入账单\n已保留在待记，可重试或点「修改」", BubbleStyle.DANGER)
                    applyState(BubbleState.RESULT)
                }
                return
            }

            val first = result.optJSONArray("results")?.optJSONObject(0)
            when (first?.optString("status").orEmpty()) {
                ImportItemStatus.CREATED -> {
                    withContext(Dispatchers.IO) {
                        repository.updateStatus(latest.id, CaptureStatus.RECORDED)
                        RuleLearningManager.schedule(app, latest.id)
                    }
                    com.taostudio.tapaccounting.logic.RuleAskCoordinator.showIfNeeded(
                        app,
                        listOf(
                            RuleLearningManager.RuleLearnEntry(
                                note = latest.note.orEmpty(),
                                categoryName = latest.categoryName.orEmpty(),
                                billType = latest.billType ?: 0,
                            )
                        ),
                    )
                    CaptureNotifier.refreshAll(app)
                    if (dismissImmediatelyOnSuccess) {
                        toast("✓ 退款已关联并入账")
                        dismissImmediate(app)
                    } else if (isActive()) {
                        val cat = latest.categoryName?.takeIf { it.isNotBlank() }
                        setStatus("✓ 已记" + (cat?.let { " · 归类：$it" } ?: ""), BubbleStyle.SUCCESS)
                        applyState(BubbleState.RECORDED)
                    }
                }

                ImportItemStatus.DUPLICATE -> {
                    withContext(Dispatchers.IO) {
                        repository.updateStatus(latest.id, CaptureStatus.RECORDED)
                    }
                    CaptureNotifier.refreshAll(app)
                    if (dismissImmediatelyOnSuccess) {
                        toast("✓ 退款已关联并入账")
                        dismissImmediate(app)
                    } else if (isActive()) {
                        val cat = latest.categoryName?.takeIf { it.isNotBlank() }
                        setStatus("✓ 已记" + (cat?.let { " · 归类：$it" } ?: ""), BubbleStyle.SUCCESS)
                        applyState(BubbleState.RECORDED)
                    }
                }

                else -> {
                    val error = first?.optString("error").orEmpty()
                        .ifBlank { result.optString("error", "未知错误") }
                    if (isActive()) {
                        val cat = latest.categoryName?.takeIf { it.isNotBlank() }
                        setStatus(
                            "归类：${cat ?: "—"}\n入账未完成：${humanizeImportError(error)}",
                            BubbleStyle.DANGER,
                        )
                        applyState(BubbleState.RESULT)
                    }
                }
            }
        }

        suspend fun saveNoteOnly() {
            val noteText = etNote.text?.toString()?.trim().orEmpty()
            val repository = CaptureApp.from(app).repository
            val updated = withContext(Dispatchers.IO) {
                val existing = repository.findById(s.capture.id)
                if (existing != null && noteText == existing.note?.trim().orEmpty()) {
                    existing
                } else {
                    repository.updateNoteAndReclassify(app, s.capture.id, noteText)
                }
            }
            // 本地备注规则没命中、且有备注时，才做一次轻量 AI 归类；保存备注，不入账。
            val classified = if (updated != null && noteText.isNotEmpty() && updated.categoryName.isNullOrBlank()) {
                withContext(Dispatchers.IO) {
                    CaptureNoteClassifier.classifyAndApply(
                        context = app,
                        client = CaptureBridgeClient(app),
                        repository = repository,
                        captureId = s.capture.id,
                    )
                }
            } else {
                updated
            }
            CaptureNotifier.refreshAll(app)
            val catHint = classified
                ?.takeIf { !it.categoryName.isNullOrBlank() }
                ?.let { item ->
                    when (item.categorySource) {
                        CategorySource.AI -> " · 智能归类：${item.categoryName}"
                        CategorySource.MANUAL -> " · 分类：${item.categoryName}"
                        else -> " · 自动归类：${item.categoryName}"
                    }
                }
                .orEmpty()
            toast(if (noteText.isNotEmpty()) "已留底备注：$noteText$catHint" else "已保存")
            dismissImmediate(app)
        }

        suspend fun ignoreCapture() {
            val repository = CaptureApp.from(app).repository
            val latest = withContext(Dispatchers.IO) { repository.findById(s.capture.id) }
            if (latest == null) {
                toast("这笔待记已不存在")
                dismissImmediate(app)
                return
            }
            if (latest.status == CaptureStatus.RECORDED) {
                toast("这笔已经入账，未跳过")
                dismissImmediate(app)
                return
            }
            withContext(Dispatchers.IO) {
                repository.updateStatus(latest.id, CaptureStatus.IGNORED)
            }
            CaptureInboxEvents.notifyChanged()
            CaptureNotifier.refreshAll(app)
            toast("已跳过，可在待记列表底部恢复")
            dismissImmediate(app)
        }

        suspend fun importAsNormalIncome() {
            val repository = CaptureApp.from(app).repository
            val latest = withContext(Dispatchers.IO) { repository.findById(s.capture.id) } ?: s.capture
            val now = System.currentTimeMillis()
            val normalized = latest.copy(
                billType = LocalBillType.TYPE_INCOME,
                subType = LocalBillType.SUBTYPE_NORMAL,
                needsRefundLink = false,
                refundSourceBillId = null,
                updatedAt = now,
            )
            withContext(Dispatchers.IO) {
                repository.markAsNormalIncome(latest.id)
            }
            val result = CaptureBridgeClient(app).importBills(
                listOf(
                    normalized.toImportBill().copy(asNormalIncome = true)
                ),
                UUID.randomUUID().toString(),
            )
            if (result == null) {
                if (isActive()) {
                    setStatus("入账失败：暂时无法写入账单\n已保留在待记", BubbleStyle.DANGER)
                    applyState(BubbleState.RESULT)
                }
                return
            }
            val first = result.optJSONArray("results")?.optJSONObject(0)
            val status = first?.optString("status").orEmpty()
            if (status == ImportItemStatus.CREATED || status == ImportItemStatus.DUPLICATE) {
                withContext(Dispatchers.IO) {
                    repository.updateStatus(latest.id, CaptureStatus.RECORDED)
                    if (status == ImportItemStatus.CREATED) {
                        RuleLearningManager.schedule(app, latest.id)
                    }
                }
                if (status == ImportItemStatus.CREATED) {
                    com.taostudio.tapaccounting.logic.RuleAskCoordinator.showIfNeeded(
                        app,
                        listOf(
                            RuleLearningManager.RuleLearnEntry(
                                note = normalized.note.orEmpty(),
                                categoryName = normalized.categoryName.orEmpty(),
                                billType = LocalBillType.TYPE_INCOME,
                            )
                        ),
                    )
                }
                CaptureNotifier.refreshAll(app)
                if (isActive()) {
                    setStatus("✓ 已按普通收入记", BubbleStyle.SUCCESS)
                    applyState(BubbleState.RECORDED)
                }
            } else {
                val error = first?.optString("error").orEmpty()
                    .ifBlank { result.optString("error", "未知错误") }
                if (isActive()) {
                    setStatus("入账未完成：${humanizeImportError(error)}", BubbleStyle.DANGER)
                    applyState(BubbleState.RESULT)
                }
            }
        }

        /** 客户端超时：保留备注，回落输入态；已收起则把胶囊切到「待重试」。 */
        fun onBusyTimeout() {
            if (!isActive()) return
            s.inputStatusOverride = "AI 超时了，备注已保留，点「记这笔」重试；也可以先「保存备注」"
            s.backgroundStatus = PeekBgStatus.ERROR
            if (isPeeking) {
                updatePeekBadge(s)
                extendPeekDeadline()
                schedulePeekDismiss(app)
            } else {
                applyState(BubbleState.INPUT)
            }
        }

        fun runBusy(
            state: BubbleState? = null,
            timeoutMs: Long = AI_TIMEOUT_MS,
            block: suspend () -> Unit,
        ) {
            if (s.busy) return
            s.busy = true
            cancelAutoDismiss()
            cancelPeekDismiss()
            if (state != null) applyState(state)
            s.inputRecordButton.alpha = 0.6f
            s.resultRecordButton.alpha = 0.6f
            s.resultAdjustButton.alpha = 0.6f
            // 取消旧任务后再挂新任务：主动取消绝不能当成错误弹 toast。
            s.workJob?.cancel()
            s.workJob = scope.launch {
                try {
                    val completed = withTimeoutOrNull(timeoutMs) { block() } != null
                    if (!completed) onBusyTimeout()
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
                    if (isActive()) {
                        toast("操作失败：${t.message ?: t.javaClass.simpleName}")
                        s.backgroundStatus = PeekBgStatus.ERROR
                        showSummary()
                    }
                } finally {
                    s.busy = false
                    s.workJob = null
                    s.inputRecordButton.alpha = 1f
                    s.resultRecordButton.alpha = 1f
                    s.resultAdjustButton.alpha = 1f
                    if (isActive()) {
                        if (isPeeking) {
                            // AI 完成后才开始胶囊倒计时，并刷新后台状态文案。
                            s.backgroundStatus = when (s.state) {
                                BubbleState.RESULT -> PeekBgStatus.READY
                                BubbleState.INPUT -> PeekBgStatus.ERROR
                                else -> PeekBgStatus.IDLE
                            }
                            extendPeekDeadline()
                            updatePeekBadge(s)
                            schedulePeekDismiss(app)
                        } else {
                            applyState(s.state)
                        }
                    }
                }
            }
        }

        fun openInput() {
            // 第一时间拆掉所有自动收起定时器，避免刚展开就被缩回胶囊；
            // state 交给 applyState 切换，保证 INPUT 的聚焦与贴底逻辑一定执行。
            s.inputStatusOverride = null
            cancelAutoDismiss()
            cancelPeekDismiss()
            s.renderSummary()
            applyState(BubbleState.INPUT)
        }

        // 图片拆单放在 runBusy 里执行：有 busy 保护、60 秒超时，收起后也能在后台继续。
        imageSplitHandler = { uris ->
            runBusy(state = BubbleState.CLASSIFYING, timeoutMs = IMAGE_SPLIT_TIMEOUT_MS) {
                previewImageSplitThenConfirm(s.capture, uris)
            }
        }

        fun openBubbleRefundPicker() {
            if (s.busy) return
            cancelAutoDismiss()
            val linkedId = s.capture.refundSourceBillId
            OverlayDialogs.showRefundBillPickerDialog(
                ctx = app,
                afterTimeMillis = 0L,
                defaultLimit = 30,
                enableScrollPagination = false,
                footerHintText = "30笔之前的可以在待记收件箱里找到",
                showUnlink = linkedId != null,
                onConfirm = { bill ->
                    runBusy {
                        val noteText = etNote.text?.toString()?.trim()
                        if (!noteText.isNullOrBlank()) {
                            persistNote(noteText)?.let { s.capture = it }
                        }
                        val targetBook = com.taostudio.tapaccounting.BookAccountManager
                            .resolveWritableBook(app, bill.bookName)
                        val oldBook = s.capture.bookName.orEmpty()
                        val updated = withContext(Dispatchers.IO) {
                            CaptureApp.from(app).repository.markAsRefund(s.capture.id, bill, targetBook)
                        }
                        if (updated != null) {
                            s.capture = updated
                            s.refundSource = bill
                            if (targetBook != oldBook) {
                                toast(app.getString(R.string.refund_book_switched_fmt, targetBook))
                            }
                            s.renderSummary()
                            refreshLinkSplitRow()
                            importFromResult(dismissImmediatelyOnSuccess = true)
                        }
                    }
                },
                onUnlink = {
                    scope.launch {
                        val updated = withContext(Dispatchers.IO) {
                            CaptureApp.from(app).repository.unlinkRefundSource(s.capture.id)
                        }
                        if (updated != null) {
                            s.capture = updated
                            s.refundSource = null
                            toast("已取消关联")
                            s.renderSummary()
                            refreshLinkSplitRow()
                        }
                    }
                },
                onDismiss = {
                    if (isActive() && s.state == BubbleState.SUMMARY && !s.busy) {
                        scheduleAutoPeek(app, 2_000L)
                    }
                },
            )
        }

        chipRefund.setOnClickListener { openBubbleRefundPicker() }

        btnClose.setOnClickListener { dismissImmediate(app) }
        btnRefundList.setOnClickListener {
            openBubbleRefundPicker()
        }
        btnSmartIncome.setOnClickListener {
            if (s.busy) return@setOnClickListener
            if (BubbleRecordPolicy.isRefund(s.capture)) {
                // 退款分支的智能记账：按普通收入态打开悬浮窗（可备注/分类，右下仍可切退款）。
                runBusy { fineTuneAsNormalIncome(etNote.text?.toString()?.trim()) }
            } else {
                openInput()
            }
        }
        // 转账确认统一入口：气泡内选转入账户，选完回到本面板再确认，不跳悬浮窗。
        fun showTransferSheet(capture: PaymentCapture) {
            TransferConfirmSheet.show(
                context = app,
                item = capture,
                onConfirm = { runBusy { importFromResult() } },
                onPickToAsset = {
                    OverlayDialogs.showGridAssetPicker(
                        ctx = app,
                        currentSelectionText = capture.toAssetName.orEmpty(),
                        title = "选择转入账户",
                        allowClear = true,
                    ) { chosen ->
                        runBusy {
                            val repository = CaptureApp.from(app).repository
                            val latest = withContext(Dispatchers.IO) {
                                repository.findById(s.capture.id) ?: s.capture
                            }
                            val picked = chosen.trim()
                            val updated = withContext(Dispatchers.IO) {
                                if (picked.isEmpty()) {
                                    repository.updateToAssetName(latest.id, null)
                                } else {
                                    repository.updateToAssetName(latest.id, picked)
                                }
                                if (picked.isNotEmpty() && BubbleRecordPolicy.isTransfer(latest)) {
                                    val assets = runCatching {
                                        AppDatabase.getDatabase(app).assetDao().getAllAssetsList()
                                    }.getOrDefault(emptyList())
                                    val target = assets.firstOrNull { it.name.trim() == picked }
                                    if (target != null) {
                                        val targetType = if (target.assetCategory == "CREDIT_CARD") {
                                            LocalBillType.TYPE_TRANSFER to LocalBillType.SUBTYPE_REPAYMENT
                                        } else {
                                            LocalBillType.TYPE_TRANSFER to LocalBillType.SUBTYPE_NORMAL
                                        }
                                        if (latest.billType != targetType.first ||
                                            latest.subType != targetType.second
                                        ) {
                                            repository.updateBillTypeAndSubType(
                                                latest.id,
                                                targetType.first,
                                                targetType.second,
                                            )
                                        }
                                    }
                                }
                                repository.findById(latest.id) ?: latest.copy(
                                    toAssetName = picked.takeIf { it.isNotEmpty() },
                                )
                            }
                            if (!isActive()) return@runBusy
                            s.capture = updated
                            s.renderSummary()
                            toast(
                                if (picked.isEmpty()) "已清除转入账户" else "转入账户：$picked",
                            )
                            showTransferSheet(updated)
                        }
                    }
                },
                onPickBook = {
                    val books = runCatching {
                        com.taostudio.tapaccounting.BookAccountManager.getBookAccounts(app)
                    }.getOrDefault(emptyList())
                        .filter { it != com.taostudio.tapaccounting.BookAccountManager.ALL_BOOK }
                    OverlayDialogs.showBookPickerDialog(
                        ctx = app,
                        books = (books + currentBook).distinct(),
                        currentBook = currentBook,
                    ) { chosen ->
                        runBusy {
                            val repository = CaptureApp.from(app).repository
                            val resolved = com.taostudio.tapaccounting.BookAccountManager
                                .resolveImportBook(app, chosen)
                            withContext(Dispatchers.IO) {
                                repository.updateBookName(s.capture.id, resolved)
                            }
                            if (!isActive()) return@runBusy
                            currentBook = resolved
                            styleBookChip(resolved)
                            s.capture = s.capture.copy(bookName = resolved)
                            s.renderSummary()
                            toast("账本已切换：$resolved")
                            showTransferSheet(s.capture)
                        }
                    }
                },
            )
        }

        btnDirect.setOnClickListener {
            if (s.busy) return@setOnClickListener
            if (BubbleRecordPolicy.isTransfer(s.capture)) {
                showTransferSheet(s.capture)
            } else {
                runBusy { importFromResult() }
            }
        }
        btnAdjust.setOnClickListener {
            if (s.busy) return@setOnClickListener
            runBusy { fineTune(etNote.text?.toString()?.trim(), null) }
        }
        btnIgnore.setOnClickListener {
            if (s.busy) return@setOnClickListener
            runBusy { ignoreCapture() }
        }
        btnSaveOnly.setOnClickListener {
            if (s.busy) return@setOnClickListener
            runBusy { saveNoteOnly() }
        }
        btnRecordInput.setOnClickListener {
            runBusy(state = BubbleState.CLASSIFYING) { classifyThenResult() }
        }
        btnRecordResult.setOnClickListener {
            runBusy { importFromResult() }
        }
        btnAdjustResult.setOnClickListener {
            if (s.busy) return@setOnClickListener
            runBusy { fineTune(etNote.text?.toString()?.trim(), null) }
        }
        // 归类中：收起到角落（AI 后台继续跑）/ 取消（立刻停掉在途任务，保留备注）。
        btnCollapseWhileBusy.setOnClickListener { enterPeek(app) }
        btnCancelClassify.setOnClickListener {
            s.workJob?.cancel()
            s.workJob = null
            s.busy = false
            s.backgroundStatus = PeekBgStatus.IDLE
            s.inputStatusOverride = "已取消归类，备注还在，可点「记这笔」重试"
            applyState(BubbleState.INPUT)
        }
        etNote.setOnEditorActionListener { _, actionId, event ->
            if (actionId == EditorInfo.IME_ACTION_DONE ||
                (event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
            ) {
                if (!s.busy) runBusy(state = BubbleState.CLASSIFYING) { classifyThenResult() }
                true
            } else {
                false
            }
        }

        s.renderSummary()
        applyState(BubbleState.SUMMARY)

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
            flags = FLAGS_PASSIVE_WINDOW
            format = PixelFormat.TRANSLUCENT
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = dp(68)
        }

        try {
            root.alpha = 0f
            root.translationY = dp(24).toFloat()
            wm.addView(root, params)
            currentView = root
            currentParams = params
            session = s
            (root.parent as? View)?.setOnTouchListener { _, event ->
                if (event.action == MotionEvent.ACTION_OUTSIDE && s.state == BubbleState.SUMMARY) {
                    enterPeek(app)
                    true
                } else {
                    false
                }
            }
            root.animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(220L)
                .start()

            if (isRefund) {
                scope.launch {
                    val (db, repository) = withContext(Dispatchers.IO) {
                        AppDatabase.getDatabase(app) to CaptureApp.from(app).repository
                    }
                    var latest = withContext(Dispatchers.IO) {
                        repository.findById(capture.id)
                    } ?: capture
                    // 纯手动关联：只读已保存的 refundSourceBillId，不自动猜。
                    val source = withContext(Dispatchers.IO) {
                        latest.refundSourceBillId?.let { db.billDao().getBillById(it) }
                    }
                    withContext(Dispatchers.Main) {
                        if (session !== s) return@withContext
                        s.capture = latest
                        s.refundSource = source
                        s.renderSummary()
                        if (source != null) {
                            tvAmount.animate().cancel()
                            tvAmount.scaleX = 1f
                            tvAmount.scaleY = 1f
                            tvAmount.animate()
                                .scaleX(1.05f)
                                .scaleY(1.05f)
                                .setDuration(150L)
                                .withEndAction {
                                    tvAmount.animate()
                                        .scaleX(1f)
                                        .scaleY(1f)
                                        .setDuration(180L)
                                        .start()
                                }
                                .start()
                        }
                    }
                }
            }
        } catch (_: Throwable) {
            currentView = null
            currentParams = null
            session = null
            releaseConfigCallbacksIfIdle()
        }
    }

    private fun buildPrefill(item: PaymentCapture, context: Context): JSONObject {
        val timeFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
        return JSONObject().apply {
            put("type", item.billType ?: LocalBillType.TYPE_EXPENSE)
            put("subType", item.subType ?: LocalBillType.SUBTYPE_NORMAL)
            put("amount", (item.amountCents ?: 0L) / 100.0)
            put("currency", item.currency)
            (item.assetName ?: item.paymentMethodRaw)?.let { put("asset_name", it) }
            item.toAssetName?.let { put("to_asset_name", it) }
            item.categoryName?.let { put("category_name", it) }
            put("time", timeFormat.format(Date(item.paidAt)))
            put("remarks", item.note?.takeIf { it.isNotBlank() } ?: "")
            val prefillBook = item.bookName?.takeIf { it.isNotBlank() }
                ?: if (CaptureTypeRules.isRepayment(item.billType, item.subType)) {
                    com.taostudio.tapaccounting.BookAccountManager.getDefaultBook(context)
                } else {
                    null
                }
            prefillBook?.let { put("book_name", it) }
            put("exclude_from_stats", item.excludeFromStats)
            val feeCents = com.taostudio.tapaccounting.capture.parse.AutoAccountingRuleEngine.extractFeeCents(item)
            if (feeCents > 0L) {
                put("fee", feeCents / 100.0)
            }
            if (item.subType == LocalBillType.SUBTYPE_REFUND || item.needsRefundLink) {
                put("refund_mode", true)
            }
            item.refundSourceBillId?.takeIf { it > 0L }?.let {
                put("refund_source_bill_id", it)
                put("relatedBillId", it)
            }
        }
    }

    private fun PaymentCapture.toImportBill(asNormalIncome: Boolean = false): ImportBill = ImportBill(
        captureId = id,
        type = billType ?: LocalBillType.TYPE_EXPENSE,
        subType = subType ?: LocalBillType.SUBTYPE_NORMAL,
        needsRefundLink = needsRefundLink,
        amountCents = amountCents ?: 0L,
        feeCents = com.taostudio.tapaccounting.capture.parse.AutoAccountingRuleEngine.extractFeeCents(this),
        currency = currency,
        paidAt = paidAt,
        assetName = assetName ?: paymentMethodRaw,
        toAssetName = toAssetName,
        categoryName = categoryName,
        remarks = note?.takeIf { it.isNotBlank() }.orEmpty(),
        note = note,
        bookName = bookName,
        relatedBillId = refundSourceBillId,
        asNormalIncome = asNormalIncome,
        excludeFromStats = excludeFromStats,
    )

    private fun humanizeSplitError(rawError: String?, rawMessage: String?): String {
        val code = rawError?.trim().orEmpty()
        val message = rawMessage?.trim().orEmpty()
        return when {
            code == "split_empty" -> message.ifEmpty {
                "没从备注里拆出条目，请补充明细和金额"
            }
            code == "split_total_exceeds" -> message.ifEmpty { "明细合计超过付款，请改备注" }
            code == "split_amount_missing" -> message.ifEmpty { "有多项缺金额，请补金额或改备注" }
            code == "split_amount_invalid" -> message.ifEmpty { "有条目金额无效，请改备注" }
            code == "split_total_mismatch" -> message.ifEmpty { "拆分合计与付款不一致，请重新确认" }
            code == "split_unsupported_type" -> message.ifEmpty { "转账/还款/退款不支持文字拆分" }
            code == "ai_not_configured" -> message.ifEmpty { "请先在敲敲记账中配置 AI API Key" }
            code == "ai_timeout" -> message.ifEmpty { "AI 拆分超时，请重试或改备注" }
            code == "split_ai_failed" -> message.ifEmpty { "AI 拆分失败，请检查 AI 设置或改备注" }
            code == "bridge_unavailable" -> "暂时无法写入账单，已保留在待记"
            code == "missing_category" -> message.ifEmpty { "有条目缺少分类，请改备注或配置 AI/规则" }
            code == "category_not_found" || code.startsWith("category_not_found:") -> {
                val name = code.removePrefix("category_not_found:")
                    .ifBlank { message.removePrefix("category_not_found:") }
                if (name.isNotBlank()) {
                    "敲敲记账中不存在分类「$name」，请改备注或先建分类"
                } else {
                    "敲敲记账中没有对应分类，请改备注或先建分类"
                }
            }
            code == "asset_not_found" || code.startsWith("asset_not_found:") -> {
                val name = code.removePrefix("asset_not_found:")
                    .ifBlank { message.removePrefix("asset_not_found:") }
                if (name.isNotBlank()) {
                    "敲敲记账中不存在账户「$name」，请先绑定资产"
                } else {
                    "敲敲记账中没有对应账户，请先绑定资产"
                }
            }
            code == "missing_asset" -> "缺少账户，请先绑定资产"
            message.isNotEmpty() -> message
            code.isNotEmpty() -> code
            else -> "请检查分类、账户与备注"
        }
    }

    private fun humanizeImportError(rawError: String?): String {
        val err = rawError?.trim().orEmpty()
        return when {
            err == "missing_category" -> "请先选择分类"
            err.startsWith("category_not_found:") ->
                "敲敲记账中不存在分类「${err.removePrefix("category_not_found:")}」，请点「改」重选"
            err.startsWith("asset_not_found:") ->
                "敲敲记账中不存在账户「${err.removePrefix("asset_not_found:")}」，请点「改」绑定资产"
            err == "needs_refund_link" -> "退款账单需在悬浮窗关联原消费账单"
            err == "missing_asset" -> "缺少账户，请在悬浮窗选择"
            err == "missing_to_asset" -> "缺少转入账户，请在悬浮窗选择"
            err == "same_asset" -> "转出与转入账户不能相同"
            err == "asset_feature_disabled" -> "敲敲记账未开启资产功能"
            err.isNotEmpty() -> err
            else -> "请检查分类与账户映射"
        }
    }

    private fun enableWindowFocus(app: Context) {
        val wm = app.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        val view = currentView ?: return
        val params = currentParams ?: return
        params.flags = FLAGS_FOCUSABLE_WINDOW
        // 只把窗口变成可聚焦，不主动弹键盘：点「智能记账」时整张卡被键盘顶高太突兀，
        // 让用户点输入框再弹，动作发生在预期里。
        params.softInputMode = INPUT_SOFT_INPUT_MODE
        // 输入态贴底 14dp：软键盘弹起时 ADJUST_RESIZE 让整卡停在键盘上方，不会被顶出屏幕。
        params.y = dp(app, 14)
        runCatching { wm.updateViewLayout(view, params) }
    }

    private fun hideInput(app: Context, targetEdit: EditText) {
        val imm = app.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(targetEdit.windowToken, 0)
        targetEdit.clearFocus()
        val wm = app.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        val view = currentView ?: return
        val params = currentParams ?: return
        params.flags = FLAGS_PASSIVE_WINDOW
        runCatching { wm.updateViewLayout(view, params) }
    }

    // ---------------------------------------------------------------- 收起小圈

    private fun scheduleAutoPeek(app: Context, delayMs: Long) {
        cancelAutoDismiss()
        val runnable = Runnable { enterPeek(app) }
        dismissRunnable = runnable
        mainHandler.postDelayed(runnable, delayMs)
    }

    private fun peekRemainingMs(): Long =
        (peekDeadlineAt - SystemClock.elapsedRealtime()).coerceAtLeast(0L)

    /** 胶囊续期：AI 后台完成或展开再收起时，把倒计时推到 45 秒。 */
    private fun extendPeekDeadline() {
        peekDeadlineAt = SystemClock.elapsedRealtime() + PEEK_EXTEND_MS
    }

    /**
     * 胶囊的 60 秒是硬计时：只在第一次出现时定 deadline，
     * 拖动、吸附、展开再收起都不续期。
     */
    private fun schedulePeekDismiss(app: Context) {
        cancelPeekDismiss()
        if (peekSuppressors.isNotEmpty() || peekView == null) return
        if (peekDeadlineAt <= 0L) return
        val remain = peekRemainingMs()
        if (remain <= 0L) {
            fadePeekOut(app, notifyDismissed = true)
            return
        }
        val runnable = Runnable { fadePeekOut(app, notifyDismissed = true) }
        peekDismissRunnable = runnable
        mainHandler.postDelayed(runnable, remain)
    }

    private fun cancelPeekDismiss() {
        peekDismissRunnable?.let { mainHandler.removeCallbacks(it) }
        peekDismissRunnable = null
    }

    // ------------------------------------------------------- 临时隐藏（敲击页面 / 选图）

    private fun suspendPeek(app: Context, reason: String) {
        val wm = app.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        if (!peekSuppressors.add(reason)) return
        cancelPeekDismiss()
        if (peekSuppressors.size != 1) return
        val view = peekView ?: return
        view.animate().cancel()
        val params = peekParams ?: return
        peekFlagsBeforeSuppress = params.flags
        params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        runCatching { wm.updateViewLayout(view, params) }
        view.visibility = View.INVISIBLE
    }

    private fun resumePeek(app: Context, reason: String) {
        if (!peekSuppressors.remove(reason)) return
        if (peekSuppressors.isNotEmpty()) return
        val wm = app.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        val view = peekView ?: return
        // 已经过了 60 秒：直接收掉，别先闪一下再淡出。
        if (peekDeadlineAt > 0L && peekRemainingMs() <= 0L) {
            peekView = null
            peekParams = null
            isPeeking = false
            peekDeadlineAt = 0L
            removeWindow(app, view)
            session = null
            onDismissed?.invoke()
            return
        }
        peekParams?.let { params ->
            if (peekFlagsBeforeSuppress != 0) {
                params.flags = peekFlagsBeforeSuppress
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
    fun suspendPeekForOverlay(context: Context) = suspendPeek(context.applicationContext, "overlay")

    fun resumePeekAfterOverlay(context: Context) = resumePeek(context.applicationContext, "overlay")

    /** 系统选图期间隐藏，避免悬浮窗盖住选择器。 */
    fun suspendPeekForPicker(context: Context) = suspendPeek(context.applicationContext, "picker")

    fun resumePeekFromPicker(context: Context) = resumePeek(context.applicationContext, "picker")

    /** 选图期间连卡片一起藏起来并放掉触摸，回来再恢复；60 秒未返回则自动销毁隐形窗口释放状态锁。 */
    fun suspendForPicker(context: Context) {
        val app = context.applicationContext
        suspendPeekForPicker(app)
        schedulePickerTimeout(app)
        val view = currentView ?: return
        val params = currentParams ?: return
        if (cardHiddenForPicker) return
        cardHiddenForPicker = true
        cardFlagsBeforePicker = params.flags
        params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        val wm = app.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        runCatching { wm?.updateViewLayout(view, params) }
        view.visibility = View.INVISIBLE
    }

    fun resumeFromPicker(context: Context) {
        val app = context.applicationContext
        cancelPickerTimeout()
        if (cardHiddenForPicker) {
            cardHiddenForPicker = false
            val view = currentView
            val params = currentParams
            if (view != null && params != null) {
                params.flags = cardFlagsBeforePicker
                val wm = app.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
                runCatching { wm?.updateViewLayout(view, params) }
                view.visibility = View.VISIBLE
            }
        }
        resumePeekFromPicker(app)
    }

    private fun schedulePickerTimeout(app: Context) {
        cancelPickerTimeout()
        val runnable = Runnable {
            pickerTimeoutRunnable = null
            if (cardHiddenForPicker || "picker" in peekSuppressors) {
                dismissImmediate(app)
            }
        }
        pickerTimeoutRunnable = runnable
        mainHandler.postDelayed(runnable, PICKER_SUSPEND_TIMEOUT_MS)
    }

    private fun cancelPickerTimeout() {
        pickerTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        pickerTimeoutRunnable = null
    }

    /** 摘要 / 输入 / 归类中 / 结果态都可以向下拖动把手：整张卡滑向右边缘、缩成胶囊。 */
    private fun enterPeek(app: Context, baseCenterYOverride: Int? = null) {
        val s = session ?: return
        val view = currentView ?: return
        // busy 只阻止重复提交，不阻止收起；归类中收起后 AI 继续在后台跑。
        if (!BubbleStatePolicy.canCollapse(s.state, s.busy)) return
        if (collapsing) return
        // 已经过了 60 秒：这一轮不再生成胶囊，卡片回弹即可。
        if (peekDeadlineAt > 0L && peekRemainingMs() <= 0L) {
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
                if (session !== s || currentView !== view) {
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
                if (!removeWindow(app, view)) {
                    view.animate().translationX(0f).translationY(0f)
                        .scaleX(1f).scaleY(1f).alpha(1f)
                        .setDuration(180L)
                        .setInterpolator(DecelerateInterpolator())
                        .start()
                    return@withEndAction
                }
                currentView = null
                view.scaleX = 1f
                view.scaleY = 1f
                view.alpha = 1f
                view.translationX = 0f
                view.translationY = 0f
                showPeek(app, s)
            }
            .start()
    }

    private fun showPeek(app: Context, s: BubbleSession) {
        val wm = app.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        // 任何残留的胶囊/目标先清掉，避免叠出第二颗。
        sweepStaleWindows(app)
        peekView?.let { removeWindow(app, it) }
        peekView = null
        peekParams = null
        isPeeking = false
        if (peekHintView != null) hideDropHint(app)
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
        // AI 后台运行中不启动销毁倒计时，完成后由 runBusy 续期并开始计时。
        if (peekDeadlineAt <= 0L) {
            peekDeadlineAt = SystemClock.elapsedRealtime() + 60_000L
        } else if (!s.busy && peekRemainingMs() < PEEK_RENEW_THRESHOLD_MS) {
            extendPeekDeadline()
        }
        ensureConfigCallbacks(app)

        val bubble = FrameLayout(app).apply {
            setPadding(dp(5), dp(5), dp(5), dp(5))
        }

        val sourceColor = when (s.capture.source) {
            CaptureSource.WECHAT -> BubbleStyle.WECHAT
            CaptureSource.ALIPAY -> BubbleStyle.ALIPAY
            else -> BubbleStyle.NEUTRAL_BADGE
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
                setColor(Color.parseColor(sourceColor))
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
            anchorRight = peekAnchoredRight,
            verticalFraction = peekVerticalFraction,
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
                        peekAnchoredRight = params.x + windowW / 2 >= metrics.widthPixels / 2
                        peekVerticalFraction = BubbleWindowGeometry.verticalFractionFor(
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
            peekView = bubble
            peekParams = params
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
            peekView = null
            peekParams = null
            isPeeking = false
            releaseConfigCallbacksIfIdle()
        }
    }

    private fun snapPeekToEdge(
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
        peekAnchoredRight = target + windowSize / 2 >= screenW / 2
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
    private fun showDropHint(app: Context) {
        if (peekHintView != null) return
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
            peekHintView = target
            peekHintParams = params
            target.animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(150L)
                .start()
        } catch (_: Throwable) {
            peekHintView = null
            peekHintParams = null
        }
    }

    /** 只在「进 / 出目标」这一刻调用，避免拖动时每一帧都重建 drawable。 */
    private fun setHintHot(app: Context, hot: Boolean) {
        val target = peekHintView as? TextView ?: return
        target.text = if (hot) "松手关闭" else "✕ 拖到此处关闭"
        target.setTextColor(Color.parseColor(if (hot) "#FFFFFF" else BubbleStyle.CARD_TEXT_PRIMARY))
        target.background = GradientDrawable().apply {
            setColor(Color.parseColor(if (hot) "#F2DC4C3E" else BubbleStyle.PEEK_BG))
            cornerRadius = dp(app, 999).toFloat()
            setStroke(
                dp(app, 1),
                Color.parseColor(if (hot) BubbleStyle.DANGER else BubbleStyle.PEEK_STROKE),
            )
        }
        target.animate()
            .scaleX(if (hot) 1.06f else 1f)
            .scaleY(if (hot) 1.06f else 1f)
            .setDuration(120L)
            .start()
        // 胶囊边框同步变红，明确“松手就关”。
        val pill = peekView?.findViewWithTag<View>("peek_pill")
        if (pill != null) {
            pill.background = GradientDrawable().apply {
                setColor(Color.parseColor(BubbleStyle.PEEK_BG))
                cornerRadius = dp(app, 999).toFloat()
                setStroke(
                    dp(app, 1),
                    Color.parseColor(if (hot) BubbleStyle.DANGER else BubbleStyle.PEEK_STROKE),
                )
            }
        }
    }

    private fun hideDropHint(app: Context) {
        val hint = peekHintView ?: return
        peekHintView = null
        peekHintParams = null
        hint.animate().alpha(0f).setDuration(100L)
            .withEndAction { removeWindow(app, hint) }
            .start()
    }

    private fun updatePeekBadge(s: BubbleSession) {
        val view = peekView ?: return
        val label = view.findViewWithTag<TextView>("peek_label") ?: return
        val dot = view.findViewWithTag<View>("peek_dot")
        val sourceColor = when (s.capture.source) {
            CaptureSource.WECHAT -> BubbleStyle.WECHAT
            CaptureSource.ALIPAY -> BubbleStyle.ALIPAY
            else -> BubbleStyle.NEUTRAL_BADGE
        }
        val (text, color) = when (s.backgroundStatus) {
            PeekBgStatus.WORKING -> "归类中…" to BubbleStyle.AI_TEAL
            PeekBgStatus.READY -> "已归类" to BubbleStyle.SUCCESS
            PeekBgStatus.ERROR -> "待重试" to BubbleStyle.DANGER
            PeekBgStatus.IDLE -> "待记 ${s.pendingCount.coerceAtLeast(1)}" to sourceColor
        }
        label.text = text
        dot?.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.parseColor(color))
        }
        view.contentDescription = when (s.backgroundStatus) {
            PeekBgStatus.WORKING -> "AI 归类中，点按展开"
            PeekBgStatus.READY -> "已归类，点按确认入账"
            PeekBgStatus.ERROR -> "归类失败，点按重试"
            PeekBgStatus.IDLE -> "待记 ${s.pendingCount.coerceAtLeast(1)} 笔，点按展开，向下拖动可关闭提醒"
        }
    }

    private fun exitPeek(app: Context) {
        val bubble = peekView ?: return
        val wm = app.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        val s = session ?: return
        val root = s.root
        val params = currentParams ?: return
        cancelPeekDismiss()
        bubble.animate().cancel()
        bubble.setOnTouchListener(null)
        // 先确认胶囊真的能移除，再去加卡片；删不掉就保持胶囊原样，
        // 绝不让「卡片 + 胶囊」叠在一起，把下面的按钮点不到。
        if (!removeWindow(app, bubble)) {
            bubble.animate().alpha(1f).scaleX(1f).scaleY(1f)
                .setDuration(120L).start()
            schedulePeekDismiss(app)
            return
        }
        peekView = null
        peekParams = null
        isPeeking = false
        collapsing = false
        if (currentView != null) return

        cancelPeekEntrance()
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
            params.flags = FLAGS_FOCUSABLE_WINDOW
            params.softInputMode = INPUT_SOFT_INPUT_MODE
        } else {
            params.flags = FLAGS_PASSIVE_WINDOW
        }
        try {
            wm.addView(root, params)
            currentView = root
            val runnable = Runnable {
                peekEntranceRunnable = null
                if (currentView !== root || !root.isAttachedToWindow) return@Runnable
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
            currentView = null
            releaseConfigCallbacksIfIdle()
        }
    }
    /** 到期/主动关闭时：胶囊淡出，只留悬浮窗。 */
    fun fadePeekOut(context: Context, notifyDismissed: Boolean = false) {
        val app = context.applicationContext
        val bubble = peekView ?: return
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
    private fun finishPeekDismiss(app: Context, bubble: View, notifyDismissed: Boolean) {
        // 动画期间可能已经有新的气泡顶上来：只有「这颗还是当前胶囊」才清状态，
        // 否则会把新会话一起清掉。
        val wasCurrent = peekView === bubble
        if (wasCurrent) {
            cancelPeekDismiss()
            hideDropHint(app)
        }
        val removed = removeWindow(app, bubble)
        if (removed && wasCurrent) {
            peekView = null
            peekParams = null
            isPeeking = false
        } else if (!removed) {
            // 极端 ROM 上第一次删不掉，隔一帧再补一刀。
            mainHandler.postDelayed({ removeWindow(app, bubble) }, 300L)
        }
        if (removed && notifyDismissed && wasCurrent) {
            session?.workJob?.cancel()
            session = null
            peekDeadlineAt = 0L
            releaseConfigCallbacksIfIdle()
            onDismissed?.invoke()
        } else if (removed && wasCurrent) {
            releaseConfigCallbacksIfIdle()
        }
    }

    private fun scheduleAutoDismiss(app: Context, delayMs: Long) {
        cancelAutoDismiss()
        val runnable = Runnable { dismissImmediate(app) }
        dismissRunnable = runnable
        mainHandler.postDelayed(runnable, delayMs)
    }

    private fun cancelAutoDismiss() {
        dismissRunnable?.let { mainHandler.removeCallbacks(it) }
        dismissRunnable = null
    }

    fun dismissImmediate(context: Context, notifyDismissed: Boolean = true) {
        val app = context.applicationContext
        collapsing = false
        // 关掉气泡必须终止后台任务：否则点了 ✕ 还会偷偷归类/入账。
        session?.workJob?.cancel()
        session?.workJob = null
        cancelAutoDismiss()
        cancelPeekDismiss()
        cancelPeekEntrance()
        cancelPickerTimeout()
        hideDropHint(app)
        val hadPeek = peekView != null
        peekView?.let { removeWindow(app, it) }
        peekView = null
        peekParams = null
        isPeeking = false
        peekDeadlineAt = 0L
        peekSuppressors.clear()
        cardHiddenForPicker = false
        val view = currentView ?: run {
            sweepStaleWindows(app)
            session = null
            releaseConfigCallbacksIfIdle()
            if (notifyDismissed && hadPeek) onDismissed?.invoke()
            return
        }
        currentView = null
        currentParams = null
        session = null
        removeWindow(app, view)
        sweepStaleWindows(app)
        releaseConfigCallbacksIfIdle()
        if (notifyDismissed) {
            onDismissed?.invoke()
        }
    }
}

/** 气泡深色浮层的统一色板（方案 B：暖曜石 + 鼠尾草青）。 */
private object BubbleStyle {
    const val CARD_BG = "#F51E1E1C"
    const val CARD_STROKE = "#2EFFFFFF"
    const val CARD_TEXT_PRIMARY = "#F4F3EE"
    const val CARD_TEXT_SECONDARY = "#B4AFA6"
    const val CARD_TEXT_WARN = "#FBBF24"
    const val COUNT_PILL_BG = "#26FFFFFF"

    const val PRIMARY_BTN_BG = "#2DD4BF"
    const val PRIMARY_BTN_TEXT = "#131312"
    const val SECONDARY_BTN_BG = "#2B2B28"
    const val SECONDARY_BTN_STROKE = "#45453F"
    const val WEAK_BTN_BG = "#252522"
    const val WEAK_BTN_TEXT = "#A8A29A"

    const val INPUT_BG = "#2A2A27"
    const val INPUT_STROKE = "#3F3F3A"
    const val INPUT_HINT = "#8E8B83"

    const val CHIP_BG = "#2A2A27"
    const val CHIP_STROKE = "#3F3F3A"
    const val CHIP_TEXT = "#EDEBE4"
    const val CHIP_WARN_BG = "#33251A"
    const val CHIP_WARN_STROKE = "#5C4318"
    const val CHIP_WARN_TEXT = "#F0C987"

    const val PEEK_BG = "#EE1E1E1C"
    const val PEEK_STROKE = "#33FFFFFF"
    const val GRABBER = "#40FFFFFF"

    const val WECHAT = "#07C160"
    const val ALIPAY = "#1677FF"
    const val NEUTRAL_BADGE = "#3F3F3A"
    const val AI_TEAL = "#2DD4BF"
    const val SUCCESS = "#4ADE80"
    const val DANGER = "#DC4C3E"
}

/** 为 chip 挂左侧矢量图标，替代 emoji。 */
private fun applyChipIcon(context: Context, view: TextView, res: Int, color: String) {
    val drawable = androidx.core.content.ContextCompat.getDrawable(context, res)
        ?.mutate()?.apply { setTint(Color.parseColor(color)) } ?: return
    val size = (12 * context.resources.displayMetrics.density + 0.5f).toInt()
    drawable.setBounds(0, 0, size, size)
    view.setCompoundDrawables(drawable, null, null, null)
    view.compoundDrawablePadding = (5 * context.resources.displayMetrics.density + 0.5f).toInt()
}

/** 气泡里拆分 / 选图 / 关联退款三颗 chip 的可见性（纯逻辑，便于单测）。 */
internal data class BubbleSplitChips(
    val showSplit: Boolean,
    val showImage: Boolean,
    val showRefundLink: Boolean,
)

/**
 * 只有退款隐藏拆分（走「关联退款」）；普通支出和普通收入都支持拆分，
 * 「选图」跟着拆分开关走。
 */
internal fun splitRowVisibility(isRefund: Boolean, splitEnabled: Boolean): BubbleSplitChips =
    if (isRefund) {
        BubbleSplitChips(showSplit = false, showImage = false, showRefundLink = true)
    } else {
        BubbleSplitChips(showSplit = true, showImage = splitEnabled, showRefundLink = false)
    }
