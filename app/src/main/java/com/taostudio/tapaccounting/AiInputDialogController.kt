package com.taostudio.tapaccounting

import android.app.Activity
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Color
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.Window
import android.view.WindowManager
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.view.ContextThemeWrapper
import androidx.core.view.WindowCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** 面板识别过程中跨回调共享的流式 UI 状态。 */
internal class OverlayStreamUiState(
    var started: Boolean = false,
    var lastPreview: String = "",
    var lastUpdateMs: Long = 0L,
    var spinnerHidden: Boolean = false
)

/**
 * AI 输入面板的布局绑定、状态切换、结果渲染与交互手势。
 *
 * 实现从 `AiAssistant` 原样搬出；小圆窗口管理在 [AiOverlayBubbleController]，
 * 图片识别编排在 [AiAssistantImageFlowController]，本类只处理“面板里看到什么、点了会怎样”。
 */
internal class AiInputDialogController(private val host: AiAssistant) {

    companion object {
        internal const val VOICE_PLACEHOLDER_TEXT = "正在解析语音..."
    }

    // ── 显示 / 收起 ──────────────────────────────────────────

    fun showInputPanel(
        defaultText: String? = null,
        mode: Int = AiAssistant.MODE_INPUT,
        hideStreamText: Boolean = true,
        onResult: (JSONObject) -> Unit
    ) {
        if (!host.ensureOverlayPermission()) return
        host.captureMode = false
        val finalMode = mode
        host.currentHideStreamText = hideStreamText

        // 已有面板则复用：收起态先展开，绝不创建第二个面板
        val existing = host.currentDialog
        if (existing != null) {
            if (host.bubble.isActive) {
                val hadPendingResult = host.pendingCollapsedResult != null
                expandFromBubble()
                if (hadPendingResult) return
                // 如果正在后台识别或正处于多笔结果确认界面，外部若没有给具体文字，则保留当前状态不强切为 INPUT
                val isBusyOrShowingMultiActions = host.analyzeJob?.isActive == true ||
                    host.layoutMultiRecordActions?.visibility == View.VISIBLE
                if (defaultText.isNullOrEmpty() && isBusyOrShowingMultiActions) {
                    return
                }
                updatePanelState(finalMode, defaultText)
                if (finalMode == AiAssistant.MODE_LOADING && !defaultText.isNullOrEmpty() && defaultText != VOICE_PLACEHOLDER_TEXT) {
                    startAnalysis(defaultText, onResult)
                }
                return
            }
            if (existing.isShowing) {
                updatePanelState(finalMode, defaultText)
                if (finalMode == AiAssistant.MODE_LOADING && !defaultText.isNullOrEmpty() && defaultText != VOICE_PLACEHOLDER_TEXT) {
                    startAnalysis(defaultText, onResult)
                }
                return
            }
            // show 失败等原因留下的失效引用：清掉再重建
            existing.setOnDismissListener(null)
            runCatching { existing.dismiss() }
            host.currentDialog = null
        }

        host.stopTapIfNeeded()

        val (dialog, view) = createDialog(cancelable = true)
        host.currentDialog = dialog

        val btnClose = view.findViewById<View>(R.id.btn_close)
        val btnIdentify = view.findViewById<View>(R.id.btn_dialog_identify)
        val etInput = view.findViewById<EditText>(R.id.et_ai_input)

        disableSelectionActionModeIfService(etInput)

        host.tvThinkingLog = view.findViewById(R.id.tv_thinking_log)
        host.tvRecordedTextPreview = view.findViewById(R.id.tv_recorded_text_preview)
        host.progressAiLoading = view.findViewById(R.id.progress_ai_loading)
        host.btnExpandPreview = view.findViewById(R.id.btn_expand_preview)
        host.layoutMultiRecordActions = view.findViewById(R.id.layout_multi_record_actions)
        host.btnRecordAllAtOnce = view.findViewById(R.id.btn_record_all_at_once)
        host.btnRecordOneByOne = view.findViewById(R.id.btn_record_one_by_one)

        btnClose.setOnClickListener { host.dismiss() }

        view.findViewById<View>(R.id.btn_dialog_voice)?.let { host.voiceInputBtnSetup?.invoke(it) }

        btnIdentify.setOnClickListener {
            val text = etInput.text.toString().trim()
            if (text.isEmpty()) {
                Utils.toast(host.ctx, host.ctx.getString(R.string.toast_input_content))
                return@setOnClickListener
            }
            updatePanelState(AiAssistant.MODE_LOADING, host.ctx.getString(R.string.analyzing_semantic))
            startAnalysis(text, onResult)
        }

        updatePanelState(finalMode, defaultText)
        if (finalMode == AiAssistant.MODE_INPUT && !defaultText.isNullOrEmpty() && defaultText != VOICE_PLACEHOLDER_TEXT) {
            etInput.setText(defaultText)
            etInput.setSelection(defaultText.length)
        } else if (finalMode == AiAssistant.MODE_LOADING && !defaultText.isNullOrEmpty() && defaultText != VOICE_PLACEHOLDER_TEXT) {
            startAnalysis(defaultText, onResult)
        }
    }

    /**
     * 面板收起为侧边小圆，用 hide() 保留 dialog 和输入框里的文字。
     *
     * @param closeOverlayForm 用户主动 pin/点外面/返回时为 true，顺带收起普通记账表单；
     *                         识别结果自动收起时传 false，避免把刚填好的表单关掉。
     */
    fun collapseToBubble(closeOverlayForm: Boolean = true) {
        val dialog = host.currentDialog ?: return
        if (!host.bubble.canUseFloatingBubble()) return
        host.isPinned = true
        hideIme(dialog)
        if (dialog.isShowing) {
            runCatching { dialog.hide() }
        }
        if (!host.bubble.showMiniBubble()) {
            runCatching { dialog.show() }
            return
        }
        host.onPanelCollapsed?.invoke(closeOverlayForm)
    }

    /** 从小圆恢复面板；原 view 还在，文字和识别结果都不会丢。 */
    fun expandFromBubble() {
        val dialog = host.currentDialog
        host.bubble.removeMiniBubble()
        if (dialog == null) {
            host.isPinned = false
            return
        }
        try {
            // hide() 只把 decor 置为 GONE，show() 会重新置为 VISIBLE
            dialog.show()
        } catch (e: Exception) {
            Logger.e(host.ctx, "AiAssistant", "expandFromBubble failed: ${e.message}")
            dialog.setOnDismissListener(null)
            runCatching { dialog.dismiss() }
            host.currentDialog = null
            host.isPinned = false
            return
        }
        // 面板恢复可见后再隐藏表单，保证面板不会压在 INVISIBLE 的表单下面
        host.onPanelExpanding?.invoke()
        val pendingResult = host.pendingCollapsedResult
        if (pendingResult != null) {
            val callback = host.pendingCollapsedOnResult
            host.pendingCollapsedResult = null
            host.pendingCollapsedOnResult = null
            callback?.invoke(pendingResult)
            // 结果交给表单后重新收回小圆，保持连续记账
            finishAfterResult(notifyBadge = false)
            return
        }
        val inputLayout = dialog.findViewById<View>(R.id.layout_input)
        if (inputLayout?.visibility == View.VISIBLE) {
            dialog.findViewById<EditText>(R.id.et_ai_input)?.requestFocus()
        }
    }

    /** 收起期间拿到的结果先存起来，避免在面板背后弹出记账表单。 */
    fun holdResultForCollapsedPanel(result: JSONObject, onResult: (JSONObject) -> Unit) {
        host.pendingCollapsedResult = result
        host.pendingCollapsedOnResult = onResult
        host.bubble.showBubbleBadge()
    }

    // ── 面板状态 ─────────────────────────────────────────────

    fun updatePanelState(mode: Int, text: String? = null) {
        val dialog = host.currentDialog ?: return
        val view = dialog.findViewById<View>(android.R.id.content) ?: return

        val layoutInput = view.findViewById<View>(R.id.layout_input)
        val layoutLoading = view.findViewById<View>(R.id.layout_loading)
        val layoutResult = view.findViewById<View>(R.id.layout_result)
        val btnClose = view.findViewById<View>(R.id.btn_close)
        val btnPin = view.findViewById<View>(R.id.btn_pin)

        when (mode) {
            AiAssistant.MODE_INPUT -> {
                layoutInput.visibility = View.VISIBLE
                layoutLoading.visibility = View.GONE
                layoutResult.visibility = View.GONE
                dialog.setCancelable(true)
                btnClose.visibility = View.VISIBLE
                if (!text.isNullOrEmpty() && text != VOICE_PLACEHOLDER_TEXT) {
                    val etInput = layoutInput.findViewById<EditText>(R.id.et_ai_input)
                    etInput?.setText(text)
                    etInput?.setSelection(text.length)
                }
            }

            AiAssistant.MODE_RECORDING -> {
                layoutInput.visibility = View.GONE
                layoutLoading.visibility = View.VISIBLE
                layoutResult.visibility = View.GONE
                host.tvThinkingLog?.text = if (!text.isNullOrEmpty()) host.ctx.getString(R.string.listening_to, text) else host.ctx.getString(R.string.listening)
                host.tvThinkingLog?.setTextColor(host.ctx.getColor(R.color.ai_accent))
                host.tvRecordedTextPreview?.visibility = View.GONE
                host.progressAiLoading?.visibility = View.VISIBLE
                host.btnExpandPreview?.visibility = View.GONE
                host.layoutMultiRecordActions?.visibility = View.GONE
                // 录制/识别等待态也留一个可见的取消入口：手势卡住时不至于被锁死。
                dialog.setCancelable(true)
                btnClose.visibility = View.VISIBLE
            }

            AiAssistant.MODE_CANCEL -> {
                layoutInput.visibility = View.GONE
                layoutLoading.visibility = View.VISIBLE
                layoutResult.visibility = View.GONE
                host.tvThinkingLog?.text = host.ctx.getString(R.string.release_to_cancel_overlay)
                host.tvThinkingLog?.setTextColor(host.ctx.getColor(R.color.danger_color))
                host.tvRecordedTextPreview?.visibility = View.GONE
                host.progressAiLoading?.visibility = View.VISIBLE
                host.btnExpandPreview?.visibility = View.GONE
                host.layoutMultiRecordActions?.visibility = View.GONE
                dialog.setCancelable(false)
                btnClose.visibility = View.GONE
            }

            AiAssistant.MODE_LOADING -> {
                layoutInput.visibility = View.GONE
                layoutLoading.visibility = View.VISIBLE
                layoutResult.visibility = View.GONE
                host.tvThinkingLog?.setTextColor(host.ctx.getColor(R.color.ai_accent))
                host.tvThinkingLog?.text = text ?: host.ctx.getString(R.string.processing)
                host.tvRecordedTextPreview?.visibility = View.GONE
                host.progressAiLoading?.visibility = View.VISIBLE
                host.btnExpandPreview?.visibility = View.GONE
                host.layoutMultiRecordActions?.visibility = View.GONE
                dialog.setCancelable(true)
                btnClose.visibility = View.VISIBLE
            }
        }
        host.panelCancelable = mode == AiAssistant.MODE_INPUT || mode == AiAssistant.MODE_LOADING
        // 语音录制中不提供收起入口，避免录音状态被挂到小圆上
        btnPin?.visibility =
            if (host.bubble.canUseFloatingBubble() && mode != AiAssistant.MODE_RECORDING && mode != AiAssistant.MODE_CANCEL) View.VISIBLE else View.GONE
    }

    fun updateLoadingText(text: String) {
        host.tvThinkingLog?.let { label ->
            if (label.text?.toString() != text) {
                label.text = text
            }
        }
    }

    fun updateLoadingPreview(text: String?) {
        host.tvRecordedTextPreview?.let { preview ->
            if (text.isNullOrBlank()) {
                preview.visibility = View.GONE
                preview.text = ""
            } else {
                preview.visibility = View.VISIBLE
                preview.background = null
                preview.gravity = Gravity.CENTER
                preview.setTextColor(host.ctx.getColor(R.color.ai_accent))
                if (preview.text?.toString() != text) {
                    preview.text = text
                }
            }
        }
    }

    private fun overlayHiddenStreamStatus(): String =
        host.ctx.getString(R.string.overlay_hidden_stream_status)

    fun buildOverlayStreamingPreview(raw: String, previous: String): String? {
        val result = StreamingBillPreview.formatOverlayPreview(raw, previous) { remark, category, amount, currency ->
            formatOverlayBillPreviewLine(remark, category, amount, currency)
        }
        Logger.d(host.ctx, "StreamPreview", "buildOverlay: rawLen=${raw.length}, result=${result?.take(80)}")
        return result
    }

    fun applyOverlayStreamProgress(
        status: String,
        streamedRaw: StringBuilder,
        streamState: OverlayStreamUiState
    ) {
        if (status.startsWith("AI_STREAM_TEXT::")) {
            val delta = status.removePrefix("AI_STREAM_TEXT::")
            if (delta.isBlank()) return
            streamState.started = true
            streamedRaw.append(delta)
            Logger.d(host.ctx, "StreamPreview", "rawLen=${streamedRaw.length}, delta=${delta.take(30)}")
            val candidate = buildOverlayStreamingPreview(streamedRaw.toString(), streamState.lastPreview) ?: return
            if (!StreamingBillPreview.shouldUpdateUi(streamState.lastPreview, candidate, streamState.lastUpdateMs)) {
                return
            }
            streamState.lastPreview = candidate
            streamState.lastUpdateMs = android.os.SystemClock.elapsedRealtime()
            updateLoadingText(host.ctx.getString(R.string.organizing_bills))
            updateLoadingPreview(candidate)
            if (!streamState.spinnerHidden) {
                host.progressAiLoading?.visibility = View.GONE
                streamState.spinnerHidden = true
            }
            return
        }
        if (!StreamingBillPreview.shouldApplyNonStreamProgress(streamState.started)) return
        updateLoadingText(status)
    }

    fun bindLoadingPanelViews(view: View) {
        host.tvThinkingLog = view.findViewById(R.id.tv_thinking_log)
        host.tvRecordedTextPreview = view.findViewById(R.id.tv_recorded_text_preview)
        host.progressAiLoading = view.findViewById(R.id.progress_ai_loading)
        host.btnExpandPreview = view.findViewById(R.id.btn_expand_preview)
        host.layoutMultiRecordActions = view.findViewById(R.id.layout_multi_record_actions)
        host.btnRecordAllAtOnce = view.findViewById(R.id.btn_record_all_at_once)
        host.btnRecordOneByOne = view.findViewById(R.id.btn_record_one_by_one)
    }

    // ── 结果渲染 ─────────────────────────────────────────────

    fun presentAccountingResult(
        result: JSONObject,
        sourceText: String,
        onResult: (JSONObject) -> Unit
    ) {
        if (host.captureMode) {
            presentCaptureAccountingResult(result, onResult)
            return
        }
        if (result.has("bills")) {
            val bills = result.getJSONArray("bills")
            for (i in 0 until bills.length()) {
                bills.getJSONObject(i).put("original_text_from_user", sourceText)
            }
            if (bills.length() == 1) {
                val bill = bills.getJSONObject(0)
                if (host.bubble.isActive) {
                    holdResultForCollapsedPanel(bill, onResult)
                    return
                }
                // 先回调再收尾，避免收尾时把「未进入记账」当成放弃而删截屏
                onResult(bill)
                finishAfterResult()
                return
            }
            updateLoadingText(host.ctx.getString(R.string.recognition_complete_count, bills.length()))
            host.progressAiLoading?.visibility = View.GONE
            updateLoadingPreview(formatOverlayFinalBillPreview(bills))
            host.btnExpandPreview?.apply {
                visibility = if (bills.length() > 8) View.VISIBLE else View.GONE
                text = host.ctx.getString(R.string.expand_all)
                var expanded = false
                setOnClickListener {
                    expanded = !expanded
                    updateLoadingPreview(formatOverlayFinalBillPreview(bills, expanded))
                    text = if (expanded) host.ctx.getString(R.string.collapse) else host.ctx.getString(R.string.expand_all)
                }
            }
            host.layoutMultiRecordActions?.visibility = View.VISIBLE
            host.btnRecordAllAtOnce?.text = host.ctx.getString(R.string.record_all_at_once)
            host.btnRecordAllAtOnce?.setOnClickListener {
                // 整批直存；落库后由表单侧按图片来源判断要不要问一次「是否合并」
                result.put(AiAssistant.EXTRA_BATCH_SAVE_ALL, true)
                onResult(result)
                finishAfterResult(notifyBadge = false)
            }
            host.btnRecordOneByOne?.visibility = View.VISIBLE
            host.btnRecordOneByOne?.setOnClickListener {
                // 逐条走记账表单确认
                result.put(AiAssistant.EXTRA_FORCE_BILL_QUEUE, true)
                onResult(result)
                finishAfterResult(notifyBadge = false)
            }
            // 多笔结果需要用户选入账方式，收起时只亮角标，点小圆再回来操作
            if (host.bubble.isActive) host.bubble.showBubbleBadge()
        } else {
            result.put("original_text_from_user", sourceText)
            if (host.bubble.isActive) {
                holdResultForCollapsedPanel(result, onResult)
                return
            }
            onResult(result)
            finishAfterResult()
        }
    }

    /**
     * 待记图片记账的结果页：只展示识别明细和一个「确认入账并合并」按钮。
     *
     * 不提供整批直存/逐条确认；取消（X/点外面/返回）只关闭面板，待记仍为 PENDING。
     */
    private fun presentCaptureAccountingResult(
        result: JSONObject,
        onResult: (JSONObject) -> Unit
    ) {
        val bills = result.optJSONArray("bills") ?: JSONArray().put(result)
        if (bills.length() == 0) {
            Utils.toast(host.ctx, "没有从图片识别到可入账的明细")
            host.dismiss()
            return
        }
        // 预览也按 capture 的币种显示，避免 AI 输出的币种与最终入账不一致。
        for (i in 0 until bills.length()) {
            bills.optJSONObject(i)?.put("currency", host.captureExpectedCurrency)
        }
        host.progressAiLoading?.visibility = View.GONE
        updateLoadingText(host.ctx.getString(R.string.recognized_bills_count, bills.length()))
        updateLoadingPreview(
            buildList {
                captureTotalPreviewLine(bills)?.let { add(it) }
                add(formatOverlayFinalBillPreview(bills))
            }.joinToString("\n")
        )
        host.btnExpandPreview?.apply {
            visibility = if (bills.length() > 8) View.VISIBLE else View.GONE
            text = host.ctx.getString(R.string.expand_all)
            var expanded = false
            setOnClickListener {
                expanded = !expanded
                updateLoadingPreview(
                    buildList {
                        captureTotalPreviewLine(bills)?.let { add(it) }
                        add(formatOverlayFinalBillPreview(bills, expanded))
                    }.joinToString("\n")
                )
                text = if (expanded) {
                    host.ctx.getString(R.string.collapse)
                } else {
                    host.ctx.getString(R.string.expand_all)
                }
            }
        }
        val isExceeded = (captureTotalDiffCents(bills) ?: 0L) < 0L
        host.layoutMultiRecordActions?.visibility = View.VISIBLE
        host.btnRecordOneByOne?.visibility = View.GONE
        host.btnRecordAllAtOnce?.apply {
            text = host.ctx.getString(R.string.confirm_and_merge)
            isEnabled = !isExceeded
            alpha = if (isExceeded) 0.45f else 1f
            setOnClickListener {
                if (isExceeded) {
                    Utils.toast(host.ctx, "识别合计超出待记付款金额，无法入账")
                    return@setOnClickListener
                }
                onResult(result)
                finishAfterResult(notifyBadge = false)
            }
        }
        if (host.bubble.isActive) host.bubble.showBubbleBadge()
    }

    private fun captureTotalDiffCents(bills: JSONArray): Long? =
        BillPreviewFormatter.captureTotalDiffCents(bills, host.captureExpectedTotalCents)

    /** capture 模式的结果页顶部：付款 / 识别合计 / 差额（补“其他”或超出拒绝）。 */
    private fun captureTotalPreviewLine(bills: JSONArray): String? =
        BillPreviewFormatter.captureTotalPreviewLine(bills, host.captureExpectedTotalCents, host.captureExpectedCurrency)

    private fun formatOverlayFinalBillPreview(bills: JSONArray, expanded: Boolean = false): String =
        BillPreviewFormatter.formatOverlayFinalBillPreview(
            bills = bills,
            expanded = expanded,
            unnamedBillText = host.ctx.getString(R.string.unnamed_bill),
            recognizingText = host.ctx.getString(R.string.category_recognizing),
            recognizedCountText = { count -> host.ctx.getString(R.string.recognized_bills_count, count) }
        )

    private fun formatOverlayBillPreviewLine(
        remark: String,
        category: String,
        amount: Double?,
        currency: String
    ): String = BillPreviewFormatter.formatOverlayBillPreviewLine(
        remark = remark,
        category = category,
        amount = amount,
        currency = currency,
        recognizingText = host.ctx.getString(R.string.category_recognizing)
    )

    private fun formatMoneyWithSymbol(amount: Double, currency: String): String =
        BillPreviewFormatter.formatMoneyWithSymbol(amount, currency)

    // ── 文本识别流程 ─────────────────────────────────────────

    fun startAnalysis(
        text: String,
        onResult: (JSONObject) -> Unit,
        visualReviewSource: String? = null,
        visualDraftText: String = ""
    ) {
        Logger.d(host.ctx, "StreamPreview", "startAnalysis called, text=${text.take(50)}, hideStream=${host.currentHideStreamText}")
        host.analyzeJob?.cancel()
        host.pendingCollapsedResult = null
        host.pendingCollapsedOnResult = null
        val hideStream = host.currentHideStreamText
        host.analyzeJob = host.scope.launch {
            try {
                val streamState = OverlayStreamUiState()
                val streamedRaw = StringBuilder()
                val result = AIService.analyzeAccounting(host.ctx, text, onProgress = { status ->
                    Handler(Looper.getMainLooper()).post {
                        if (host.currentDialog?.isShowing == true) {
                            if (hideStream) {
                                if (status.startsWith("AI_STREAM_TEXT::")) {
                                    applyOverlayStreamProgress(status, streamedRaw, streamState)
                                } else if (!streamState.started) {
                                    updateLoadingText(overlayHiddenStreamStatus())
                                }
                            } else {
                                updateLoadingText(status)
                            }
                        }
                    }
                })
                withContext(Dispatchers.Main) {
                    if (result == null) {
                        Utils.toast(host.ctx, host.ctx.getString(R.string.toast_parse_failed))
                        updatePanelState(AiAssistant.MODE_INPUT, text)
                        return@withContext
                    }

                    if (visualReviewSource != null) {
                        AIService.markVisualAccountingReviewDraft(
                            root = result,
                            sourceKind = visualReviewSource,
                            naturalSummary = visualDraftText.ifBlank { text },
                            includePaymentMethod = Prefs.isAssetFeatureEnabled(host.ctx)
                        )
                    }

                    if (result.has("bills")) {
                        val bills = result.getJSONArray("bills")
                        for (i in 0 until bills.length()) {
                            bills.getJSONObject(i).put("original_text_from_user", text)
                        }
                        presentAccountingResult(result, text, onResult)
                    } else {
                        result.put("original_text_from_user", text)
                        if (host.bubble.isActive) {
                            holdResultForCollapsedPanel(result, onResult)
                        } else {
                            finishAfterResult()
                            onResult(result)
                        }
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                withContext(Dispatchers.Main) {
                    Utils.toast(host.ctx, host.ctx.getString(R.string.toast_canceled))
                }
            } catch (e: Exception) {
                e.printStackTrace()
                withContext(Dispatchers.Main) {
                    Utils.toast(host.ctx, host.ctx.getString(R.string.toast_ai_request_failed))
                    updatePanelState(AiAssistant.MODE_INPUT, text)
                }
            }
        }
    }

    /** 兼容旧结果页：逐条结果展示（当前主流程走流式预览，保留以防回归）。 */
    private fun showResult(result: JSONObject, onResult: (JSONObject) -> Unit) {
        val dialog = host.currentDialog ?: return
        val view = dialog.findViewById<View>(android.R.id.content) ?: return

        val layoutLoading = view.findViewById<View>(R.id.layout_loading)
        val layoutResult = view.findViewById<View>(R.id.layout_result)
        val btnClose = view.findViewById<View>(R.id.btn_close)

        val tvResTime = view.findViewById<TextView>(R.id.tv_res_time)
        val tvResMoney = view.findViewById<TextView>(R.id.tv_res_money)
        val tvResCate = view.findViewById<TextView>(R.id.tv_res_cate)
        val tvResSummary = view.findViewById<TextView>(R.id.tv_res_summary)
        val tvResAsset = view.findViewById<TextView>(R.id.tv_res_asset)
        val btnConfirm = view.findViewById<View>(R.id.btn_confirm_fill)
        val assetFeatureEnabled = Prefs.isAssetFeatureEnabled(host.ctx)

        if (result.has("bills")) {
            val bills = result.getJSONArray("bills")
            val count = bills.length()

            tvResMoney.text = host.ctx.getString(R.string.recognition_complete_count, count)
            tvResMoney.setTextColor(androidx.core.content.ContextCompat.getColor(host.ctx, R.color.ai_accent))

            if (count > 0) {
                val first = bills.getJSONObject(0)
                val firstAmt = first.optDouble("amount", 0.0)
                val firstCat = formatCategoryDisplay(first.optString("category_name", ""))
                val firstRemark = first.optString("remarks", first.optString("remark", "")).ifBlank { host.ctx.getString(R.string.remark_not_filled) }
                tvResCate.text = host.ctx.getString(R.string.first_category_label, firstCat.ifBlank { host.ctx.getString(R.string.pending_confirm) })
                tvResSummary.text = buildMultiBillSummary(bills, firstAmt, firstRemark)
                if (assetFeatureEnabled) {
                    tvResAsset.visibility = View.VISIBLE
                    tvResAsset.text = buildMultiBillAssetSummary(bills)
                } else {
                    tvResAsset.visibility = View.GONE
                }
            } else {
                tvResCate.text = host.ctx.getString(R.string.recognition_pending_confirm)
                tvResSummary.text = host.ctx.getString(R.string.confirm_to_continue)
                tvResAsset.visibility = View.GONE
            }
            tvResTime.visibility = View.GONE
        } else {
            val type = result.optInt("type", 0)
            val amt = result.optDouble("amount", 0.0)

            tvResMoney.text = when (type) {
                1 -> "+$amt"
                2, 3 -> "$amt"
                else -> "-$amt"
            }
            tvResMoney.setTextColor(
                androidx.core.content.ContextCompat.getColor(
                    host.ctx,
                    when (type) {
                        1 -> R.color.income_color
                        2, 3 -> R.color.brand_primary
                        else -> R.color.expense_color
                    }
                )
            )

            val timeStr = result.optString("time", "")
            tvResTime.text = if (timeStr.isNotEmpty()) host.ctx.getString(R.string.time_label, timeStr) else host.ctx.getString(R.string.time_now)
            tvResTime.visibility = View.VISIBLE
            val remark = result.optString("remarks", result.optString("remark", "")).ifBlank { host.ctx.getString(R.string.remark_not_filled) }

            when (type) {
                2 -> {
                    tvResCate.text = host.ctx.getString(R.string.transfer_to_account_label, result.optString("to_asset_name", "--"))
                    tvResSummary.text = remark
                    tvResAsset.visibility = View.VISIBLE
                    tvResAsset.text = host.ctx.getString(R.string.from_account) + ": ${result.optString("asset_name", "--")}"
                }

                3 -> {
                    tvResCate.text = host.ctx.getString(R.string.repay_to_label, result.optString("to_asset_name", "--"))
                    tvResSummary.text = remark
                    tvResAsset.visibility = View.VISIBLE
                    tvResAsset.text = host.ctx.getString(R.string.payer_label, result.optString("asset_name", "--"))
                }

                else -> {
                    val cat = formatCategoryDisplay(result.optString("category_name", ""))
                    tvResCate.text = host.ctx.getString(R.string.category_label_fmt, cat.ifBlank { host.ctx.getString(R.string.pending_confirm) })
                    tvResSummary.text = remark
                    if (assetFeatureEnabled) {
                        val assetName = result.optString("asset_name", "")
                        tvResAsset.visibility = View.VISIBLE
                        tvResAsset.text = host.ctx.getString(R.string.account_label_fmt, if (assetName.isEmpty()) host.ctx.getString(R.string.not_recognized) else assetName)
                    } else {
                        tvResAsset.visibility = View.GONE
                    }
                }
            }
        }

        layoutLoading.visibility = View.GONE
        layoutResult.visibility = View.VISIBLE
        dialog.setCancelable(true)
        host.panelCancelable = true
        btnClose.visibility = View.VISIBLE

        btnConfirm.setOnClickListener {
            host.dismiss()
            onResult(result)
        }
    }

    private fun formatCategoryDisplay(raw: String): String {
        return raw
            .replace("/::/", " - ")
            .replace("/:::/", " - ")
            .replace("::", " - ")
            .trim()
    }

    private fun buildMultiBillSummary(bills: JSONArray, firstAmount: Double, firstRemark: String): String =
        BillPreviewFormatter.buildMultiBillSummary(
            bills = bills,
            firstAmount = firstAmount,
            firstRemark = firstRemark,
            firstBillLine = { remark, amountText -> host.ctx.getString(R.string.first_bill_preview, remark, amountText) },
            remainingHint = { count -> host.ctx.getString(R.string.remaining_bills_hint, count) }
        )

    private fun buildMultiBillAssetSummary(bills: JSONArray): String =
        BillPreviewFormatter.buildMultiBillAssetSummary(
            bills = bills,
            transferLabel = { assets, targets -> host.ctx.getString(R.string.account_transfer_label, assets, targets) },
            accountLabel = { assets -> host.ctx.getString(R.string.account_label_fmt, assets) },
            emptyText = host.ctx.getString(R.string.confirm_then_process)
        )

    /** 识别结果已交付：pin 过的收成小圆方便继续记，未 pin 的维持原来的关闭行为。 */
    fun finishAfterResult(notifyBadge: Boolean = true) {
        if (!host.isPinned) {
            host.dismiss()
            return
        }
        collapseToBubble(closeOverlayForm = false)
        resetPanelForNextEntry()
        if (notifyBadge) host.bubble.showBubbleBadge()
    }

    /** 单笔结果已交出去，输入框清空，下一次点小圆就是新的记账。 */
    private fun resetPanelForNextEntry() {
        updatePanelState(AiAssistant.MODE_INPUT)
        host.currentDialog?.findViewById<EditText>(R.id.et_ai_input)?.setText("")
        host.tvRecordedTextPreview?.visibility = View.GONE
        host.btnExpandPreview?.visibility = View.GONE
        host.layoutMultiRecordActions?.visibility = View.GONE
    }

    // ── 面板手势 ─────────────────────────────────────────────

    private fun installPanelDragGrabber(dialog: AlertDialog, content: View) {
        val grabber = content.findViewById<View>(R.id.ai_panel_grabber) ?: return
        if (!host.bubble.canUseFloatingBubble()) {
            // Activity 内没有悬浮窗权限/走普通对话框时，不提供「收成小圈」手势。
            grabber.visibility = View.GONE
            return
        }
        val win = dialog.window ?: return
        var downY = 0f
        var baseY = 0
        var armed = false
        var tracker: VelocityTracker? = null
        grabber.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downY = event.rawY
                    baseY = win.attributes?.y ?: 0
                    armed = false
                    tracker?.recycle()
                    tracker = VelocityTracker.obtain().also { it.addMovement(event) }
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    tracker?.addMovement(event)
                    val dy = (event.rawY - downY).coerceAtLeast(0f)
                    // 过 64dp 后只走 45% 位移，像拉皮筋。
                    val over = (dy - host.dp(64)).coerceAtLeast(0f)
                    val shown = dy - over * 0.55f
                    moveDialogWindow(win, (baseY - shown.toInt()).coerceAtLeast(0))
                    content.alpha = (1f - shown / (baseY.coerceAtLeast(host.dp(140)) * 1.1f))
                        .coerceIn(0.6f, 1f)
                    val nextArmed = dy >= host.dp(56)
                    if (nextArmed != armed) {
                        armed = nextArmed
                        grabber.performHapticFeedback(
                            if (armed) HapticFeedbackConstants.LONG_PRESS
                            else HapticFeedbackConstants.CONTEXT_CLICK,
                        )
                    }
                    true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val t = tracker
                    tracker = null
                    t?.addMovement(event)
                    t?.computeCurrentVelocity(1000)
                    val vy = t?.yVelocity ?: 0f
                    t?.recycle()
                    val dy = event.rawY - downY
                    val collapse = event.actionMasked == MotionEvent.ACTION_UP &&
                        (dy > host.dp(56) || (vy > host.dp(1100) && dy > host.dp(24)))
                    if (collapse) {
                        animateDialogCollapse(content, win, baseY)
                    } else {
                        animateDialogY(win, baseY)
                        content.animate().alpha(1f).setDuration(160L).start()
                    }
                    true
                }

                else -> false
            }
        }
    }

    private fun moveDialogWindow(win: Window, y: Int) {
        val attrs = win.attributes ?: return
        attrs.y = y
        runCatching { win.attributes = attrs }
    }

    private fun animateDialogY(win: Window, targetY: Int) {
        val start = win.attributes?.y ?: return
        ValueAnimator.ofInt(start, targetY).apply {
            duration = 180L
            interpolator = DecelerateInterpolator()
            addUpdateListener { moveDialogWindow(win, it.animatedValue as Int) }
            start()
        }
    }

    private fun animateDialogCollapse(content: View, win: Window, restoreY: Int) {
        val start = win.attributes?.y ?: restoreY
        val anim = ValueAnimator.ofInt(start, 0)
        anim.duration = 160L
        anim.interpolator = AccelerateInterpolator()
        anim.addUpdateListener { moveDialogWindow(win, it.animatedValue as Int) }
        anim.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                // 先复位窗口和透明度，下次展开还回到原来的位置。
                moveDialogWindow(win, restoreY)
                content.alpha = 1f
                collapseToBubble()
            }
        })
        content.animate().alpha(0.35f).setDuration(160L).start()
        anim.start()
    }

    private fun hideIme(dialog: AlertDialog) {
        val token = dialog.window?.decorView?.windowToken ?: return
        val imm = host.ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        runCatching { imm.hideSoftInputFromWindow(token, 0) }
    }

    // ── 对话框创建与外部触摸 ─────────────────────────────────

    fun createDialog(cancelable: Boolean): Pair<AlertDialog, View> {
        val themeContext = ContextThemeWrapper(host.ctx, R.style.Theme_TapAccounting)
        val view = LayoutInflater.from(themeContext).inflate(R.layout.layout_dialog_ai_input, null)

        // 任何新建面板都从「未 pin、无小圆」开始，避免旧小圆和新面板同屏
        host.pendingCollapsedResult = null
        host.pendingCollapsedOnResult = null
        host.bubble.removeMiniBubble()
        host.isPinned = false
        host.panelCancelable = cancelable

        val dialog = AlertDialog.Builder(themeContext)
            .setView(view)
            .setCancelable(cancelable)
            .create()
        // 点外面完全由 handleDialogTouch 接管：pin 时收小圆，未 pin 时才关闭
        dialog.setCanceledOnTouchOutside(false)

        installDialogDismissHandler(dialog)

        view.findViewById<View>(R.id.btn_pin)?.apply {
            visibility = if (host.bubble.canUseFloatingBubble()) View.VISIBLE else View.GONE
            setOnClickListener { collapseToBubble() }
        }
        // 返回键：pin 过就收小圆，否则交回系统按 cancelable 处理
        dialog.setOnKeyListener { _, keyCode, event -> handleDialogKey(keyCode, event) }

        dialog.window?.apply {
            val useOverlayWindow =
                host.ctx !is Activity &&
                    (Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(host.ctx))
            if (useOverlayWindow) {
                setType(
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                    } else {
                        WindowManager.LayoutParams.TYPE_PHONE
                    }
                )
            }
            setBackgroundDrawableResource(android.R.color.transparent)
            WindowCompat.setDecorFitsSystemWindows(this, false)
            setWindowAnimations(R.style.Animation_TapAccounting_DialogSoft)
            setDimAmount(0.34f)
            setGravity(Gravity.CENTER_HORIZONTAL or Gravity.BOTTOM)
            attributes.y = (72 * host.ctx.resources.displayMetrics.density).toInt() + navigationBarHeight()
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }

        try {
            dialog.show()
        } catch (_: WindowManager.BadTokenException) {
            return dialog to view
        } catch (_: IllegalStateException) {
            return dialog to view
        }
        dialog.window?.let { win ->
            val dm = host.ctx.resources.displayMetrics
            val maxCardWidth = (360 * dm.density).toInt()
            val widthPx = kotlin.math.min((dm.widthPixels * 0.9f).toInt(), maxCardWidth)
            win.setLayout(widthPx, WindowManager.LayoutParams.WRAP_CONTENT)
        }
        // 点外面：只在这里统一判定，键盘弹出/收起引起的窗口变化不参与
        dialog.window?.decorView?.setOnTouchListener { decor, event -> handleDialogTouch(decor, event) }
        // 窗口已经 show，grabber 才能拿到有效的 attributes。
        installPanelDragGrabber(dialog, view)

        return dialog to view
    }

    private fun handleDialogKey(keyCode: Int, event: android.view.KeyEvent): Boolean {
        if (keyCode != android.view.KeyEvent.KEYCODE_BACK) return false
        // 未 pin 时把返回键交回系统，保持原来的关闭行为
        if (!host.isPinned) return false
        if (event.action == android.view.KeyEvent.ACTION_UP && !host.bubble.isActive) {
            collapseToBubble()
        }
        // DOWN/UP 都吃掉，避免按键分发状态残留
        return true
    }

    /**
     * 面板外点击判定。
     *
     * 不监听窗口焦点：输入法弹出/收起同样会改变窗口大小和焦点，
     * 只有真正的窗外触摸（ACTION_OUTSIDE 或落在 decor 外的 DOWN）才收起/关闭。
     */
    private fun handleDialogTouch(view: View, event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_OUTSIDE -> {
                onPanelOutsideTouch()
                return true
            }

            MotionEvent.ACTION_DOWN -> {
                host.outsideTouchDown = !isPointInside(view, event.x, event.y)
                return host.outsideTouchDown
            }

            MotionEvent.ACTION_MOVE -> return host.outsideTouchDown

            MotionEvent.ACTION_UP -> {
                val wasOutside = host.outsideTouchDown
                host.outsideTouchDown = false
                if (wasOutside) {
                    onPanelOutsideTouch()
                    return true
                }
                return false
            }

            MotionEvent.ACTION_CANCEL -> {
                host.outsideTouchDown = false
                return false
            }
        }
        return false
    }

    private fun isPointInside(view: View, x: Float, y: Float): Boolean {
        if (view.width <= 0 || view.height <= 0) return true
        return x >= 0f && y >= 0f && x <= view.width && y <= view.height
    }

    private fun onPanelOutsideTouch() {
        if (host.bubble.isActive) return
        val dialog = host.currentDialog ?: return
        if (host.isPinned) {
            collapseToBubble()
        } else if (host.panelCancelable && dialog.isShowing) {
            host.dismiss()
        }
    }

    private fun navigationBarHeight(): Int {
        val res = host.ctx.resources
        val id = res.getIdentifier("navigation_bar_height", "dimen", "android")
        return if (id > 0) res.getDimensionPixelSize(id) else 0
    }

    /** 统一 dismiss：业务回调 + 移除小圆 + 恢复双击悬浮 + 清空引用（后设的会覆盖 createDialog 默认）。 */
    fun installDialogDismissHandler(dialog: AlertDialog, onDismiss: (() -> Unit)? = null) {
        dialog.setOnDismissListener {
            onDismiss?.invoke()
            host.pendingCollapsedResult = null
            host.pendingCollapsedOnResult = null
            host.bubble.removeMiniBubble()
            host.isPinned = false
            host.restartTapIfNeeded()
            host.currentDialog = null
            host.onPanelClosed?.invoke()
        }
    }

    fun disableSelectionActionModeIfService(etInput: EditText?) {
        if (host.ctx is Activity || etInput == null) return
        val blankCallback = object : android.view.ActionMode.Callback {
            override fun onCreateActionMode(
                mode: android.view.ActionMode?,
                menu: android.view.Menu?
            ): Boolean = false

            override fun onPrepareActionMode(
                mode: android.view.ActionMode?,
                menu: android.view.Menu?
            ): Boolean = false

            override fun onActionItemClicked(
                mode: android.view.ActionMode?,
                item: android.view.MenuItem?
            ): Boolean = false

            override fun onDestroyActionMode(mode: android.view.ActionMode?) {}
        }
        etInput.customInsertionActionModeCallback = blankCallback
        etInput.customSelectionActionModeCallback = blankCallback
    }
}
