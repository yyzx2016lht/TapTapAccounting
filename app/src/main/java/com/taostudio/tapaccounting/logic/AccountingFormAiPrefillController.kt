package com.taostudio.tapaccounting.logic

import com.taostudio.tapaccounting.BillColors
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.res.ColorStateList
import android.view.ViewTreeObserver
import android.view.animation.PathInterpolator
import androidx.core.widget.ImageViewCompat
import androidx.transition.AutoTransition
import androidx.transition.TransitionManager
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.os.Build
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.*
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.view.ContextThemeWrapper
import androidx.core.content.ContextCompat
import androidx.room.withTransaction
import com.bumptech.glide.Glide
import com.bumptech.glide.load.engine.DiskCacheStrategy
import kotlinx.coroutines.*
import org.json.JSONObject
import com.taostudio.tapaccounting.*
import com.taostudio.tapaccounting.AmountFormatHelper
import com.taostudio.tapaccounting.data.local.AppDatabase
import com.taostudio.tapaccounting.data.local.entity.AccountingRule
import com.taostudio.tapaccounting.data.local.entity.Asset
import com.taostudio.tapaccounting.data.local.entity.AiRule
import com.taostudio.tapaccounting.data.local.entity.Bill
import com.taostudio.tapaccounting.data.local.entity.BillRuleProvenance
import com.taostudio.tapaccounting.logic.RuleCorrectionCoordinator
import com.taostudio.tapaccounting.capture.bridge.RuleLearningManager
import com.taostudio.tapaccounting.capture.data.CapturePrefs
import com.taostudio.tapaccounting.capturebridge.CaptureImportService
import com.taostudio.tapaccounting.capturebridge.CapturePluginClient
import com.taostudio.tapaccounting.ui.ExchangeRateActivity
import com.taostudio.tapaccounting.ui.common.UiMotion.applyFormRowPressFeedback
import com.taostudio.tapaccounting.ui.dialog.MergePaymentDialog
import com.taostudio.tapaccounting.ui.dialog.OverlayDialogs
import java.text.NumberFormat
import java.text.ParsePosition
import java.text.SimpleDateFormat
import java.util.*
import kotlin.coroutines.resume

/**
 * Target 1.3 AI 预填模块：fillDataToUi、fillGeneration 过期保护、多笔队列、AI 识别入口与 DIRECT 结果条。
 * 所有实现均为 [AccountingFormController] 的同包扩展，状态仍由控制器单点持有。
 */

internal fun AccountingFormController.showAiConfirmBar() {
    layoutAiConfirmBar?.visibility = View.VISIBLE
    layoutFormActions?.visibility = View.GONE
    hideAmountKeypad()
    updateCategoryBadge()
}

internal fun AccountingFormController.hideAiConfirmBar() {
    layoutAiConfirmBar?.visibility = View.GONE
    layoutFormActions?.visibility =
        if (directResultInfo != null) View.GONE else View.VISIBLE
}

internal fun AccountingFormController.showDirectResultBar(info: AccountingFormController.DirectResultInfo, onDismiss: () -> Unit) {
    directResultInfo = info
    pendingAfterDirectResult = onDismiss
    layoutFormActions?.visibility = View.GONE
    hideAmountKeypad()
    var bar = directResultBar
    if (bar == null) {
        bar = buildDirectResultBar()
        directResultBar = bar
        val parent = rootView.findViewById<LinearLayout>(R.id.layout_sticky_footer)
            ?: amountKeypadView?.parent as? LinearLayout
            ?: rootView.findViewById<LinearLayout>(R.id.layout_form_content)
        if (parent != null) {
            val keypadIndex = if (amountKeypadView != null) parent.indexOfChild(amountKeypadView) else parent.childCount
            parent.addView(bar, if (keypadIndex >= 0) keypadIndex else parent.childCount)
        } else {
            // 兜底：rootView 为 FrameLayout 时直接追加底部对齐。仅在测试/异常布局下出现。
            (rootView as? ViewGroup)?.addView(bar)
        }
    }
    directResultText?.text = directResultTextFor(info)
    layoutFormActions?.visibility = View.GONE
    updateSaveButtonState()
    bar.visibility = View.VISIBLE
}

internal fun AccountingFormController.buildDirectResultBar(): LinearLayout {
    val bar = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        visibility = View.GONE
        setPadding(dp(12), dp(10), dp(12), dp(10))
        // 圆角底：复用已有 brand token，不新增硬编码色值。
        val bg = android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.RECTANGLE
            setColor(ctx.getColor(R.color.brand_primary_soft))
            cornerRadius = dp(12).toFloat()
            setStroke(dp(1), ctx.getColor(R.color.brand_primary_border))
        }
        background = bg
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(10) }
    }
    val header = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    val resultTitleView = TextView(ctx).apply {
        textSize = 13f
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(ctx.getColor(R.color.brand_primary_dark))
        maxLines = 2
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
    }
    directResultText = resultTitleView
    val closeView = TextView(ctx).apply {
        this.text = "✕"
        textSize = 13f
        gravity = Gravity.CENTER
        setTextColor(ctx.getColor(R.color.text_secondary))
        setPadding(dp(8), dp(4), dp(8), dp(4))
        minWidth = dp(36)
        minHeight = dp(36)
        isClickable = true
        isFocusable = true
        contentDescription = "关闭结果条"
        setOnClickListener { dismissDirectResultBar() }
    }
    header.addView(resultTitleView)
    header.addView(closeView)
    bar.addView(header)

    val actions = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(0, dp(8), 0, 0)
    }
    val undoBtn = TextView(ctx).apply {
        this.text = "撤销规则"
        textSize = 13f
        setTypeface(typeface, Typeface.BOLD)
        gravity = Gravity.CENTER
        setTextColor(ctx.getColor(R.color.danger_color))
        setPadding(dp(12), dp(8), dp(12), dp(8))
        isClickable = true
        isFocusable = true
        val undoBg = android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.RECTANGLE
            setColor(ctx.getColor(R.color.surface_card))
            cornerRadius = dp(10).toFloat()
            setStroke(dp(1), ctx.getColor(R.color.danger_color))
        }
        background = undoBg
        setOnClickListener { onDirectUndoRuleClicked() }
    }
    val changeBtn = TextView(ctx).apply {
        this.text = ctx.getString(R.string.btn_change_category)
        textSize = 13f
        setTypeface(typeface, Typeface.BOLD)
        gravity = Gravity.CENTER
        setTextColor(ctx.getColor(R.color.on_brand_primary))
        setPadding(dp(12), dp(8), dp(12), dp(8))
        isClickable = true
        isFocusable = true
        val changeBg = android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.RECTANGLE
            setColor(ctx.getColor(R.color.brand_primary))
            cornerRadius = dp(10).toFloat()
        }
        background = changeBg
        setOnClickListener { onDirectChangeCategoryClicked() }
    }
    actions.addView(undoBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
    actions.addView(changeBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
    bar.addView(actions)
    return bar
}

internal fun AccountingFormController.dismissDirectResultBar(runPending: Boolean = true) {
    directResultBar?.visibility = View.GONE
    directResultInfo = null
    directRecategoryHook = null
    if (layoutAiConfirmBar?.visibility != View.VISIBLE) {
        layoutFormActions?.visibility = View.VISIBLE
    }
    updateSaveButtonState()
    val after = pendingAfterDirectResult
    pendingAfterDirectResult = null
    if (runPending) after?.invoke()
}

/**
 * 撤销本次 AI 规则学习：复用既有 DAO 删除能力（不另造新接口），与规则页「撤销」一致。
 * 1) 删除 rule_learning_tasks 中等待学习的任务（尚未学到的直接阻止）；
 * 2) 若 provenance 已绑定 ruleId 且为 AI 规则，删除/停用该规则（USER/AI 删除，导入/内置仅停用）；
 * 3) 短备注可通过 directKeyword 定位到刚学到的 AI 规则并删除；
 * 4) 来源改回 MANUAL，避免后续误判。
 */
internal fun AccountingFormController.onDirectUndoRuleClicked() {
    val info = directResultInfo ?: return
    scope.launch(Dispatchers.IO) {
        val db = AppDatabase.getDatabase(ctx)
        var deletedRule = false
        runCatching {
            if (!info.captureId.isNullOrBlank()) {
                db.ruleLearningTaskDao().deleteByCaptureId(info.captureId)
            }
        }
        // provenance 绑定的 AI 规则
        val prov = runCatching { db.billRuleProvenanceDao().getByBillId(info.billId) }.getOrNull()
        val ruleId = info.ruleId ?: prov?.ruleId
        if (ruleId != null && ruleId > 0L) {
            runCatching {
                val rule = db.accountingRuleDao().listAll().firstOrNull { it.id == ruleId }
                if (rule != null) {
                    if (rule.source == AccountingRule.Source.AI || rule.source == AccountingRule.Source.USER) {
                        db.accountingRuleDao().deleteById(rule.id)
                        deletedRule = true
                    } else {
                        db.accountingRuleDao().update(rule.copy(enabled = false, updatedAt = System.currentTimeMillis()))
                        deletedRule = true
                    }
                }
            }
        } else {
            // 短备注：directKeyword 即学习关键词，直接定位删除。
            val directKeyword = com.taostudio.tapaccounting.RuleKeywordPolicy.directKeywordFromNote(info.note)
            if (!directKeyword.isNullOrBlank()) {
                runCatching {
                    val candidates = db.accountingRuleDao().findAllByKeyword(directKeyword)
                    candidates.filter { it.source == AccountingRule.Source.AI }
                        .forEach {
                            // 只删与本次分类一致的，避免误删同关键词的其它分类规则。
                            if (it.targetCategory == info.categoryName || it.targetCategory.isNullOrBlank()) {
                                db.accountingRuleDao().deleteById(it.id)
                                deletedRule = true
                            }
                        }
                }
            }
        }
        // 来源改回 MANUAL（账单本身不变）。
        runCatching {
            val existing = db.billRuleProvenanceDao().getByBillId(info.billId)
            if (existing != null) {
                db.billRuleProvenanceDao().upsert(
                    existing.copy(source = BillRuleProvenance.Source.MANUAL, ruleId = null, keyword = null)
                )
            }
        }
        withContext(Dispatchers.Main) {
            Utils.toast(ctx, if (deletedRule) "已撤销规则" else "已撤销规则学习（尚未学到则不会再学）")
            updateCategoryBadge()
        }
    }
}

/** 改分类：打开既有分类选择器；选完后走 Bill 更新 + provenance MANUAL + updateCaptureDraft。 */
internal fun AccountingFormController.onDirectChangeCategoryClicked() {
    val info = directResultInfo ?: return
    if (!isActivityAlive()) return
    // 已入账账单：不允许清空（与 showCategoryPicker 的 allowClear 约定一致）。
    editingBillId = info.billId
    hideAmountKeypad()
    directRecategoryHook = { newCategory -> persistDirectRecategory(info, newCategory) }
    showCategoryPicker()
}

internal fun AccountingFormController.persistDirectRecategory(info: AccountingFormController.DirectResultInfo, newCategory: String) {
    val clean = newCategory.trim()
    if (clean.isBlank()) return
    // 先更新本地文案（bar 与表单分类行保持一致）。
    directResultInfo = info.copy(categoryName = clean)
    directResultText?.text = directResultTextFor(directResultInfo!!)
    scope.launch(Dispatchers.IO) {
        val db = AppDatabase.getDatabase(ctx)
        val bill = db.billDao().getBillById(info.billId)
        if (bill != null) {
            val type = if (bill.type == 1) 1 else 0
            val categoryId = CategoryPathResolver.resolve(
                categories = db.categoryDao().getCategoriesListByType(type),
                type = type,
                rawPath = clean
            )?.id ?: bill.categoryId
            if (categoryId != null) {
                runCatching { db.billDao().updateBillCategory(info.billId, clean, categoryId) }
            }
        }
        // provenance 改为 MANUAL（用户自选），与单条改分类写入一致。
        runCatching {
            val existing = db.billRuleProvenanceDao().getByBillId(info.billId)
            val captureIdForProv = info.captureId ?: existing?.captureId
            db.billRuleProvenanceDao().upsert(
                BillRuleProvenance(
                    billId = info.billId,
                    captureId = captureIdForProv,
                    source = BillRuleProvenance.Source.MANUAL,
                    ruleId = null,
                    keyword = null,
                )
            )
        }
        // 走现有草稿回执路径：捕获草稿同步新分类（已入账时也仅更新分类字段，不改状态）。
        if (!info.captureId.isNullOrBlank()) {
            runCatching {
                CapturePluginClient.updateCaptureDraft(
                    context = ctx,
                    captureId = info.captureId,
                    categoryName = clean,
                    categorySource = BillRuleProvenance.Source.MANUAL,
                )
            }
        }
        withContext(Dispatchers.Main) {
            // 表单分类行与徽标同步（tvCategory 已由 picker 更新，这里只刷徽标）。
            updateCategoryBadge()
            Utils.toast(ctx, "已改分类 $clean")
        }
    }
}

internal fun AccountingFormController.updateQueueActionUi() {
    cbQueuePaymentGroup?.visibility =
        if (isProcessingPendingBillQueue && pendingQueuePaymentGroupId != null) View.VISIBLE else View.GONE
    if (isProcessingPendingBillQueue) {
        val currentIndex = (totalPendingBillCount - pendingBills.size).coerceAtLeast(1)
        tvTitle?.text = ctx.getString(R.string.accounting_progress, currentIndex, totalPendingBillCount)
        btnCancel.text = ctx.getString(R.string.skip_this)
        btnSave.text = ctx.getString(R.string.save_next)
    } else {
        tvTitle?.text = if (editingBillId != null) ctx.getString(R.string.edit_bill) else ctx.getString(R.string.record_one)
        btnCancel.text = ctx.getString(R.string.cancel)
        btnSave.text = if (isEditBillMode) "保存修改" else ctx.getString(R.string.save_and_record)
    }
    updateKeypadConfirmButton()
}

internal fun AccountingFormController.processNextPendingBill() {
    if (pendingBills.isEmpty()) {
        isProcessingPendingBillQueue = false
        totalPendingBillCount = 0
        updateQueueActionUi()
        onCloseRequest(true)
        return
    }
    // 进入下一笔前退出退款模式，避免 selectedRefundSourceBill 泄漏到后续账单
    if (isRefundMode) exitRefundMode()
    isProcessingPendingBillQueue = true
    updateQueueActionUi()
    val next = pendingBills.removeAt(0)
    fillDataToUi(next, showToast = true)
    setCurrency(next.optString("currency", "CNY"))
    
    if (pendingBills.isNotEmpty()) {
        Utils.toast(ctx, ctx.getString(R.string.toast_remaining_bills, pendingBills.size))
    } else {
        Utils.toast(ctx, ctx.getString(R.string.toast_last_bill))
    }
}

internal fun AccountingFormController.fillDataToUiImpl(json: JSONObject, showToast: Boolean = true, forceMultiMode: Boolean = false) {
    // 新预填到账时静默收起上一次的结果条，避免与新账混淆。
    directResultBar?.visibility = View.GONE
    directResultInfo = null
    pendingAfterDirectResult = null
    directRecategoryHook = null
    fillGeneration++
    val myGeneration = fillGeneration
    val localRuleCorrected = json.optBoolean("_local_rule_corrected", false)
    val original = json.takeIf { it.has("original_text_from_user") }?.optString("original_text_from_user")
    val remarks = json.takeIf { it.has("remarks") }?.optString("remarks")
    val remark = json.takeIf { it.has("remark") }?.optString("remark")
    lastAiSuggestOriginalText = remarks ?: remark ?: original

    // 根据 AI 返回的 book_name 切换账本
    val books = BookAccountManager.getBookAccounts(ctx)
    val aiBookName = resolveAccountingBookSelection(
        bookId = "",
        bookName = json.optString("book_name", ""),
        availableBooks = books
    )
    if (aiBookName != null && aiBookName != selectedFormBook) {
        selectedFormBook = aiBookName
        tvBook.text = aiBookName
    }

    val isFromAi = json.has("original_text_from_user")
    if (json.has("exclude_from_stats")) {
        formExcludeFromStats = json.optBoolean("exclude_from_stats", false)
    } else if (json.has("excludeFromStats")) {
        formExcludeFromStats = json.optBoolean("excludeFromStats", false)
    }
    if (isFromAi) {
        lastAiSuggestType = json.optInt("type", -1).takeIf { it != -1 }
        lastAiSuggestCategory = json.optString("category_name", json.optString("category", ""))
        lastAiSuggestAccount1 = json.optString("asset_name", json.optString("account", ""))
        lastAiSuggestAccount2 = json.optString("to_asset_name", json.optString("to_account", ""))
    } else {
        lastAiSuggestOriginalText = null
        lastAiSuggestType = null
        lastAiSuggestCategory = null
        lastAiSuggestAccount1 = null
        lastAiSuggestAccount2 = null
    }

    val isMulti = forceMultiMode || isCurrentUiMultiMode()
    
    if (isMulti && json.has("bills")) {
        val billsArray = json.getJSONArray("bills")
        if (billsArray.length() == 0) return

        val batchBookName = json.optString("book_name", "")
        val fallbackBookName = BookAccountManager.resolveWritableBook(ctx, selectedFormBook)
        for (i in 0 until billsArray.length()) {
            val billJson = billsArray.getJSONObject(i)
            val resolvedBookName = resolveAccountingBookForSave(
                billBookName = billJson.optString("book_name", ""),
                batchBookName = batchBookName,
                availableBooks = books,
                fallbackBookName = fallbackBookName
            )
            billJson.put("book_name", resolvedBookName)
        }
        
        val sourceKind = json.optString("source_kind", "")
        val isVisualReviewDraft = sourceKind == "screen_capture" || sourceKind == "receipt_image"
        // 用户在识别完成页选了「一键全部入账」/「逐条确认入账」时，以选择为准
        val explicitBatch = json.optBoolean(AiAssistant.EXTRA_BATCH_SAVE_ALL, false)
        val explicitQueue = json.optBoolean(AiAssistant.EXTRA_FORCE_BILL_QUEUE, false)
        val isNotSync = !explicitQueue &&
            Prefs.isMultiBillNotSync(ctx) && !json.optBoolean("requires_review", false) && !isVisualReviewDraft
        if (explicitBatch || isNotSync) {
            scope.launch(Dispatchers.IO) {
                val insertResult = runCatching {
                    BatchBillInserter.insertBills(
                        ctx = ctx,
                        json = json,
                        billsArray = billsArray,
                        fallbackBookName = fallbackBookName,
                        isAssetFeatureEnabled = isAssetFeatureEnabled
                    )
                }
                withContext(Dispatchers.Main) {
                    insertResult.onSuccess { savedBills ->
                        Utils.toast(ctx, ctx.getString(R.string.toast_auto_saved_bills, savedBills.size))
                        // 只有用户明确选了「一键全部入账」才追问合并；
                        // 「多笔不弹窗」这类静默保存不打扰用户。
                        if (explicitBatch && BatchBillInserter.canMergeAsOnePayment(json, savedBills)) {
                            MergePaymentDialog.show(ctx, savedBills) { onCloseRequest(true) }
                        } else {
                            onCloseRequest(true)
                        }
                    }.onFailure { error ->
                        // 整批已回滚，保留识别结果/表单，让用户补汇率后重试或逐条处理。
                        Utils.toast(ctx, error.message ?: "批量入账失败")
                    }
                }
            }
        } else {
            pendingBills.clear()
            totalPendingBillCount = 0
            for (i in 0 until billsArray.length()) {
                pendingBills.add(billsArray.getJSONObject(i))
            }
            totalPendingBillCount = pendingBills.size
            val isImageReceipt = sourceKind == "receipt_image" || sourceKind == "chat_image"
            pendingQueuePaymentGroupId =
                if (isImageReceipt && totalPendingBillCount >= 2) PaymentGroups.newGroupId() else null
            cbQueuePaymentGroup?.isChecked = true
            processNextPendingBill()
        }
        return
    }

    val rawAmount = json.optDouble("amount", 0.0)
    val originalAmount = json.optDouble("originalAmount", rawAmount)
    // P1-1: 有退款的支出 amount 是净额；表单编辑 original，保存时再减退款得净额
    val amount = if (originalAmount > rawAmount) originalAmount else rawAmount
    // P2-15: 避免 Double.toString() 科学计数法
    if (amount > 0) etMoney.setText(String.format(Locale.US, "%.2f", amount).trimEnd('0').trimEnd('.'))
    amountKeypad?.refresh()
    updateKeypadConfirmButton()
    
    if (json.has("type")) {
        var t = json.optInt("type")
        val st = json.optInt("subType", 0)
        if (!isAssetFeatureEnabled) {
            t = if (t == 1) 1 else 0
        } else if (t > 2) {
            t = 2
        }
        // 还款：type=2 + subType=1 -> spinner position=3
        val spinnerPos = if (t == 2 && st == Bill.SUBTYPE_REPAYMENT) 3 else t
        val maxSpinnerPos = if (isAssetFeatureEnabled) 3 else 1
        if (spinnerPos in 0..maxSpinnerPos) selectType(spinnerPos)
    }
    
    val assetNameFromJson = json.optString("asset_name", json.optString("account", ""))
    userPickedAccount1 = false
    if (isAssetFeatureEnabled) {
        if (assetNameFromJson.isNotEmpty()) {
            tvAccount.text = assetNameFromJson
            refreshAccountIconForName(assetNameFromJson)
        } else {
            // 队列/AI 预填缺资产时重置为占位，避免沿用上一笔账户
            tvAccount.text = ctx.getString(R.string.select_asset)
            resetAccountIconToEmoji()
        }
    }

    // 自动匹配资产对应的币种：
    // 优先级：① json 中 AI 已明确返回 currency -> 直接使用
    //         ② json 未返回 currency 或为 CNY（默认值）-> 从资产库查出该资产的 currency
    if (isAssetFeatureEnabled && Prefs.isShowMultiCurrency(ctx) && assetNameFromJson.isNotEmpty()) {
        val aiCurrency = json.optString("currency", "").trim()
        if (aiCurrency.isNotEmpty() && aiCurrency != "CNY") {
            // AI 已明确识别出非 CNY 币种，直接用
            setCurrency(aiCurrency)
        } else {
            // 从资产库自动查询币种
            scope.launch(Dispatchers.IO) {
                val asset = AppDatabase.getDatabase(ctx).assetDao().getAssetByName(assetNameFromJson)
                val assetCurrency = asset?.currency?.takeIf { it.isNotEmpty() } ?: "CNY"
                withContext(Dispatchers.Main) {
                    // 仅当资产币种不是 CNY，或 AI 未返回 currency 时才覆盖
                    if (assetCurrency != "CNY" || aiCurrency.isEmpty()) {
                        setCurrency(assetCurrency)
                    }
                }
            }
        }
    } else if (json.has("currency")) {
        val aiCurrency = json.optString("currency", "").trim()
        if (aiCurrency.isNotEmpty()) setCurrency(aiCurrency)
    }

    val toAssetFromJson = json.optString("to_asset_name", json.optString("to_account", ""))
    if (isAssetFeatureEnabled) {
        if (toAssetFromJson.isNotEmpty()) {
            tvAccount2.text = toAssetFromJson
            refreshAccount2IconForName(toAssetFromJson)
            // 如果当前是转账且转入是信用卡，自动切换为还款
            if (spType.selectedItemPosition == 2) {
                scope.launch(Dispatchers.IO) {
                    val asset = AppDatabase.getDatabase(ctx).assetDao().getAssetByName(toAssetFromJson)
                    withContext(Dispatchers.Main) {
                        if (asset?.assetCategory == com.taostudio.tapaccounting.data.local.entity.Asset.CATEGORY_CREDIT_CARD) {
                            selectType(3)
                        }
                    }
                }
            }
        } else if (spType.selectedItemPosition >= 2) {
            tvAccount2.text = ctx.getString(R.string.to_account)
            resetAccount2IconToEmoji()
        }
    }

    val rawCategory = json.optString("category_name", json.optString("category", ""))
    val categoryText = if (rawCategory.isBlank()) {
        ctx.getString(R.string.select_category)
    } else {
        rawCategory.replace("/::/", " - ")
    }
    tvCategory.text = categoryText
    refreshCategoryIconForSelection(categoryText)
    if (json.has("category_source")) {
        currentCategorySource = json.optString("category_source").takeIf { it.isNotBlank() }
    } else if (rawCategory.isNotBlank()) {
        currentCategorySource = BillRuleProvenance.Source.MANUAL
    } else {
        currentCategorySource = null
    }
    if (json.has("category_rule_id")) {
        currentCategoryRuleId = json.optLong("category_rule_id").takeIf { it > 0 }
    } else {
        currentCategoryRuleId = null
    }
    if (json.has("recordTime")) {
        val idStr = json.optString("recordTime", "")
        editingBillId = idStr.toLongOrNull()
    } else {
        // 未指定编辑目标时必须清空，避免覆盖上一笔编辑的账单
        editingBillId = null
    }

    val refundPrefill = json.optBoolean("refund_mode", false) ||
        json.optInt("subType", 0) == Bill.SUBTYPE_REFUND
    val refundSourceId = when {
        json.has("refund_source_bill_id") -> json.optLong("refund_source_bill_id", 0L)
        json.has("relatedBillId") -> json.optLong("relatedBillId", 0L)
        else -> 0L
    }
    if (refundPrefill) {
        selectedRefundSourceBill = null
        tvRefundSourceBill?.text = ctx.getString(R.string.select_refund_bill)
        tvRefundSourceBill?.setTextColor(ctx.getColor(R.color.text_secondary))
        enterRefundMode()
    } else if (isRefundMode) {
        exitRefundMode()
    }

    updateCategoryBadge()
    updateSaveButtonState()
    suppressRemarkCallback = true
    etRemark.setText(json.optString("remarks", json.optString("remark", "")))
    suppressRemarkCallback = false
    if (json.has("fee")) {
        val fee = json.optDouble("fee", 0.0).coerceAtLeast(0.0)
        etFee.setText(if (fee > 0.0) fee.toString() else "")
    }
    val time = json.optString("time", "")
    if (time.isNotEmpty()) displayUiTimeFromRaw(time)

    // 编辑已有账单时恢复账本
    val bookFromJson = json.optString("bookName", "")
    if (bookFromJson.isNotEmpty()) {
        selectedFormBook = BookAccountManager.resolveWritableBook(ctx, bookFromJson)
        tvBook.text = selectedFormBook
    }

    if (refundPrefill && refundSourceId > 0L) {
        scope.launch(Dispatchers.IO) {
            val bill = AppDatabase.getDatabase(ctx).billDao().getBillById(refundSourceId)
            withContext(Dispatchers.Main) {
                // 表单可能已被后续填充覆盖，或用户在 IO 期间切离了收入类型，过期回调直接丢弃。
                if (myGeneration != fillGeneration ||
                    !isActivityAlive() ||
                    spType.selectedItemPosition != 1
                ) return@withContext
                if (bill != null) {
                    applyRefundSource(
                        bill = bill,
                        fillAmount = false,
                        editingExistingRefund = editingBillId != null,
                    )
                    updateSaveButtonState()
                }
            }
        }
    }

    enforceTransferAssetConstraintIfNeeded(json, showToast)
    if (showToast && localRuleCorrected) {
        Utils.toast(ctx, ctx.getString(R.string.toast_local_rule_applied))
    }

    if (editingBillId != null) {
        val savedExchangeRate = json.optDouble("exchange_rate", Double.NaN)
        if (!savedExchangeRate.isNaN()) {
            val currentType = spType.selectedItemPosition
            val isTransferEdit = isAssetFeatureEnabled && currentType == 2
            val isRepaymentEdit = isAssetFeatureEnabled && currentType == 3
            if (isTransferEdit && !isRepaymentEdit) {
                savedTransferRateForEdit = savedExchangeRate
                customTransferRate = savedExchangeRate
                customTargetAmount = null
                hasConfirmedExchangeRate = true
            } else if (currentType == 0 || currentType == 1) {
                customCurrencyRate = savedExchangeRate
                customCurrencyTargetAmount = null
                hasConfirmedCurrencyRate = true
            }
        }
    }
}

/** 仅对非待记的自然语言 AI 预填执行「缺目标资产降级为支出」，避免误伤待记/显式/编辑转账预填。 */
internal fun shouldAutoDowngradeTransferPrefill(
    captureId: String?,
    json: JSONObject,
): Boolean = captureId == null && json.has("original_text_from_user")

internal fun AccountingFormController.enforceTransferAssetConstraintIfNeeded(json: JSONObject, showToast: Boolean) {
    if (!shouldAutoDowngradeTransferPrefill(captureId, json)) return
    if (!TransferConstraintGuard.shouldEnforceTransferConstraint(
            isAssetFeatureEnabled,
            json.optInt("type", -1),
            json.optInt("subType", 0)
        )
    ) return

    val (fromName, toName) = TransferConstraintGuard.transferAssetNames(json)
    val myGeneration = fillGeneration

    scope.launch(Dispatchers.IO) {
        val db = AppDatabase.getDatabase(ctx)
        val fromAsset = db.assetDao().getAssetByName(fromName)
        val toAsset = db.assetDao().getAssetByName(toName)
        val validTransfer = TransferConstraintGuard.isKnownTransferPair(
            fromName,
            toName,
            fromAsset != null,
            toAsset != null
        )
        if (validTransfer) return@launch

        withContext(Dispatchers.Main) {
            if (myGeneration != fillGeneration || !isActivityAlive()) return@withContext
            if (spType.selectedItemPosition == 2) {
                selectType(0)
            }
            if (tvAccount2.text.toString() == toName) {
                tvAccount2.text = ""
                refreshAccount2IconForName("")
            }
            if (tvCategory.text.toString().trim() == ctx.getString(R.string.transfer)) {
                tvCategory.text = ctx.getString(R.string.other_category)
                refreshCategoryIconForSelection(ctx.getString(R.string.other_category))
                updateSaveButtonState()
            }
            if (showToast) {
                Utils.toast(ctx, ctx.getString(R.string.toast_transfer_to_expense))
            }
        }
    }
}
