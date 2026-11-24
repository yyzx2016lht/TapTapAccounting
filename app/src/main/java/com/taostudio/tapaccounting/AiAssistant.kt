package com.taostudio.tapaccounting

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.view.View
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.json.JSONObject

/**
 * AI 记账悬浮面板门面 / 生命周期协调器。
 *
 * Phase 2B 深度拆分后，本类只保留公开 API、跨控制器共享状态与生命周期：
 * - [AiOverlayBubbleController]：常驻小圆、拖拽关闭区、WindowManager 增删改
 * - [AiInputDialogController]：输入面板布局绑定、状态切换、结果渲染、手势
 * - [AiAssistantImageFlowController]：图片/截屏记账路径与补充说明交互
 *
 * 所有公开方法签名、字段与拆分前完全一致，外部调用方零改动。
 */
class AiAssistant(internal val ctx: Context) {

    internal var currentDialog: AlertDialog? = null
    internal var tvThinkingLog: TextView? = null
    internal var tvRecordedTextPreview: TextView? = null
    internal var progressAiLoading: View? = null
    internal var btnExpandPreview: TextView? = null

    /** 多条账单识别完成后「一键全部入账 / 逐条确认入账」的按钮容器 */
    internal var layoutMultiRecordActions: View? = null
    internal var btnRecordAllAtOnce: TextView? = null
    internal var btnRecordOneByOne: TextView? = null
    internal var analyzeJob: Job? = null
    internal val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 待记图片记账：结果面板只提供“确认入账并合并”，不逐条编辑。 */
    internal var captureMode = false

    /** capture 模式用于在结果页显示“付款/识别合计/差额”。 */
    internal var captureExpectedTotalCents: Long? = null

    /** capture 的币种；入账强制使用它，预览也按它显示。 */
    internal var captureExpectedCurrency: String = "CNY"

    internal var lastReceiptImageUri: Uri? = null
    internal var currentHideStreamText: Boolean = false

    /** 用户点过「缩小」后，点外面/返回/失焦都只收成小圆，不彻底关闭。 */
    internal var isPinned: Boolean = false

    /** 从收起态展开前：宿主可暂时隐藏压在面板上面的普通表单。 */
    var onPanelExpanding: (() -> Unit)? = null

    /** 面板收进小圆后：closeOverlayForm=true 表示本次是用户主动收起（pin/点外面/返回）。 */
    var onPanelCollapsed: ((closeOverlayForm: Boolean) -> Unit)? = null

    /** 面板彻底关闭后：宿主恢复之前被临时隐藏的普通表单。 */
    var onPanelClosed: (() -> Unit)? = null

    /** Dialog.isCancelable() 不在公开 SDK 里，这里同步记录一份。 */
    internal var panelCancelable = true

    /** 收起期间返回的单笔结果：先挂起亮角标，点小圆回来再交给表单。 */
    internal var pendingCollapsedResult: JSONObject? = null
    internal var pendingCollapsedOnResult: ((JSONObject) -> Unit)? = null

    internal var outsideTouchDown = false

    // 外部可注入语音按钮绑定逻辑
    var voiceInputBtnSetup: ((View) -> Unit)? = null

    // 外部可注入图片选择逻辑
    var imagePicker: (() -> Unit)? = null

    internal val bubble = AiOverlayBubbleController(this)
    internal val dialog = AiInputDialogController(this)
    private val imageFlow = AiAssistantImageFlowController(this)

    companion object {
        const val MODE_INPUT = 0
        const val MODE_RECORDING = 1
        const val MODE_LOADING = 2
        const val MODE_CANCEL = 3

        /** 多账单结果里的入账方式标记：整批直接入库，不经逐条表单。 */
        const val EXTRA_BATCH_SAVE_ALL = "batch_save_all"
        /** 多账单结果里的入账方式标记：强制走逐条确认队列（忽略「多笔不弹窗」设置）。 */
        const val EXTRA_FORCE_BILL_QUEUE = "force_bill_queue"
        /** 图片记账顶层字段：画面本身是否为「一次消费的凭证」（一张小票/一个支付成功页/一个订单详情）。 */
        const val KEY_SINGLE_PAYMENT = "single_payment"
    }

    /** P1-29: 宿主销毁时取消协程，避免 scope 永不 cancel；同时移除常驻小圆。 */
    fun shutdown() {
        analyzeJob?.cancel()
        pendingCollapsedResult = null
        pendingCollapsedOnResult = null
        bubble.removeMiniBubble()
        isPinned = false
        currentDialog?.setOnDismissListener(null)
        runCatching { currentDialog?.dismiss() }
        currentDialog = null
        scope.cancel()
    }

    fun showInputPanel(
        defaultText: String? = null,
        mode: Int = MODE_INPUT,
        hideStreamText: Boolean = true,
        onResult: (JSONObject) -> Unit
    ) {
        dialog.showInputPanel(
            defaultText = defaultText,
            mode = mode,
            hideStreamText = hideStreamText,
            onResult = onResult
        )
    }

    /** 小圆或已 pin 的面板仍然存在，OverlayService 不能按 idle 退出。 */
    fun isPinnedPanelActive(): Boolean = isPinned || bubble.isActive

    /**
     * 面板收起为侧边小圆，用 hide() 保留 dialog 和输入框里的文字。
     *
     * @param closeOverlayForm 用户主动 pin/点外面/返回时为 true，顺带收起普通记账表单；
     *                         识别结果自动收起时传 false，避免把刚填好的表单关掉。
     */
    fun collapseToBubble(closeOverlayForm: Boolean = true) {
        dialog.collapseToBubble(closeOverlayForm)
    }

    /** 从小圆恢复面板；原 view 还在，文字和识别结果都不会丢。 */
    fun expandFromBubble() {
        dialog.expandFromBubble()
    }

    /** 兼容旧调用：dismiss 现在等价于彻底关闭（含小圆）。 */
    fun dismiss() = closePanel()

    /** 彻底关闭面板并移除小圆；X、ACTION_HIDE_OVERLAY、服务销毁都走这里。 */
    fun closePanel() {
        val wasActive = isPinned || bubble.isActive || currentDialog != null
        pendingCollapsedResult = null
        pendingCollapsedOnResult = null
        isPinned = false
        bubble.removeMiniBubble()
        analyzeJob?.cancel()
        analyzeJob = null
        val dialog = currentDialog
        if (dialog == null) {
            onPanelClosed?.invoke()
            if (wasActive) restartTapIfNeeded()
            return
        }
        dialog.dismiss()
        if (currentDialog === dialog) {
            // dismiss 没触发监听（窗口已失效）时兜底清理
            dialog.setOnDismissListener(null)
            currentDialog = null
            restartTapIfNeeded()
        }
        onPanelClosed?.invoke()
    }

    fun getCurrentInputText(): String {
        val dialog = currentDialog ?: return ""
        val view = dialog.findViewById<View>(android.R.id.content) ?: return ""
        val etInput = view.findViewById<EditText>(R.id.et_ai_input) ?: return ""
        return etInput.text.toString()
    }

    fun analyzeImage(imageUri: Uri, onResult: (JSONObject) -> Unit) {
        imageFlow.analyzeImage(imageUri, onResult)
    }

    /** 截屏记账入口：默认直出 JSON；开启「截屏沿用图片记账」时走图片记账流程 */
    fun analyzeScreenshot(
        imageUri: Uri,
        onResult: (JSONObject) -> Unit,
        onAbandoned: (() -> Unit)? = null
    ) {
        imageFlow.analyzeScreenshot(imageUri, onResult, onAbandoned)
    }

    fun analyzeImages(
        imageUris: List<Uri>,
        onResult: (JSONObject) -> Unit,
        onAbandoned: (() -> Unit)? = null,
        sourceKind: String = "receipt_image",
        captureMode: Boolean = false,
        expectedTotalCents: Long? = null,
        expectedCurrency: String = "CNY"
    ) {
        imageFlow.analyzeImages(
            imageUris = imageUris,
            onResult = onResult,
            onAbandoned = onAbandoned,
            sourceKind = sourceKind,
            captureMode = captureMode,
            expectedTotalCents = expectedTotalCents,
            expectedCurrency = expectedCurrency
        )
    }

    /** 屏幕旋转：小圆夹回新屏幕内，避免出屏后点不到、服务也无法按 idle 退出。 */
    fun onConfigurationChanged() {
        bubble.onConfigurationChanged()
    }

    internal fun startAnalysis(
        text: String,
        onResult: (JSONObject) -> Unit,
        visualReviewSource: String? = null,
        visualDraftText: String = ""
    ) {
        dialog.startAnalysis(text, onResult, visualReviewSource, visualDraftText)
    }

    internal fun dp(value: Int): Int =
        (value * ctx.resources.displayMetrics.density).toInt()

    internal fun stopTapIfNeeded() {
        if (!Prefs.isDoubleTapEnabled(ctx)) return
        val stopIntent = Intent(ctx, OverlayService::class.java).apply {
            action = OverlayService.ACTION_STOP_DOUBLE_TAP
        }
        try {
            OverlayService.startCompat(ctx, stopIntent)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    internal fun restartTapIfNeeded() {
        if (!Prefs.isDoubleTapEnabled(ctx)) return
        val startIntent = Intent(ctx, OverlayService::class.java).apply {
            action = OverlayService.ACTION_START_DOUBLE_TAP
        }
        try {
            OverlayService.startCompat(ctx, startIntent)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    internal fun ensureOverlayPermission(): Boolean {
        if (ctx is Activity) return true
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        if (Settings.canDrawOverlays(ctx)) return true

        Utils.toast(ctx, ctx.getString(R.string.toast_overlay_permission))
        runCatching {
            val intent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION).apply {
                data = Uri.parse("package:${ctx.packageName}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            ctx.startActivity(intent)
        }
        return false
    }
}
