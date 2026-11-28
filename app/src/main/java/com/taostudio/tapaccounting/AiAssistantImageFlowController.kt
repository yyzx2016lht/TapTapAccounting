package com.taostudio.tapaccounting

import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.EditText
import android.widget.TextView
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * AI 图片/截屏记账的前端编排：入口分发、补充说明、直出 JSON、自然语言草稿、
 * 以及识别完成后的面板结果交接。
 *
 * 真正的多模态请求在 [AiMultimodalService]；本类只负责面板生命周期与用户路径。
 */
internal class AiAssistantImageFlowController(private val host: AiAssistant) {

    fun analyzeImage(imageUri: Uri, onResult: (JSONObject) -> Unit) {
        analyzeImages(listOf(imageUri), onResult)
    }

    /** 截屏记账入口：默认直出 JSON；开启「截屏沿用图片记账」时走图片记账流程 */
    fun analyzeScreenshot(
        imageUri: Uri,
        onResult: (JSONObject) -> Unit,
        onAbandoned: (() -> Unit)? = null
    ) {
        if (!host.ensureOverlayPermission()) {
            onAbandoned?.invoke()
            return
        }
        host.captureMode = false
        host.lastReceiptImageUri = imageUri
        if (Prefs.isScreenAccountingUseImageFlow(host.ctx)) {
            analyzeImages(
                imageUris = listOf(imageUri),
                onResult = onResult,
                onAbandoned = onAbandoned,
                sourceKind = "screen_capture"
            )
        } else {
            dispatchImageAccounting(
                imageUris = listOf(imageUri),
                supplementText = "",
                naturalLanguage = false,
                onResult = onResult,
                sourceKind = "screen_capture",
                quickScreenMode = true,
                onAbandoned = onAbandoned
            )
        }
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
        if (!host.ensureOverlayPermission()) {
            onAbandoned?.invoke()
            return
        }
        if (imageUris.isEmpty()) {
            onAbandoned?.invoke()
            return
        }
        host.lastReceiptImageUri = imageUris.first()
        host.captureMode = captureMode
        host.captureExpectedTotalCents = if (captureMode) expectedTotalCents else null
        host.captureExpectedCurrency = expectedCurrency.ifBlank { "CNY" }

        // capture 模式固定直出 JSON：不走“先核对小票文字”或自然语言草稿，结果页只保留确认按钮。
        val needSupplement = Prefs.isReceiptImageDraftConfirmEnabled(host.ctx) && !captureMode
        val naturalLanguage = Prefs.isImageAccountingNaturalLanguage(host.ctx) && !captureMode

        if (needSupplement) {
            showSupplementInput(imageUris, naturalLanguage, onResult, onAbandoned, sourceKind)
        } else {
            dispatchImageAccounting(
                imageUris = imageUris,
                supplementText = "",
                naturalLanguage = naturalLanguage,
                onResult = onResult,
                sourceKind = sourceKind,
                onAbandoned = onAbandoned
            )
        }
    }

    /**
     * 弹出补充输入框，用户输入补充文本后分发到对应的图片记账路径。
     */
    private fun showSupplementInput(
        imageUris: List<Uri>,
        naturalLanguage: Boolean,
        onResult: (JSONObject) -> Unit,
        onAbandoned: (() -> Unit)? = null,
        sourceKind: String = "receipt_image"
    ) {
        val (dialog, view) = host.dialog.createDialog(cancelable = true)
        host.currentDialog = dialog
        var continued = false

        val layoutInput = view.findViewById<View>(R.id.layout_input)
        val layoutLoading = view.findViewById<View>(R.id.layout_loading)
        val layoutResult = view.findViewById<View>(R.id.layout_result)
        val btnClose = view.findViewById<View>(R.id.btn_close)
        val etInput = view.findViewById<EditText>(R.id.et_ai_input)
        val btnIdentify = view.findViewById<TextView>(R.id.btn_dialog_identify)

        layoutInput.visibility = View.VISIBLE
        layoutLoading.visibility = View.GONE
        layoutResult.visibility = View.GONE
        btnClose.visibility = View.VISIBLE
        host.tvRecordedTextPreview?.visibility = View.GONE
        host.layoutMultiRecordActions?.visibility = View.GONE
        host.btnExpandPreview?.visibility = View.GONE

        etInput.hint = host.ctx.getString(R.string.hint_supplement_info)
        etInput.setText("")
        btnIdentify.text = host.ctx.getString(R.string.start_recognition)
        btnIdentify.setOnClickListener {
            continued = true
            val supplement = etInput.text.toString().trim()
            dispatchImageAccounting(
                imageUris = imageUris,
                supplementText = supplement,
                naturalLanguage = naturalLanguage,
                onResult = onResult,
                sourceKind = sourceKind,
                onAbandoned = onAbandoned
            )
        }
        btnClose.setOnClickListener { host.dismiss() }
        host.dialog.installDialogDismissHandler(dialog) {
            if (!continued) onAbandoned?.invoke()
        }

        // createDialog() 内部已经 show() 过一次，这里不再重复调用，避免二次 show 噪音。
    }

    /**
     * 根据输出模式分发到对应的图片记账路径。
     */
    private fun dispatchImageAccounting(
        imageUris: List<Uri>,
        supplementText: String,
        naturalLanguage: Boolean,
        onResult: (JSONObject) -> Unit,
        sourceKind: String = "receipt_image",
        quickScreenMode: Boolean = false,
        onAbandoned: (() -> Unit)? = null
    ) {
        // 安全关闭 showSupplementInput 的旧弹窗：
        // 先移除 dismiss 监听，避免它将 currentDialog 置空，
        // 然后 dismiss 旧弹窗，最后清空引用。
        host.currentDialog?.setOnDismissListener(null)
        host.currentDialog?.dismiss()
        host.currentDialog = null
        host.isPinned = false
        host.bubble.removeMiniBubble()
        if (naturalLanguage) {
            analyzeImageNaturalLanguage(imageUris, supplementText, onResult, onAbandoned)
        } else {
            analyzeImageDirect(
                imageUris = imageUris,
                supplementText = supplementText,
                onResult = onResult,
                sourceKind = sourceKind,
                quickScreenMode = quickScreenMode,
                onAbandoned = onAbandoned
            )
        }
    }

    private fun analyzeImageDirect(
        imageUris: List<Uri>,
        supplementText: String,
        onResult: (JSONObject) -> Unit,
        sourceKind: String = "receipt_image",
        quickScreenMode: Boolean = false,
        onAbandoned: (() -> Unit)? = null
    ) {
        if (!host.ensureOverlayPermission()) {
            onAbandoned?.invoke()
            return
        }
        host.lastReceiptImageUri = imageUris.first()

        val (dialog, view) = host.dialog.createDialog(cancelable = false)
        host.currentDialog = dialog
        host.dialog.bindLoadingPanelViews(view)
        host.currentHideStreamText = true
        var deliveredResult = false

        val etInput = view.findViewById<EditText>(R.id.et_ai_input)
        host.dialog.disableSelectionActionModeIfService(etInput)
        view.findViewById<View>(R.id.btn_dialog_voice)?.let { host.voiceInputBtnSetup?.invoke(it) }

        view.findViewById<View>(R.id.layout_input)?.visibility = View.GONE
        view.findViewById<View>(R.id.layout_loading)?.visibility = View.VISIBLE
        view.findViewById<View>(R.id.layout_result)?.visibility = View.GONE
        view.findViewById<View>(R.id.btn_close)?.visibility = View.VISIBLE
        host.tvRecordedTextPreview?.visibility = View.GONE
        host.layoutMultiRecordActions?.visibility = View.GONE
        host.btnExpandPreview?.visibility = View.GONE
        host.progressAiLoading?.visibility = View.VISIBLE
        host.tvThinkingLog?.text = host.ctx.getString(R.string.generating_from_image)
        host.tvThinkingLog?.setTextColor(ContextCompat.getColor(host.ctx, R.color.ai_accent))
        dialog.setCancelable(true)
        host.panelCancelable = true

        view.findViewById<View>(R.id.btn_close)?.setOnClickListener {
            host.analyzeJob?.cancel()
            host.dismiss()
        }
        host.dialog.installDialogDismissHandler(dialog) {
            if (!deliveredResult) onAbandoned?.invoke()
        }

        host.analyzeJob = host.scope.launch {
            try {
                val payloads = imageUris.mapNotNull { uri ->
                    ReceiptImageInputHelper.readImagePayload(host.ctx, uri)
                }
                if (payloads.isEmpty()) throw IllegalArgumentException("无法读取图片")
                val streamedRaw = StringBuilder()
                val streamState = OverlayStreamUiState()
                withContext(Dispatchers.Main) {
                    host.dialog.updateLoadingText(host.ctx.getString(R.string.analyzing_image_transactions))
                }
                val result = if (payloads.size == 1) {
                    AIService.analyzeScreenAccountingByImage(
                        ctx = host.ctx,
                        imageBase64 = payloads[0].base64,
                        mimeType = payloads[0].mime,
                        sourceKind = sourceKind,
                        supplementText = supplementText,
                        quickScreenMode = quickScreenMode,
                        onProgress = { status ->
                            Handler(Looper.getMainLooper()).post {
                                Logger.d(host.ctx, "StreamPreview", "onProgress: status=${status.take(60)}, dialogShowing=${host.currentDialog?.isShowing}")
                                if (host.currentDialog?.isShowing != true) return@post
                                if (status.startsWith("AI_STREAM_TEXT::")) {
                                    host.dialog.applyOverlayStreamProgress(status, streamedRaw, streamState)
                                } else if (!streamState.started) {
                                    host.dialog.updateLoadingText(host.ctx.getString(R.string.analyzing_image_transactions))
                                }
                            }
                        }
                    )
                } else {
                    AIService.analyzeScreenAccountingByImages(
                        ctx = host.ctx,
                        images = payloads.map { it.base64 to it.mime },
                        sourceKind = sourceKind,
                        supplementText = supplementText,
                        quickScreenMode = quickScreenMode,
                        onProgress = { status ->
                            Handler(Looper.getMainLooper()).post {
                                if (host.currentDialog?.isShowing != true) return@post
                                if (status.startsWith("AI_STREAM_TEXT::")) {
                                    host.dialog.applyOverlayStreamProgress(status, streamedRaw, streamState)
                                } else if (!streamState.started) {
                                    host.dialog.updateLoadingText(host.ctx.getString(R.string.analyzing_image_transactions))
                                }
                            }
                        }
                    )
                }
                withContext(Dispatchers.Main) {
                    if (result == null) {
                        Utils.toast(host.ctx, host.ctx.getString(R.string.toast_parse_failed))
                        host.dismiss()
                        return@withContext
                    }
                    if (result.optBoolean("no_bill", false)) {
                        Utils.toast(host.ctx, result.optString("reply", host.ctx.getString(R.string.toast_no_bill_found)))
                        host.dismiss()
                        return@withContext
                    }
                    host.dialog.presentAccountingResult(result, supplementText) { json ->
                        deliveredResult = true
                        onResult(json)
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                withContext(Dispatchers.Main) {
                    host.dismiss()
                    Utils.toast(host.ctx, host.ctx.getString(R.string.toast_canceled))
                }
            } catch (e: Exception) {
                e.printStackTrace()
                withContext(Dispatchers.Main) {
                    host.dismiss()
                    Utils.toast(host.ctx, host.ctx.getString(R.string.toast_image_parse_failed))
                }
            }
        }
    }

    private fun analyzeImageNaturalLanguage(
        imageUris: List<Uri>,
        supplementText: String,
        onResult: (JSONObject) -> Unit,
        onAbandoned: (() -> Unit)? = null
    ) {
        if (!host.ensureOverlayPermission()) {
            onAbandoned?.invoke()
            return
        }
        host.lastReceiptImageUri = imageUris.first()

        val (dialog, view) = host.dialog.createDialog(cancelable = false)
        host.currentDialog = dialog
        host.dialog.bindLoadingPanelViews(view)
        var continued = false

        val etInput = view.findViewById<EditText>(R.id.et_ai_input)
        host.dialog.disableSelectionActionModeIfService(etInput)
        view.findViewById<View>(R.id.btn_dialog_voice)?.let { host.voiceInputBtnSetup?.invoke(it) }

        view.findViewById<View>(R.id.layout_input)?.visibility = View.GONE
        view.findViewById<View>(R.id.layout_loading)?.visibility = View.VISIBLE
        view.findViewById<View>(R.id.layout_result)?.visibility = View.GONE
        view.findViewById<View>(R.id.btn_close)?.visibility = View.VISIBLE
        host.tvRecordedTextPreview?.visibility = View.GONE
        host.layoutMultiRecordActions?.visibility = View.GONE
        host.btnExpandPreview?.visibility = View.GONE
        host.progressAiLoading?.visibility = View.VISIBLE
        host.tvThinkingLog?.text = host.ctx.getString(R.string.sending_to_vision)
        host.tvThinkingLog?.setTextColor(ContextCompat.getColor(host.ctx, R.color.ai_accent))

        view.findViewById<View>(R.id.btn_close)?.setOnClickListener {
            host.analyzeJob?.cancel()
            host.dismiss()
        }
        host.dialog.installDialogDismissHandler(dialog) {
            if (!continued) onAbandoned?.invoke()
        }

        host.analyzeJob = host.scope.launch {
            try {
                val summary = ReceiptOcrHelper.analyzeImagesByMultimodal(host.ctx, imageUris, supplementText) { progressMsg ->
                    Handler(Looper.getMainLooper()).post {
                        host.tvThinkingLog?.text = progressMsg
                    }
                }
                withContext(Dispatchers.Main) {
                    continued = true
                    showReceiptSummary(summary, supplementText, onResult)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                withContext(Dispatchers.Main) {
                    host.dismiss()
                    Utils.toast(host.ctx, host.ctx.getString(R.string.toast_canceled))
                }
            } catch (e: Exception) {
                e.printStackTrace()
                withContext(Dispatchers.Main) {
                    host.dismiss()
                    Utils.toast(host.ctx, host.ctx.getString(R.string.toast_image_parse_failed))
                }
            }
        }
    }

    private fun showReceiptSummary(summary: String, supplementText: String, onResult: (JSONObject) -> Unit) {
        host.currentHideStreamText = true  // 确保走流式预览路径
        val dialog = host.currentDialog ?: return
        val view = dialog.findViewById<View>(android.R.id.content) ?: return

        val layoutInput = view.findViewById<View>(R.id.layout_input)
        val layoutLoading = view.findViewById<View>(R.id.layout_loading)
        val btnClose = view.findViewById<View>(R.id.btn_close)
        val etInput = view.findViewById<EditText>(R.id.et_ai_input)
        val btnIdentify = view.findViewById<TextView>(R.id.btn_dialog_identify)
        val btnRetryVision = view.findViewById<View>(R.id.btn_dialog_retry_vision)

        layoutLoading.visibility = View.GONE
        layoutInput.visibility = View.VISIBLE
        btnClose.visibility = View.VISIBLE
        dialog.setCancelable(true)
        host.panelCancelable = true

        val mergedSummary = ReceiptImageInputHelper.mergeSupplementWithSummary(summary, supplementText)
        etInput.setText(mergedSummary)
        etInput.setSelection(mergedSummary.length)
        etInput.hint = host.ctx.getString(R.string.verify_receipt_hint)
        // 启用滚动，配合 maxHeight 限制高度
        etInput.movementMethod = android.text.method.ScrollingMovementMethod.getInstance()

        btnIdentify.text = host.ctx.getString(R.string.generate_bill)
        btnIdentify.setOnClickListener {
            val text = etInput.text.toString().trim()
            if (text.isEmpty()) {
                Utils.toast(host.ctx, host.ctx.getString(R.string.toast_input_content))
                return@setOnClickListener
            }
            host.dialog.bindLoadingPanelViews(view)
            host.dialog.updatePanelState(AiAssistant.MODE_LOADING, host.ctx.getString(R.string.generating_structured_bill))
            val accountingInput = ReceiptImageInputHelper.buildAccountingInputFromImageDraft(
                text,
                supplementText
            )
            host.dialog.startAnalysis(
                text = accountingInput,
                onResult = onResult,
                visualReviewSource = "receipt_image",
                visualDraftText = accountingInput
            )
        }

        btnRetryVision?.visibility = View.GONE
        // 收起状态下图片转写完成，也需要在小圆上提示可以继续确认识别
        if (host.bubble.isActive) host.bubble.showBubbleBadge()
    }

    private fun retryReceiptWithVision(imageUri: Uri, onResult: (JSONObject) -> Unit) {
        val dialog = host.currentDialog ?: return
        val view = dialog.findViewById<View>(android.R.id.content) ?: return

        view.findViewById<View>(R.id.layout_input)?.visibility = View.GONE
        view.findViewById<View>(R.id.layout_loading)?.visibility = View.VISIBLE
        view.findViewById<View>(R.id.layout_result)?.visibility = View.GONE
        view.findViewById<View>(R.id.btn_close)?.visibility = View.GONE
        host.tvRecordedTextPreview?.visibility = View.GONE
        host.tvThinkingLog?.text = host.ctx.getString(R.string.retrying_with_vision)
        host.tvThinkingLog?.setTextColor(ContextCompat.getColor(host.ctx, R.color.ai_accent))
        dialog.setCancelable(false)
        host.panelCancelable = false

        host.analyzeJob?.cancel()
        host.analyzeJob = host.scope.launch {
            try {
                val summary = ReceiptOcrHelper.analyzeImageByMultimodal(host.ctx, imageUri) { progressMsg ->
                    Handler(Looper.getMainLooper()).post {
                        host.tvThinkingLog?.text = progressMsg
                    }
                }
                withContext(Dispatchers.Main) {
                    showReceiptSummary(summary, "", onResult)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                withContext(Dispatchers.Main) {
                    host.dismiss()
                    Utils.toast(host.ctx, host.ctx.getString(R.string.toast_canceled))
                }
            } catch (e: Exception) {
                e.printStackTrace()
                withContext(Dispatchers.Main) {
                    view.findViewById<View>(R.id.layout_loading)?.visibility = View.GONE
                    view.findViewById<View>(R.id.layout_input)?.visibility = View.VISIBLE
                    view.findViewById<View>(R.id.btn_close)?.visibility = View.VISIBLE
                    dialog.setCancelable(true)
                    host.panelCancelable = true
                    Utils.toast(host.ctx, host.ctx.getString(R.string.toast_image_recognition_failed))
                }
            }
        }
    }
}
