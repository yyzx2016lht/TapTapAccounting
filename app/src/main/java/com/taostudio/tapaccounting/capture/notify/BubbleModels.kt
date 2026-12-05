package com.taostudio.tapaccounting.capture.notify

import android.content.Context
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import com.taostudio.tapaccounting.capture.contract.LocalBillType
import com.taostudio.tapaccounting.capture.data.CaptureMerchant
import com.taostudio.tapaccounting.capture.data.PaymentCapture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 付款气泡的状态（纯 Kotlin，JVM 单测可直接验证，不必初始化 Android Handler/WindowManager）。
 */
internal enum class BubbleState { SUMMARY, INPUT, CLASSIFYING, SPLIT, RESULT, RECORDED }

/** 收起后胶囊的后台反馈状态：空闲 / AI 运行中 / 已归类 / 待重试。 */
internal enum class PeekBgStatus { IDLE, WORKING, READY, ERROR }

/** 普通 AI 归类 / 入账的客户端超时；图片拆单另用 60 秒。 */
internal const val AI_TIMEOUT_MS = 25_000L

/**
 * 气泡窗口的 flags / softInputMode 组合。
 *
 * 输入态窗口必须去掉 FLAG_NOT_FOCUSABLE：输入框拿不到窗口焦点时，
 * 点它不会唤起输入法。摘要/结果态则保持不可聚焦，不抢宿主 App 的输入焦点。
 */
internal object BubbleWindowFlags {
    val FLAGS_FOCUSABLE_WINDOW: Int =
        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
    val FLAGS_PASSIVE_WINDOW: Int =
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
    val INPUT_SOFT_INPUT_MODE: Int =
        WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN or
            WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
}

/**
 * 气泡会话的视图句柄与状态。
 *
 * 只做渲染与状态字段，窗口挂载状态仍由 [BubbleWindowManager] 唯一持有。
 */
internal class BubbleSession(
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
    val bookRow: ViewGroup,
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
    /** 气泡 RESULT 态点选账本/分类后的异步落库 Job：入账前等待其完成，避免读回旧值。 */
    var draftUpdateJob: Job? = null,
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

/**
 * 气泡单例的共享运行时状态。
 *
 * 只保存 application context 派生对象/无 Context 的调度器；绝不放 Activity。
 * 窗口 View 仍由 [BubbleWindowManager] 唯一持有。
 */
internal class BubbleRuntime {
    val mainHandler = Handler(Looper.getMainLooper())
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val windows = BubbleWindowManager()

    /** peek（收起小圈）生命周期的状态机与调度决策唯一归口，见 [BubblePeekController]。 */
    val peekLifecycle = BubblePeekController()

    var dismissRunnable: Runnable? = null
    var session: BubbleSession? = null

    /** 收起后贴在屏幕右上角的小圈（显示金额），最多停留 60 秒（计时见 [BubblePeekController]）。 */
    var peekDismissRunnable: Runnable? = null
    /** 「重新拉起卡片」的入场动画；下一次收起前必须取消，避免和收起动画打架。 */
    var peekEntranceRunnable: Runnable? = null
    /** 收起动画进行中：防止自动收起和手势收起同时跑两遍。 */
    var collapsing: Boolean = false
    var pickerTimeoutRunnable: Runnable? = null
    var inboxWatcherJob: Job? = null

    @Volatile
    var isPeeking: Boolean = false

    /** OverlayService 用来在气泡消失后判断自己是否该停掉。 */
    @Volatile
    var onDismissed: (() -> Unit)? = null
}

/**
 * 气泡深色浮层的统一色板（方案 B：暖曜石 + 鼠尾草青）。
 *
 * Intentional fixed floating overlay palette; does not follow system night mode.
 * CARD / CHIP / INPUT / PEEK 及按钮组色板刻意固定，与昼夜主题无关；
 * 品牌/语义色（WECHAT/ALIPAY/SUCCESS/DANGER/AI_TEAL）已收敛到 `R.color.*`
 * 成对 token，调用方经由 `ContextCompat.getColor` 解析，此处仅保留色值备查。
 */
internal object BubbleStyle {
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

    /** 拖拽关闭热态：固定深色浮层高亮，不跟随昼夜主题。 */
    const val HOT_TEXT = "#FFFFFF"
    const val HOT_BG = "#F2DC4C3E"
}

/** 为 chip 挂左侧矢量图标，替代 emoji。 */
internal fun applyChipIcon(context: Context, view: TextView, res: Int, color: String) {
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
