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
import kotlin.coroutines.resume

class AccountingFormController(
    private val ctx: Context,
    private val rootView: View,
    private val onCloseRequest: (isSaved: Boolean) -> Unit,
    /** 当容器高度锁定后回调（悬浮窗需要同步更新 WindowManager params 高度，防止跳动） */
    val onHeightLocked: ((lockedHeight: Int) -> Unit)? = null,
    /** 「记一笔」的默认时间；null 表示用当前时间（见 BillEntryDefaults） */
    private val defaultTimeMillis: Long? = null,
    /** 支付捕获插件的幂等键；普通记账为 null（见 :capture-contract）。 */
    private var captureId: String? = null,
    /** 批次追踪 id，只做日志，不参与幂等。 */
    private var requestId: String? = null
) {
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    /**
     * 悬浮窗被复用时（表单已经打开，插件又点“自己记”）更新本次捕获的幂等键。
     * 只在新增分支使用；编辑/退款路径不会写 external_imports。
     */
    fun updateCaptureContext(captureId: String?, requestId: String?) {
        this.captureId = captureId
        this.requestId = requestId
        this.userPickedAccount1 = false
        updateCategoryBadge()
        updateSaveButtonState()
    }

    /** 当前表单绑定的待记 id；普通记账/被外部预填覆盖后为 null 或其它值。 */
    fun currentCaptureId(): String? = captureId

    /** 表单字段快照，用于待记/新账两种模式各自暂存草稿。 */
    data class DraftSnapshot(
        val amount: String = "",
        val typePosition: Int = 0,
        val accountName: String = "",
        val toAccountName: String = "",
        val categoryName: String = "",
        val categorySource: String? = null,
        val categoryRuleId: Long? = null,
        val remark: String = "",
        val fee: String = "",
        val time: String = "",
        val bookName: String = "",
        val currencyCode: String = "CNY",
        val isRefundMode: Boolean = false,
        val refundSourceBill: Bill? = null,
        val refundSourceLabel: String? = null,
        val editingBillId: Long? = null,
        val customTransferRate: Double? = null,
        val customTargetAmount: Double? = null,
        val savedTransferRateForEdit: Double? = null,
        val hasConfirmedExchangeRate: Boolean = false,
        val customCurrencyRate: Double? = null,
        val customCurrencyTargetAmount: Double? = null,
        val hasConfirmedCurrencyRate: Boolean = false,
        val userPickedAccount1: Boolean = false,
    )

    private var userPickedAccount1 = false

    private var onRemarkChanged: ((String) -> Unit)? = null
    private var suppressRemarkCallback = false
    private var onCategoryChanged: ((String) -> Unit)? = null
    private var suppressCategoryCallback = false

    /** 输入法收起（用户点返回/收起键盘）时回调；待记悬浮窗用它触发自动分类。 */
    var onImeClosed: (() -> Unit)? = null

    /**
     * 保存键点击前置拦截：返回 true 表示调用方接管本次点击（例如待记的「拆分记账」）。
     * 用 OnClickListener 钩子而不是 OnTouchListener，保留原生按压态/涟漪/performClick。
     */
    var onSaveClickIntercept: (() -> Boolean)? = null

    /** 分类行点击前置拦截（同上，拆分模式下改为提示走拆单预览）。 */
    var onCategoryClickIntercept: (() -> Boolean)? = null

    /** 备注变化回调；程序化回填（待记预填/草稿恢复）不会触发。 */
    fun setOnRemarkChangedListener(listener: ((String) -> Unit)?) {
        onRemarkChanged = listener
    }

    /** 分类变化回调（用户手动选择时触发；程序化回填不触发）。 */
    fun setOnCategoryChangedListener(listener: ((String) -> Unit)?) {
        onCategoryChanged = listener
    }

    /** 记录当前表单内容。 */
    fun snapshotDraft(): DraftSnapshot = DraftSnapshot(
        amount = etMoney.text?.toString().orEmpty(),
        typePosition = spType.selectedItemPosition.coerceAtLeast(0),
        accountName = tvAccount.text?.toString().orEmpty(),
        toAccountName = tvAccount2.text?.toString().orEmpty(),
        categoryName = sanitizeCategoryNameForSave(tvCategory.text?.toString().orEmpty()),
        categorySource = currentCategorySource,
        categoryRuleId = currentCategoryRuleId,
        remark = etRemark.text?.toString().orEmpty(),
        fee = etFee.text?.toString().orEmpty(),
        time = if (uiTimeMillis > 0L) uiTimeFullFormat.format(Date(uiTimeMillis)) else tvTime.text?.toString().orEmpty(),
        bookName = tvBook.text?.toString().orEmpty(),
        currencyCode = spCurrency.selectedItem as? String ?: "CNY",
        isRefundMode = isRefundMode,
        refundSourceBill = selectedRefundSourceBill,
        refundSourceLabel = tvRefundSourceBill?.text?.toString(),
        editingBillId = editingBillId,
        customTransferRate = customTransferRate,
        customTargetAmount = customTargetAmount,
        savedTransferRateForEdit = savedTransferRateForEdit,
        hasConfirmedExchangeRate = hasConfirmedExchangeRate,
        customCurrencyRate = customCurrencyRate,
        customCurrencyTargetAmount = customCurrencyTargetAmount,
        hasConfirmedCurrencyRate = hasConfirmedCurrencyRate,
        userPickedAccount1 = userPickedAccount1,
    )

    /** 恢复表单内容；传 null 表示回到普通空白新账。 */
    fun restoreDraft(snapshot: DraftSnapshot?) {
        if (snapshot == null) {
            restoreBlankDraft()
            return
        }
        suppressRemarkCallback = true
        suppressCategoryCallback = true
        try {
            hideAmountKeypad()
            resetBodyKeypadStageToForm()
            clearAiSuggestionState()
            resetTransientRateState()
            hideAiConfirmBar()
            editingBillId = snapshot.editingBillId
            val maxType = ((spType.adapter?.count ?: 1) - 1).coerceAtLeast(0)
            selectType(snapshot.typePosition.coerceIn(0, maxType))
            etMoney.setText(snapshot.amount)
            amountKeypad?.refresh()
            tvAccount.text = snapshot.accountName
            tvAccount2.text = snapshot.toAccountName
            refreshAccountIconForName(snapshot.accountName)
            refreshAccount2IconForName(snapshot.toAccountName)
            applyCategoryName(snapshot.categoryName, snapshot.categorySource, snapshot.categoryRuleId)
            etRemark.setText(snapshot.remark)
            etFee.setText(snapshot.fee)
            displayUiTimeFromRaw(snapshot.time)
            selectedFormBook = BookAccountManager.resolveWritableBook(
                ctx,
                snapshot.bookName.ifBlank { BookAccountManager.getDefaultBook(ctx) },
            )
            tvBook.text = selectedFormBook
            setCurrency(snapshot.currencyCode)
            customTransferRate = snapshot.customTransferRate
            customTargetAmount = snapshot.customTargetAmount
            savedTransferRateForEdit = snapshot.savedTransferRateForEdit
            hasConfirmedExchangeRate = snapshot.hasConfirmedExchangeRate
            customCurrencyRate = snapshot.customCurrencyRate
            customCurrencyTargetAmount = snapshot.customCurrencyTargetAmount
            hasConfirmedCurrencyRate = snapshot.hasConfirmedCurrencyRate
            userPickedAccount1 = snapshot.userPickedAccount1
            if (snapshot.isRefundMode) {
                enterRefundMode()
            } else if (isRefundMode) {
                exitRefundMode()
            }
            selectedRefundSourceBill = snapshot.refundSourceBill
            if (snapshot.refundSourceBill != null) {
                tvRefundSourceBill?.text =
                    snapshot.refundSourceLabel ?: ctx.getString(R.string.select_refund_bill)
                tvRefundSourceBill?.setTextColor(ctx.getColor(R.color.danger_color))
            } else {
                tvRefundSourceBill?.text = ctx.getString(R.string.select_refund_bill)
                tvRefundSourceBill?.setTextColor(ctx.getColor(R.color.text_secondary))
            }
            updateCategoryBadge()
            updateSaveButtonState()
        } finally {
            suppressCategoryCallback = false
            suppressRemarkCallback = false
        }
    }

    private fun restoreBlankDraft() {
        suppressRemarkCallback = true
        suppressCategoryCallback = true
        try {
            clearAiSuggestionState()
            resetTransientRateState()
            hideAiConfirmBar()
            userPickedAccount1 = false
            if (isRefundMode) exitRefundMode()
            editingBillId = null
            selectedFormBook = BookAccountManager.resolveWritableBook(
                ctx,
                BookAccountManager.getDefaultBook(ctx),
            )
            resetToBlankBill()
            setCurrency("CNY")
            hideAmountKeypad()
            resetBodyKeypadStageToForm()
        } finally {
            suppressCategoryCallback = false
            suppressRemarkCallback = false
        }
    }

    private fun clearAiSuggestionState() {
        lastAiSuggestOriginalText = null
        lastAiSuggestType = null
        lastAiSuggestCategory = null
        lastAiSuggestAccount1 = null
        lastAiSuggestAccount2 = null
    }

    private fun resetTransientRateState() {
        customTransferRate = null
        customTargetAmount = null
        savedTransferRateForEdit = null
        hasConfirmedExchangeRate = false
        hasConfirmedCurrencyRate = false
        customCurrencyRate = null
        customCurrencyTargetAmount = null
        pendingInvestmentSchedule = null
        hasCheckedInvestmentSchedulePrompt = false
    }

    /** 当前分类文本；占位文案归一为空串。 */
    fun currentCategoryName(): String =
        sanitizeCategoryNameForSave(tvCategory.text?.toString().orEmpty())

    /** 待记规则回填分类（null/空串恢复占位）。 */
    fun applyCategoryName(
        categoryName: String?,
        source: String? = null,
        ruleId: Long? = null
    ) {
        val normalized = categoryName?.trim().orEmpty()
            .replace("/::/", " - ")
            .replace(" > ", " - ")
        if (source != null) {
            currentCategorySource = source
            currentCategoryRuleId = ruleId
        }
        if (normalized.isBlank()) {
            tvCategory.text = ctx.getString(R.string.select_category)
            showDefaultCategoryIcon()
            currentCategorySource = null
            currentCategoryRuleId = null
        } else {
            tvCategory.text = normalized
            refreshCategoryIconForSelection(normalized)
        }
        updateCategoryBadge()
        updateSaveButtonState()
    }

    fun isPendingMode(): Boolean = captureId != null

    fun isSaveBlockedByPendingRule(): Boolean {
        // 退款模式分类继承原账单，不按缺分类拦截；缺原账单由 handleSave 弹退款选择器。
        if (isRefundMode) return false
        val spinnerPos = spType.selectedItemPosition
        val isRepayment = isAssetFeatureEnabled && spinnerPos == 3
        val type = if (spinnerPos > 2) 2 else spinnerPos
        return Companion.isPendingSaveBlockedByCategory(
            captureId = captureId,
            type = type,
            isRepayment = isRepayment,
            isRefundMode = isRefundMode,
            categoryName = currentCategoryName(),
        )
    }

    fun updateSaveButtonState() {
        val categoryBlocked = isSaveBlockedByPendingRule()
        // DIRECT 结果条可见期间也保持禁用，避免重复入账；结果条收起后统一恢复。
        val blocked = categoryBlocked || directResultInfo != null
        btnSave.isEnabled = !blocked
        if (blocked) {
            btnSave.alpha = 0.45f
            tvSaveDisabledHint?.visibility = if (categoryBlocked) View.VISIBLE else View.GONE
        } else {
            btnSave.alpha = 1.0f
            tvSaveDisabledHint?.visibility = View.GONE
        }
        updateKeypadConfirmButton()
    }

    private fun updateCategoryBadge() {
        val badge = tvCategorySourceBadge ?: return
        if (captureId == null || currentCategoryName().isBlank()) {
            badge.visibility = View.GONE
            return
        }
        when (currentCategorySource) {
            BillRuleProvenance.Source.AI -> {
                badge.text = ctx.getString(R.string.category_source_ai)
                badge.visibility = View.VISIBLE
            }
            BillRuleProvenance.Source.RULE -> {
                badge.text = ctx.getString(R.string.category_source_rule)
                badge.visibility = View.VISIBLE
            }
            BillRuleProvenance.Source.MANUAL -> {
                badge.text = ctx.getString(R.string.category_source_manual)
                badge.visibility = View.VISIBLE
            }
            else -> {
                badge.visibility = View.GONE
            }
        }
    }

    /**
     * DIRECT 结果条出现条件（纯函数，便于单测）：委托 companion（逻辑见 companion）。
     */
    internal fun shouldShowDirectResultBar(
        pendingCaptureId: String?,
        finalCategory: String,
        source: String?,
        type: Int,
        aiMode: String,
        hasPendingQueue: Boolean,
    ): Boolean = Companion.shouldShowDirectResultBar(
        pendingCaptureId = pendingCaptureId,
        finalCategory = finalCategory,
        source = source,
        type = type,
        aiMode = aiMode,
        hasPendingQueue = hasPendingQueue,
    )

    /** 结果条文案（纯函数）：委托 companion。 */
    internal fun directResultTextFor(info: DirectResultInfo): String =
        Companion.directResultTextFor(info)

    fun showCategoryPicker() {
        if (!isActivityAlive()) return
        val currentType = if (spType.selectedItemPosition == 1) Prefs.TYPE_INCOME else Prefs.TYPE_EXPENSE
        // 已入账账单不允许清空分类；待记/新账仍可回待选。
        val allowClear = editingBillId == null
        OverlayDialogs.showGridCategoryPicker(
            ctx = ctx,
            currentSelectionText = tvCategory.text.toString(),
            type = currentType,
            allowClear = allowClear,
        ) { selectedCategory ->
            var normalized = if (selectedCategory.isBlank()) "" else selectedCategory.replace(" > ", " - ")
            if (normalized.isBlank() && editingBillId != null) normalized = "其他"
            val source = if (normalized.isNotBlank()) BillRuleProvenance.Source.MANUAL else null
            applyCategoryName(normalized, source, null)
            if (!suppressCategoryCallback) {
                onCategoryChanged?.invoke(normalized)
            }
            // DIRECT 结果条「改分类」：在既有回调之外再持久化已入账账单。
            val hook = directRecategoryHook
            directRecategoryHook = null
            if (hook != null && normalized.isNotBlank()) hook(normalized)
        }
    }

    private fun showAiConfirmBar() {
        layoutAiConfirmBar?.visibility = View.VISIBLE
        layoutFormActions?.visibility = View.GONE
        hideAmountKeypad()
        updateCategoryBadge()
    }

    private fun hideAiConfirmBar() {
        layoutAiConfirmBar?.visibility = View.GONE
        layoutFormActions?.visibility =
            if (directResultInfo != null) View.GONE else View.VISIBLE
    }

    // ---- DIRECT 结果条（AI 直接入账后的结果提示 + 撤销规则 / 改分类）----

    /**
     * 显示结果条：复用同一视图（不叠加）；收起金额键盘避免遮挡；关闭后走延迟收尾。
     * 结果条位于表单底部（layout_form_content 内、金额键盘之前）。
     */
    private fun showDirectResultBar(info: DirectResultInfo, onDismiss: () -> Unit) {
        directResultInfo = info
        pendingAfterDirectResult = onDismiss
        layoutFormActions?.visibility = View.GONE
        hideAmountKeypad()
        var bar = directResultBar
        if (bar == null) {
            bar = buildDirectResultBar()
            directResultBar = bar
            val parent = amountKeypadView?.parent as? LinearLayout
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

    private fun buildDirectResultBar(): LinearLayout {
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

    private fun dismissDirectResultBar(runPending: Boolean = true) {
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
    private fun onDirectUndoRuleClicked() {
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
    private fun onDirectChangeCategoryClicked() {
        val info = directResultInfo ?: return
        if (!isActivityAlive()) return
        // 已入账账单：不允许清空（与 showCategoryPicker 的 allowClear 约定一致）。
        editingBillId = info.billId
        hideAmountKeypad()
        directRecategoryHook = { newCategory -> persistDirectRecategory(info, newCategory) }
        showCategoryPicker()
    }

    private fun persistDirectRecategory(info: DirectResultInfo, newCategory: String) {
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

    /** 清空待记预填，恢复为空白记账状态。 */
    fun resetToBlankBill() {
        // 结果条是单次展示：重置表单时静默收起，不触发关窗收尾；
        // 但必须恢复保存键，避免「切完待记后保存键永久灰死」。
        dismissDirectResultBar(runPending = false)
        this.captureId = null
        this.requestId = null
        this.formExcludeFromStats = false
        this.currentCategorySource = null
        this.currentCategoryRuleId = null
        this.currentRuleKeyword = null
        etMoney.setText("")
        selectType(0)
        tvAccount.text = ctx.getString(R.string.select_asset_dialog)
        resetAccountIconToEmoji()
        tvCategory.text = ctx.getString(R.string.select_category)
        showDefaultCategoryIcon()
        hideAiConfirmBar()
        updateCategoryBadge()
        suppressRemarkCallback = true
        etRemark.setText("")
        suppressRemarkCallback = false
        etFee.setText("")
        setupDefaults()
        amountKeypad?.refresh()
        updateSaveButtonState()
    }

    /** P1-29: 界面销毁时取消协程。 */
    fun destroy() {
        keypadTransitionAnimator?.cancel()
        keypadTransitionAnimator = null
        globalFocusListener?.let { listener ->
            runCatching { rootView.viewTreeObserver.removeOnGlobalFocusChangeListener(listener) }
        }
        globalFocusListener = null
        directResultBar?.visibility = View.GONE
        directResultInfo = null
        pendingAfterDirectResult = null
        directRecategoryHook = null
        onSaveClickIntercept = null
        onCategoryClickIntercept = null
        aiAssistantInstance?.shutdown()
        aiAssistantInstance = null
        scope.cancel()
    }
    private var editingBillId: Long? = null

    /** 表单时间行的真实时间戳；显示文本是精简后的 MM-dd HH:mm。 */
    private var uiTimeMillis: Long = 0L
    private var formExcludeFromStats: Boolean = false
    private var currentCategorySource: String? = null
    private var currentCategoryRuleId: Long? = null
    private var currentRuleKeyword: String? = null

    /** DIRECT 结果条：刚通过 AI 直接入账的一笔（结果条只记一次，重复保存只更新文案，不堆视图）。 */
    data class DirectResultInfo(
        val billId: Long,
        val captureId: String?,
        val categoryName: String,
        val amount: Double,
        val currency: String,
        val type: Int,
        val note: String,
        val ruleId: Long?,
        val keyword: String?,
        val source: String?,
    )

    private var directResultBar: LinearLayout? = null
    private var directResultText: TextView? = null
    private var directResultInfo: DirectResultInfo? = null
    /** 结果条关闭后要执行的收尾（挂起的 onCloseRequest）；null 表示无挂起。 */
    private var pendingAfterDirectResult: (() -> Unit)? = null
    /** 改分类一次钩子：在 showCategoryPicker 回调后持久化已入账账单的分类。 */
    private var directRecategoryHook: ((String) -> Unit)? = null

    private val saveLock = SaveReentryLock()
    private var isSaving: Boolean
        get() = saveLock.isLocked()
        set(value) {
            if (value) saveLock.tryAcquire() else saveLock.release()
        }
    private val etMoney: EditText = rootView.findViewById(R.id.et_amount)
    private val spType: Spinner = rootView.findViewById(R.id.spinner_type)
    private val layoutAccount: View = rootView.findViewById(R.id.layout_account)
    private val tvAccount: TextView = rootView.findViewById(R.id.tv_account)
    private val ivAccountIcon: ImageView? = rootView.findViewById(R.id.iv_account_icon)
    private val tvAccountIconEmoji: TextView? = rootView.findViewById(R.id.tv_account_icon_emoji)
    private val layoutAccount2: View = rootView.findViewById(R.id.layout_account_2)
    private val tvAccount2: TextView = rootView.findViewById(R.id.tv_account_2)
    private val ivAccount2Icon: ImageView? = rootView.findViewById(R.id.iv_account_2_icon)
    private val tvAccount2IconEmoji: TextView? = rootView.findViewById(R.id.tv_account_2_icon_emoji)
    private val tvAccountAmount: TextView? = rootView.findViewById(R.id.tv_account_amount)
    private val tvAccount2Amount: TextView? = rootView.findViewById(R.id.tv_account_2_amount)
    private val btnSwapAccounts: View? = rootView.findViewById(R.id.btn_swap_accounts)
    private val layoutCategory: View = rootView.findViewById(R.id.layout_category)
    private val tvCategory: TextView = rootView.findViewById(R.id.tv_category)
    private val tvCategorySourceBadge: TextView? = rootView.findViewById(R.id.tv_category_source_badge)
    private val ivCategoryIcon: ImageView? = rootView.findViewById(R.id.iv_category_icon)
    private val tvCategoryIconEmoji: TextView? = rootView.findViewById(R.id.tv_category_icon_emoji)
    private val layoutFee: View = rootView.findViewById(R.id.layout_fee)
    private val etFee: EditText = rootView.findViewById(R.id.et_fee)
    private val tvTime: TextView = rootView.findViewById(R.id.tv_time)
    private val etRemark: EditText = rootView.findViewById(R.id.et_remark)
    private val btnExpandRemark: ImageView? = rootView.findViewById(R.id.btn_expand_remark)
    private val tvSaveDisabledHint: TextView? = rootView.findViewById(R.id.tv_save_disabled_hint)
    private val layoutFormActions: LinearLayout? = rootView.findViewById(R.id.layout_form_actions)
    private val layoutAiConfirmBar: LinearLayout? = rootView.findViewById(R.id.layout_ai_confirm_bar)
    private val btnAiChangeCategory: Button? = rootView.findViewById(R.id.btn_ai_change_category)
    private val btnAiConfirmSave: Button? = rootView.findViewById(R.id.btn_ai_confirm_save)
    private val btnSave: Button = rootView.findViewById(R.id.btn_save)
    private val btnCancel: Button = rootView.findViewById(R.id.btn_cancel)
    private val tvTitle: TextView? = rootView.findViewById(R.id.tv_title)
    private val cbQueuePaymentGroup: android.widget.CheckBox? = rootView.findViewById(R.id.cb_queue_payment_group)
    val btnVoice: ImageView = rootView.findViewById(R.id.btn_ai_voice)
    val layoutAiEntry: LinearLayout = rootView.findViewById(R.id.layout_ai_entry)
    val layoutAiTextEntry: LinearLayout = rootView.findViewById(R.id.layout_ai_text_entry)
    val btnAiIcon: ImageView = rootView.findViewById(R.id.btn_ai_magic)
    private val spCurrency: Spinner = rootView.findViewById(R.id.spinner_currency)
    private val layoutBook: View = rootView.findViewById(R.id.layout_book)
    private val tvBook: TextView = rootView.findViewById(R.id.tv_book)
    private val tvFormModeBadge: TextView? = rootView.findViewById(R.id.tv_form_mode_badge)
    private val tvAmountCurrencyPrefix: TextView? = rootView.findViewById(R.id.tv_amount_currency_prefix)
    private val layoutTypeSegmented: View? = rootView.findViewById(R.id.layout_type_segmented)
    private val viewTypeActiveThumb: View? = rootView.findViewById(R.id.view_type_active_thumb)
    private val segTypeExpense: TextView? = rootView.findViewById(R.id.seg_type_expense)
    private val segTypeIncome: TextView? = rootView.findViewById(R.id.seg_type_income)
    private val segTypeTransfer: TextView? = rootView.findViewById(R.id.seg_type_transfer)
    private val segTypeRepayment: TextView? = rootView.findViewById(R.id.seg_type_repayment)
    private var typeThumbAnimator: ValueAnimator? = null
    /** 最近一次真正应用过的类型位置；用于吸收 GONE Spinner/代码回填的重复回调。 */
    private var lastAppliedTypePosition: Int = -1
    private var amountColorAnimator: ValueAnimator? = null
    private var lastSegmentedPosition: Int = -1
    private val thumbInterpolator = PathInterpolator(0.22f, 1f, 0.36f, 1f)
    private val formTransitionInterpolator = PathInterpolator(0.2f, 0f, 0f, 1f)
    private val btnTimeToday: TextView? = rootView.findViewById(R.id.btn_time_today)
    private val btnTimeYesterday: TextView? = rootView.findViewById(R.id.btn_time_yesterday)
    private val formBodyView: View? = rootView.findViewById(R.id.layout_form_body)
    private var isEditBillMode: Boolean = false
    private var amountKeypadView: View? = null
    private var amountKeypad: AmountKeypad? = null
    private var isAmountKeypadVisible: Boolean = false
    private var keypadTransitionAnimator: ValueAnimator? = null
    private var globalFocusListener: ViewTreeObserver.OnGlobalFocusChangeListener? = null

    // 退款来源账单相关（收入模式下可选退款来源）
    private val layoutRefundSource: View? = rootView.findViewById(R.id.layout_refund_source)
    private val tvRefundSourceBill: TextView? = rootView.findViewById(R.id.tv_refund_source_bill)
    /** 分类行右侧的"退款"切换标签（收入模式时显示，点击进入退款模式） */
    private val tvRefundToggle: TextView? = rootView.findViewById(R.id.tv_refund_toggle)
    /** 退款行右侧的"取消退款"标签 */
    private val tvRefundBadge: View? = rootView.findViewById(R.id.tv_refund_badge)
    /** 用户选中的退款来源支出账单，null 表示未选择（普通收入） */
    private var selectedRefundSourceBill: com.taostudio.tapaccounting.data.local.entity.Bill? = null
    /**
     * 退款模式状态机（唯一真相源，见 [RefundModeController]）：
     * 原账单对象仍由 [selectedRefundSourceBill] 持有（Android/DB 侧），模式位转移规则归控制器。
     * 既有读写点保持 `isRefundMode` 不变，零感知。
     */
    private val refundModeController = RefundModeController()
    /** 当前是否处于退款模式（分类行被退款来源行替换） */
    private var isRefundMode: Boolean
        get() = refundModeController.isInRefundMode()
        set(value) {
            if (value) refundModeController.enterRefundMode() else refundModeController.exitRefundMode()
        }
    /** 表单填充代次：每次 fillDataToUi / 主动清退款态时 +1，异步回调过期直接丢弃。 */
    private var fillGeneration: Long = 0L

    /** 当前表单选定的账本（独立于全局选中账本，初始值同步全局） */
    private var selectedFormBook: String =
        BookAccountManager.resolveWritableBook(ctx, BookAccountManager.getSelectedBook(ctx))

    private var aiAssistantInstance: AiAssistant? = null
    private val aiAssistant: AiAssistant
        get() = aiAssistantInstance ?: AiAssistant(ctx).also { aiAssistantInstance = it }
    private val isAssetFeatureEnabled: Boolean
        get() = Prefs.isAssetFeatureEnabled(ctx)

    private var customTransferRate: Double? = null
    private var customTargetAmount: Double? = null
    private var savedTransferRateForEdit: Double? = null
    private var isSpinnersInitialized = false
    /** 转账模式下用户是否已打开过汇率窗口并确认 */
    private var hasConfirmedExchangeRate: Boolean = false

    // 支出/收入跨币种汇率确认
    /** 当选择的币种与账户1币种不同时，用户是否已确认过汇率 */
    private var hasConfirmedCurrencyRate: Boolean = false
    /** 用户在汇率窗口中确认的实际扣减金额（账户币种） */
    private var customCurrencyTargetAmount: Double? = null
    /** 支出/收入场景中用户手动确认的汇率 */
    private var customCurrencyRate: Double? = null
    /** 程序自动调用 setCurrency() 时置 true，避免触发用户切换逻辑 */
    private var isProgrammaticCurrencyChange: Boolean = false
    private var pendingInvestmentSchedule: InvestmentInterestService.InvestmentSchedule? = null
    private var hasCheckedInvestmentSchedulePrompt: Boolean = false

    init {
        CurrencyManager.init(ctx)
        setupVisibility()
        setupSpinner()
        if (Prefs.isShowMultiCurrency(ctx)) {
            setupCurrencySpinner()
        }
        setupListeners()
        setupAmountKeypad()
        setupDefaults()
        btnCancel.text = ctx.getString(R.string.cancel)
        btnSave.text = ctx.getString(R.string.save_and_record)
        installTypeSegmentLayoutSync()
        applyAssetFeatureMode()
        refreshSelectionIcons()
    }

    fun setEditModeUi(isEdit: Boolean) {
        isEditBillMode = isEdit
        tvFormModeBadge?.visibility = if (isEdit) View.VISIBLE else View.GONE
        if (!isProcessingPendingBillQueue) {
            btnSave.text = if (isEdit) "保存修改" else ctx.getString(R.string.save_and_record)
        }
        updateKeypadConfirmButton()
    }

    private fun refreshSelectionIcons() {
        refreshAccountIconForName(tvAccount.text?.toString().orEmpty())
        refreshAccount2IconForName(tvAccount2.text?.toString().orEmpty())
        refreshCategoryIconForSelection(tvCategory.text?.toString().orEmpty())
    }

    private fun resetAccountIconToEmoji() {
        tvAccountIconEmoji?.visibility = View.GONE
        ivAccountIcon?.apply {
            visibility = View.VISIBLE
            clearColorFilter()
            ImageViewCompat.setImageTintList(
                this,
                ColorStateList.valueOf(ctx.getColor(R.color.text_secondary))
            )
            setImageResource(R.drawable.ic_set_asset)
        }
        tvAccountAmount?.text = "--"
        tvAccountAmount?.visibility = View.GONE
    }

    private fun resetAccount2IconToEmoji() {
        tvAccount2IconEmoji?.visibility = View.GONE
        ivAccount2Icon?.apply {
            visibility = View.VISIBLE
            clearColorFilter()
            ImageViewCompat.setImageTintList(
                this,
                ColorStateList.valueOf(ctx.getColor(R.color.text_secondary))
            )
            setImageResource(R.drawable.ic_set_asset)
        }
        tvAccount2Amount?.text = "--"
        tvAccount2Amount?.visibility = View.GONE
    }

    private fun formatAssetBalance(asset: Asset): String {
        val symbol = CurrencyManager.getSymbol(asset.currency)
        val amount = String.format(Locale.getDefault(), "%.2f", asset.balance)
        return "$symbol$amount"
    }

    /** 未选中分类（或分类解析不到图标）时的占位：显示「其他」分类的四格图标。 */
    private fun showDefaultCategoryIcon() {
        tvCategoryIconEmoji?.visibility = View.GONE
        ivCategoryIcon?.visibility = View.VISIBLE
        ivCategoryIcon?.let {
            it.clearColorFilter()
            ImageViewCompat.setImageTintList(
                it,
                ColorStateList.valueOf(ctx.getColor(R.color.text_tertiary))
            )
            Glide.with(ctx)
                .load(CategoryIcons.OTHER_ICON)
                .into(it)
        }
    }

    private fun refreshAccountIconForName(name: String) {
        val normalized = name.trim()
        if (normalized.isBlank() || normalized.contains(ctx.getString(R.string.select_asset).take(2)) || normalized == ctx.getString(R.string.from_account) || normalized == ctx.getString(R.string.payment_account)) {
            resetAccountIconToEmoji()
            return
        }
        scope.launch {
            val asset = withContext(Dispatchers.IO) {
                AppDatabase.getDatabase(ctx).assetDao().getAssetByName(normalized)
            }
            if (asset == null) {
                resetAccountIconToEmoji()
                return@launch
            }
            tvAccountAmount?.text = formatAssetBalance(asset)
            tvAccountAmount?.visibility = View.VISIBLE
            if (asset.icon.isBlank()) {
                resetAccountIconToEmoji()
                tvAccountAmount?.text = formatAssetBalance(asset)
                tvAccountAmount?.visibility = View.VISIBLE
                return@launch
            }
            tvAccountIconEmoji?.visibility = View.GONE
            ivAccountIcon?.let {
                // Bug 2 fix: clear both AppCompat imageTintList and ColorFilter before Glide loads full-color asset icon
                ImageViewCompat.setImageTintList(it, null)
                it.clearColorFilter()
                it.visibility = View.VISIBLE
                Glide.with(ctx)
                    .load(asset.icon)
                    .diskCacheStrategy(DiskCacheStrategy.AUTOMATIC)
                    .into(it)
            }
        }
    }

    private fun refreshCategoryIconForSelection(selection: String) {
        val normalized = selection.trim()
        if (normalized.isBlank() || normalized.contains(ctx.getString(R.string.select_asset).take(2))) {
            showDefaultCategoryIcon()
            return
        }
        val pathParts = normalized
            .replace(" - ", "/::/").replace(" > ", "/::/")
            .split("/::/")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        val leafName = pathParts.lastOrNull().orEmpty()
        if (leafName.isBlank()) {
            showDefaultCategoryIcon()
            return
        }
        scope.launch {
            val resolved = withContext(Dispatchers.IO) {
                val dbType = if (spType.selectedItemPosition == 1) 1 else 0
                val categories = AppDatabase.getDatabase(ctx).categoryDao().getCategoriesListByType(dbType)
                val parentName = pathParts.getOrNull(pathParts.size - 2)
                val parent = if (parentName.isNullOrBlank()) {
                    null
                } else {
                    categories.firstOrNull { it.parentId == null && it.name == parentName }
                }
                val category = when {
                    parent != null -> categories.firstOrNull { it.parentId == parent.id && it.name == leafName }
                    else -> categories.firstOrNull { it.parentId == null && it.name == leafName }
                        ?: categories.firstOrNull { it.name == leafName }
                }
                // 分类选择器走 CategoryRepository 的树，占位图会换成首字图标；
                // 这里如果直接用库里的 iconId，cateic_other.png 仍会显示成三个点。
                val rawIcon = when {
                    category == null -> ""
                    category.iconId.isNotBlank() -> category.iconId
                    else -> parent?.iconId.orEmpty()
                }
                val icon = if (category == null) {
                    ""
                } else {
                    CategoryIcons.fallback(rawIcon, category.name, parent?.iconId.orEmpty())
                }
                category to icon
            }
            val category = resolved.first
            val icon = resolved.second
            if (category == null || icon.isBlank()) {
                showDefaultCategoryIcon()
                return@launch
            }
            tvCategoryIconEmoji?.visibility = View.GONE
            ivCategoryIcon?.visibility = View.VISIBLE
            val tintColor = if (category.type == 1) BillColors.income else BillColors.expense
            ivCategoryIcon?.let {
                it.clearColorFilter()
                ImageViewCompat.setImageTintList(it, ColorStateList.valueOf(tintColor))
                Glide.with(ctx)
                    .load(icon)
                    .into(it)
            }
        }
    }

    private fun setupVisibility() {
        rootView.findViewById<LinearLayout>(R.id.layout_ai_entry)?.visibility = if (Prefs.isShowAiText(ctx)) View.VISIBLE else View.GONE
        btnVoice.visibility = if (Prefs.isShowAiVoice(ctx)) View.VISIBLE else View.GONE
        val isMultiCurrency = Prefs.isShowMultiCurrency(ctx)
        spCurrency.visibility = if (isMultiCurrency) View.VISIBLE else View.GONE
        spCurrency.isEnabled = isMultiCurrency
        spCurrency.isClickable = isMultiCurrency
        if (!isMultiCurrency) {
            val cnyAdapter = object : ArrayAdapter<String>(ctx, android.R.layout.simple_spinner_item, listOf("CNY")) {
                override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                    val v = super.getView(position, convertView, parent) as TextView
                    v.text = "CNY"
                    v.textSize = 13f
                    v.setTextColor(ctx.getColor(R.color.text_secondary))
                    v.gravity = Gravity.CENTER
                    return v
                }
            }
            spCurrency.adapter = cnyAdapter
        } else {
            setupCurrencySpinner()
        }
        layoutBook.visibility = if (Prefs.isShowBookEntry(ctx)) View.VISIBLE else View.GONE
        rootView.findViewById<View?>(R.id.line_book)?.visibility = layoutBook.visibility

        // 记账页面 AI 对话入口按钮
        val btnOpenAiChat = rootView.findViewById<android.view.View>(R.id.btn_open_ai_chat)
        btnOpenAiChat?.visibility = View.GONE
    }

    private fun isCurrentUiMultiMode(): Boolean = true

    private fun setupSpinner() {
        val types = if (isAssetFeatureEnabled) {
            ctx.resources.getStringArray(R.array.bill_types).toList()
        } else {
            ctx.resources.getStringArray(R.array.bill_types).take(2)
        }
        val adapter = object : ArrayAdapter<String>(ctx, android.R.layout.simple_spinner_item, types) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val v = super.getView(position, convertView, parent) as TextView
                v.textSize = 15f
                v.setTextColor(ctx.getColor(R.color.text_primary))
                v.gravity = Gravity.CENTER
                return v
            }
            override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View {
                val v = super.getDropDownView(position, convertView, parent) as TextView
                v.textSize = 16f
                v.setPadding(32, 32, 32, 32)
                // 标出当前类型：品牌色 + 加粗 + 浅品牌底（全 App 的"选中态=品牌色"约定）
                val isCurrent = position == spType.selectedItemPosition
                v.setTextColor(if (isCurrent) ctx.getColor(R.color.brand_primary) else ctx.getColor(R.color.text_primary))
                v.setBackgroundColor(if (isCurrent) ctx.getColor(R.color.brand_primary_soft) else Color.TRANSPARENT)
                v.setTypeface(null, if (isCurrent) Typeface.BOLD else Typeface.NORMAL)
                return v
            }
        }
        spType.adapter = adapter
    }

    private fun applyAssetFeatureMode() {
        segTypeTransfer?.visibility = if (isAssetFeatureEnabled) View.VISIBLE else View.GONE
        segTypeRepayment?.visibility = if (isAssetFeatureEnabled) View.VISIBLE else View.GONE
        if (!isAssetFeatureEnabled) {
            layoutAccount.visibility = View.GONE
            layoutAccount2.visibility = View.GONE
            rootView.findViewById<View?>(R.id.line_account_2)?.visibility = View.GONE
            rootView.findViewById<View?>(R.id.line_account_divider)?.visibility = View.GONE
            refreshAccount2IconForName("")
            layoutFee.visibility = View.GONE
            rootView.findViewById<View?>(R.id.line_fee)?.visibility = View.GONE
            tvAccount.text = ""
            tvAccount2.text = ""
            refreshSelectionIcons()
        }
        onTypeChanged(spType.selectedItemPosition.coerceAtMost(if (isAssetFeatureEnabled) 3 else 1))
    }

    private fun beginFormTransition() {
        val container = rootView as? ViewGroup ?: return
        if (!container.isLaidOut) return
        val transition = AutoTransition().apply {
            duration = 190L
            interpolator = formTransitionInterpolator
        }
        TransitionManager.beginDelayedTransition(container, transition)
    }

    private fun updateSegmentedTypeUi(position: Int) {
        val segments = listOf(segTypeExpense, segTypeIncome, segTypeTransfer, segTypeRepayment)
        val changed = lastSegmentedPosition != -1 && lastSegmentedPosition != position
        lastSegmentedPosition = position
        segments.forEachIndexed { idx, view ->
            if (view == null) return@forEachIndexed
            val selected = idx == position
            view.setBackgroundColor(Color.TRANSPARENT)
            view.setTextColor(ctx.getColor(if (selected) R.color.text_primary else R.color.text_secondary))
            view.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
        }
        val target = segments.getOrNull(position)
        val thumb = viewTypeActiveThumb
        if (target != null && thumb != null) {
            if (target.width > 0) {
                moveTypeThumbTo(target, animate = changed)
            } else {
                layoutTypeSegmented?.post { moveTypeThumbTo(target, animate = false) }
            }
        }
        if (changed) {
            try {
                layoutTypeSegmented?.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            } catch (_: Exception) {
            }
        }
    }

    /**
     * 资产功能开关会让 2 段/4 段切换，容器宽度随之变化；每次重新测量后都把
     * thumb 的宽度与 translationX 精准对齐到当前选中项（不播动画）。
     */
    private fun installTypeSegmentLayoutSync() {
        val container = layoutTypeSegmented ?: return
        container.addOnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
            if (right - left != oldRight - oldLeft) {
                val maxIdx = if (isAssetFeatureEnabled) 3 else 1
                updateSegmentedTypeUi(spType.selectedItemPosition.coerceIn(0, maxIdx))
            }
        }
    }

    private fun moveTypeThumbTo(target: View, animate: Boolean) {
        val thumb = viewTypeActiveThumb ?: return
        val targetW = target.width.coerceAtLeast(0)
        val targetX = target.left.toFloat()
        if (targetW <= 0) return
        typeThumbAnimator?.cancel()
        if (!animate || thumb.width <= 0) {
            val lp = thumb.layoutParams
            if (lp.width != targetW) {
                lp.width = targetW
                thumb.layoutParams = lp
            }
            thumb.translationX = targetX
            return
        }
        val fromW = thumb.width.toFloat()
        val fromX = thumb.translationX
        typeThumbAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 220L
            interpolator = thumbInterpolator
            addUpdateListener { va ->
                val f = va.animatedValue as Float
                val w = (fromW + (targetW - fromW) * f).toInt().coerceAtLeast(1)
                val lp = thumb.layoutParams
                if (lp.width != w) {
                    lp.width = w
                    thumb.layoutParams = lp
                }
                thumb.translationX = fromX + (targetX - fromX) * f
            }
            start()
        }
    }

    /**
     * 显式切换记账类型：GONE 的 Spinner 调用 setSelection() 时不会触发
     * onItemSelected，所以这里必须同时补一次 [onTypeChanged] 做可见状态同步。
     */
    private fun selectType(position: Int) {
        val maxIdx = if (isAssetFeatureEnabled) 3 else 1
        val safePos = position.coerceIn(0, maxIdx)
        spType.setSelection(safePos, false)
        onTypeChanged(safePos)
    }

    /** 统一处理 spinner position 变化：0=支出,1=收入,2=转账,3=还款 */
    private fun onTypeChanged(position: Int) {
        val maxIdx = if (isAssetFeatureEnabled) 3 else 1
        val typePos = position.coerceIn(0, maxIdx)
        // GONE 的 Spinner 不会因为 setSelection() 触发 onItemSelected，代码回填时必须
        // 自己把 Spinner 与可见滑块对齐（避免状态分叉）。
        if (spType.selectedItemPosition != typePos) {
            spType.setSelection(typePos, false)
        }
        if (typePos == lastAppliedTypePosition) {
            // 幂等：同一类型的重复回调只校正滑块几何，不重复过渡/动画/触感。
            updateSegmentedTypeUi(typePos)
            return
        }
        lastAppliedTypePosition = typePos
        beginFormTransition()
        updateSegmentedTypeUi(typePos)
        val isTransfer   = typePos == 2
        val isRepayment  = typePos == 3

        val amountColor = when (typePos) {
            0 -> BillColors.expense
            1 -> BillColors.income
            else -> ctx.getColor(R.color.brand_primary)
        }
        val currentAmountColor = etMoney.currentTextColor
        amountColorAnimator?.cancel()
        if (etMoney.isLaidOut && currentAmountColor != amountColor) {
            amountColorAnimator = ValueAnimator.ofArgb(currentAmountColor, amountColor).apply {
                duration = 200L
                addUpdateListener {
                    val c = it.animatedValue as Int
                    etMoney.setTextColor(c)
                }
                start()
            }
        } else {
            etMoney.setTextColor(amountColor)
        }

        // 转账/还款：显示转入账户
        if (isAssetFeatureEnabled) {
            layoutAccount.visibility = View.VISIBLE
            rootView.findViewById<View?>(R.id.line_account_divider)?.visibility = View.VISIBLE
            layoutAccount2.visibility = if (isTransfer || isRepayment) View.VISIBLE else View.GONE
            rootView.findViewById<View?>(R.id.line_account_2)?.visibility = layoutAccount2.visibility
            btnSwapAccounts?.visibility = if (isTransfer || isRepayment) View.VISIBLE else View.GONE
        } else {
            layoutAccount.visibility = View.GONE
            rootView.findViewById<View?>(R.id.line_account_divider)?.visibility = View.GONE
            layoutAccount2.visibility = View.GONE
            rootView.findViewById<View?>(R.id.line_account_2)?.visibility = View.GONE
            btnSwapAccounts?.visibility = View.GONE
        }

        // 分类：仅支出/收入时显示；退款模式下隐藏（与退款来源行互斥）。
        layoutCategory.visibility =
            if (!isTransfer && !isRepayment && !isRefundMode) View.VISIBLE else View.GONE

        // 手续费：仅转账时显示
        layoutFee.visibility = if (isAssetFeatureEnabled && isTransfer) View.VISIBLE else View.GONE
        rootView.findViewById<View?>(R.id.line_fee)?.visibility = layoutFee.visibility

        // 退款模式控制：收入模式下分类行右侧显示"退款"切换标签，非收入模式强制退出退款模式
        if (typePos == 1) {
            // 收入模式：显示退款切换标签（保持当前退款模式状态不变）
            tvRefundToggle?.visibility = View.VISIBLE
        } else {
            // 非收入模式：退出退款模式，隐藏所有退款相关元素
            tvRefundToggle?.visibility = View.GONE
            if (isRefundMode) exitRefundMode()
        }

        // 账户标签文字
        val tvLabel = rootView.findViewById<TextView?>(R.id.tv_account_label)
        val tvLabel2 = rootView.findViewById<TextView?>(R.id.tv_account_2_label)
        if (!isAssetFeatureEnabled) {
            updateCurrencySpinnerMode(isTransferMode = false)
            updateCategoryBadge()
            updateSaveButtonState()
            return
        }
        when (typePos) {
            2 -> {
                tvLabel?.text  = ctx.getString(R.string.from_account)
                tvLabel2?.text = ctx.getString(R.string.to_account)
                if (tvAccount.text == ctx.getString(R.string.select_asset)) tvAccount.text = ctx.getString(R.string.from_account)
                if (tvAccount2.text.isEmpty() || tvAccount2.text == ctx.getString(R.string.select_asset) || tvAccount2.text == ctx.getString(R.string.select_credit_card) || tvAccount2.text == ctx.getString(R.string.select_to_account)) tvAccount2.text = ctx.getString(R.string.to_account)
                refreshAccountIconForName(tvAccount.text.toString())
                refreshAccount2IconForName(tvAccount2.text.toString())
                customTransferRate = null
                customTargetAmount = null
                hasConfirmedExchangeRate = false
                // 转账模式下，spCurrency 作为汇率入口，禁用下拉改为点击弹窗
                updateCurrencySpinnerMode(isTransferMode = true)
            }
            3 -> {
                tvLabel?.text  = ctx.getString(R.string.from_account)
                tvLabel2?.text = ctx.getString(R.string.to_account)
                if (tvAccount.text == ctx.getString(R.string.select_asset) || tvAccount.text == ctx.getString(R.string.payment_account)) tvAccount.text = ctx.getString(R.string.from_account)
                if (tvAccount2.text.isEmpty() || tvAccount2.text == ctx.getString(R.string.select_to_account) || tvAccount2.text == ctx.getString(R.string.select_credit_card)) tvAccount2.text = ctx.getString(R.string.to_account)
                refreshAccountIconForName(tvAccount.text.toString())
                refreshAccount2IconForName(tvAccount2.text.toString())
                updateCurrencySpinnerMode(isTransferMode = false)
            }
            else -> {
                tvLabel?.text  = ctx.getString(R.string.select_account_label)
                if (tvAccount.text == ctx.getString(R.string.from_account) || tvAccount.text == ctx.getString(R.string.payment_account)) tvAccount.text = ctx.getString(R.string.select_asset)
                refreshAccountIconForName(tvAccount.text.toString())
                refreshAccount2IconForName(tvAccount2.text.toString())
                updateCurrencySpinnerMode(isTransferMode = false)
            }
        }
        updateCategoryBadge()
        updateSaveButtonState()
    }

    private fun setupCurrencySpinner() {
        val enabledCodes = CurrencyManager.getEnabledCurrencies(ctx).toMutableList().apply {
            if (!contains("CNY")) add(0, "CNY")
        }
        
        val adapter = object : ArrayAdapter<String>(ctx, android.R.layout.simple_spinner_item, enabledCodes) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val v = super.getView(position, convertView, parent) as TextView
                val code = enabledCodes[position]
                val info = CurrencyData.getInfo(code)
                v.text = info?.let { "${it.flagEmoji} ${it.code}" } ?: code
                v.textSize = 13f
                v.setTextColor(ctx.getColor(R.color.text_primary))
                v.gravity = Gravity.CENTER
                return v
            }
            override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View {
                val v = super.getDropDownView(position, convertView, parent) as TextView
                val code = enabledCodes[position]
                val info = CurrencyData.getInfo(code)
                v.text = info?.let { "${it.flagEmoji} ${it.code} · ${it.nameZh}" } ?: code
                v.textSize = 15f
                v.setPadding(32, 32, 32, 32)
                return v
            }
        }
        spCurrency.adapter = adapter
        
        val defaultIdx = enabledCodes.indexOf("CNY")
        if (defaultIdx >= 0) spCurrency.setSelection(defaultIdx)
        updateCurrencyPrefix(enabledCodes.getOrNull(defaultIdx.coerceAtLeast(0)) ?: "CNY")
        // 初始状态不设置 onItemSelectedListener，由 updateCurrencySpinnerMode 控制行为
    }

    private fun updateCurrencyPrefix(currencyCode: String?) {
        val code = currencyCode?.takeIf { it.isNotBlank() } ?: "CNY"
        val symbol = CurrencyData.getInfo(code)?.symbol ?: CurrencyManager.getSymbol(code)
        tvAmountCurrencyPrefix?.text = symbol.ifBlank { code }
    }

    /**
     * 切换 spCurrency 的交互模式：
     * - isTransferMode=true：禁用下拉，点击直接弹汇率窗口（作为汇率设置入口）
     * - isTransferMode=false：恢复正常 Spinner 下拉选择
     */
    private fun updateCurrencySpinnerMode(isTransferMode: Boolean) {
        if (isTransferMode) {
            // 移除下拉监听，改为整体点击弹汇率（仅 ACTION_UP 触发一次，避免多次弹窗）
            spCurrency.onItemSelectedListener = null
            spCurrency.setOnTouchListener { _, event ->
                if (event.action == android.view.MotionEvent.ACTION_UP) {
                    showExchangeDialog()
                }
                true  // 消费事件，阻止 Spinner 下拉
            }
        } else {
            spCurrency.setOnTouchListener(null)
            // 非转账模式：监听用户手动切换币种，重置跨币种汇率确认状态
            spCurrency.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    updateCurrencyPrefix(spCurrency.selectedItem as? String)
                    if (!isProgrammaticCurrencyChange) {
                        // 用户主动切换了币种，重置汇率确认状态，下次保存时重新弹汇率窗口
                        hasConfirmedCurrencyRate = false
                        customCurrencyTargetAmount = null
                        customCurrencyRate = null
                    }
                }
                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }
        }
    }

    private fun setupDefaults() {
        displayUiTime(defaultTimeMillis ?: System.currentTimeMillis())
        if (BookAccountManager.isBookCollapsed(ctx, selectedFormBook)) {
            selectedFormBook = BookAccountManager.getDefaultBook(ctx)
        }
        tvBook.text = selectedFormBook
    }

    /** B-06: 表单时间行只显示「MM-dd HH:mm」，秒数与年份不再挤占视觉。 */
    private val uiTimeShortFormat: SimpleDateFormat
        get() = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())

    private val uiTimeFullFormat: SimpleDateFormat
        get() = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())

    private fun displayUiTime(millis: Long) {
        uiTimeMillis = millis
        tvTime.text = uiTimeShortFormat.format(Date(millis))
        updateTimeQuickChipStates()
    }

    private fun displayUiTimeFromRaw(raw: String) {
        val millis = try {
            uiTimeFullFormat.parse(raw.trim())?.time
        } catch (_: Exception) {
            null
        }
        if (millis != null) {
            displayUiTime(millis)
        } else {
            tvTime.text = raw
            updateTimeQuickChipStates()
        }
    }

    private fun parseUiTimeToMillis(text: String): Long? {
        if (uiTimeMillis > 0L) return uiTimeMillis
        val value = text.trim()
        if (value.isEmpty()) return null
        return try {
            uiTimeFullFormat.parse(value)?.time
        } catch (e: Exception) {
            null
        }
    }

    private fun refreshAccount2IconForName(name: String) {
        val normalized = name.trim()
        if (normalized.isBlank() || normalized.contains(ctx.getString(R.string.select_asset).take(2)) || normalized == ctx.getString(R.string.to_account)) {
            resetAccount2IconToEmoji()
            return
        }
        scope.launch {
            val asset = withContext(Dispatchers.IO) {
                AppDatabase.getDatabase(ctx).assetDao().getAssetByName(normalized)
            }
            if (asset == null) {
                resetAccount2IconToEmoji()
                return@launch
            }
            tvAccount2Amount?.text = formatAssetBalance(asset)
            tvAccount2Amount?.visibility = View.VISIBLE
            if (asset.icon.isBlank()) {
                resetAccount2IconToEmoji()
                tvAccount2Amount?.text = formatAssetBalance(asset)
                tvAccount2Amount?.visibility = View.VISIBLE
                return@launch
            }
            tvAccount2IconEmoji?.visibility = View.GONE
            ivAccount2Icon?.let {
                // Bug 2 fix: clear both AppCompat imageTintList and ColorFilter before Glide loads full-color asset icon
                ImageViewCompat.setImageTintList(it, null)
                it.clearColorFilter()
                it.visibility = View.VISIBLE
                Glide.with(ctx)
                    .load(asset.icon)
                    .diskCacheStrategy(DiskCacheStrategy.AUTOMATIC)
                    .into(it)
            }
        }
    }

    private fun isAccountPlaceholder(name: String): Boolean {
        val text = name.trim()
        if (text.isEmpty()) return true
        // 仅精确匹配占位文案，避免误伤名称里含「选择」的真实资产
        return text == ctx.getString(R.string.select_asset) ||
            text == ctx.getString(R.string.select_asset_dialog) ||
            text == ctx.getString(R.string.from_account) ||
            text == ctx.getString(R.string.to_account) ||
            text == ctx.getString(R.string.payment_account) ||
            text == ctx.getString(R.string.default_account) ||
            text == ctx.getString(R.string.select_to_account) ||
            text == ctx.getString(R.string.select_from_account) ||
            text == ctx.getString(R.string.select_credit_card)
    }

    /** 占位文案归一为空字符串，避免「选择资产/默认账户」等被写入账单 */
    private fun sanitizeAccountNameForSave(name: String): String =
        name.trim().takeUnless { isAccountPlaceholder(it) }.orEmpty()

    /** 分类占位文案（选择分类等）归一为空字符串 */
    private fun sanitizeCategoryNameForSave(name: String): String {
        val text = name.trim()
        if (text.isEmpty()) return ""
        if (text == ctx.getString(R.string.select_category) ||
            text == ctx.getString(R.string.tap_select_category) ||
            text == ctx.getString(R.string.select_category_label)
        ) return ""
        return text
    }

    private fun adjustTypeByToAccount(toAccountName: String) {
        if (!isAssetFeatureEnabled || toAccountName.isBlank()) return
        scope.launch(Dispatchers.IO) {
            val selected = AppDatabase.getDatabase(ctx).assetDao().getAssetByName(toAccountName)
            withContext(Dispatchers.Main) {
                val currentPos = spType.selectedItemPosition
                if (selected?.assetCategory == Asset.CATEGORY_CREDIT_CARD && currentPos == 2) {
                    selectType(3)
                } else if (selected?.assetCategory != Asset.CATEGORY_CREDIT_CARD && currentPos == 3) {
                    selectType(2)
                }
            }
        }
    }

    private fun swapAccounts() {
        val currentType = spType.selectedItemPosition
        if (currentType != 2 && currentType != 3) return

        val fromRaw = tvAccount.text?.toString().orEmpty()
        val toRaw = tvAccount2.text?.toString().orEmpty()
        val fromName = fromRaw.takeUnless { isAccountPlaceholder(it) }.orEmpty()
        val toName = toRaw.takeUnless { isAccountPlaceholder(it) }.orEmpty()

        tvAccount.text = if (toName.isNotEmpty()) toName else ctx.getString(R.string.from_account)
        tvAccount2.text = if (fromName.isNotEmpty()) fromName else ctx.getString(R.string.to_account)
        refreshAccountIconForName(tvAccount.text?.toString().orEmpty())
        refreshAccount2IconForName(tvAccount2.text?.toString().orEmpty())

        customTransferRate = null
        customTargetAmount = null
        savedTransferRateForEdit = null
        hasConfirmedExchangeRate = false

        val newFromName = tvAccount.text?.toString().orEmpty().takeUnless { isAccountPlaceholder(it) }.orEmpty()
        if (Prefs.isShowMultiCurrency(ctx) && newFromName.isNotEmpty()) {
            scope.launch(Dispatchers.IO) {
                val selected = AppDatabase.getDatabase(ctx).assetDao().getAssetByName(newFromName)
                withContext(Dispatchers.Main) {
                    val accountCurrency = selected?.currency ?: "CNY"
                    setCurrency(accountCurrency)
                }
            }
        }

    }

    private fun setupListeners() {
        etMoney.setOnClickListener { showAmountKeypad() }
        etMoney.setOnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_UP) {
                showAmountKeypad()
            }
            false
        }
        etMoney.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) showAmountKeypad()
        }

        spType.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                onTypeChanged(position)
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        val segmentClickListener: (Int) -> Unit = { pos ->
            selectType(pos)
        }
        segTypeExpense?.setOnClickListener { segmentClickListener(0) }
        segTypeIncome?.setOnClickListener { segmentClickListener(1) }
        segTypeTransfer?.setOnClickListener { segmentClickListener(2) }
        segTypeRepayment?.setOnClickListener { segmentClickListener(3) }

        val clickListener = View.OnClickListener { v ->
            when (v.id) {
                R.id.layout_account, R.id.tv_account -> {
                    scope.launch(Dispatchers.IO) {
                        val assets = AppDatabase.getDatabase(ctx).assetDao().getAllAssetsList()
                        withContext(Dispatchers.Main) {
                            if (!isActivityAlive()) return@withContext
                            val isRepaymentMode = spType.selectedItemPosition == 3
                            val title = if (spType.selectedItemPosition == 2 || isRepaymentMode) ctx.getString(R.string.select_from_account) else ctx.getString(R.string.select_asset)
                            val assetFilter: ((Asset) -> Boolean)? = if (isRepaymentMode) {
                                    { asset -> asset.assetCategory != Asset.CATEGORY_CREDIT_CARD }
                                } else {
                                    null
                                }
                            val selectableAssets = assetFilter?.let { filter -> assets.filter(filter) } ?: assets
                            if (selectableAssets.isNotEmpty()) {
                                OverlayDialogs.showGridAssetPicker(ctx, tvAccount.text.toString(), title, assetFilter) { selectedName ->
                                    if (selectedName.isBlank()) {
                                        userPickedAccount1 = false
                                        // 清空资产：恢复占位文案，重置图标与汇率状态
                                        tvAccount.text = if (isRepaymentMode || spType.selectedItemPosition == 2) {
                                            ctx.getString(R.string.from_account)
                                        } else {
                                            ctx.getString(R.string.select_asset)
                                        }
                                        resetAccountIconToEmoji()
                                        customTransferRate = null
                                        customTargetAmount = null
                                        savedTransferRateForEdit = null
                                        hasConfirmedExchangeRate = false
                                        hasConfirmedCurrencyRate = false
                                        customCurrencyRate = null
                                        customCurrencyTargetAmount = null
                                        pendingInvestmentSchedule = null
                                        hasCheckedInvestmentSchedulePrompt = false
                                        return@showGridAssetPicker
                                    }
                                    userPickedAccount1 = true
                                    tvAccount.text = selectedName
                                    refreshAccountIconForName(selectedName)
                                    customTransferRate = null
                                    customTargetAmount = null
                                    savedTransferRateForEdit = null
                                    hasConfirmedExchangeRate = false
                                    hasConfirmedCurrencyRate = false
                                    customCurrencyRate = null
                                    customCurrencyTargetAmount = null
                                    pendingInvestmentSchedule = null
                                    hasCheckedInvestmentSchedulePrompt = false
                                    // 自动将 spCurrency 同步为转出账户（账户1）的货币
                                    if (Prefs.isShowMultiCurrency(ctx)) {
                                        scope.launch(Dispatchers.IO) {
                                            val selected = AppDatabase.getDatabase(ctx).assetDao().getAssetByName(selectedName)
                                            withContext(Dispatchers.Main) {
                                                val accountCurrency = selected?.currency ?: "CNY"
                                                setCurrency(accountCurrency)
                                            }
                                        }
                                    }
                                }
                            } else Utils.toast(ctx, ctx.getString(R.string.toast_add_asset_first))
                        }
                    }
                }
                R.id.layout_category, R.id.tv_category -> {
                    if (onCategoryClickIntercept?.invoke() == true) return@OnClickListener
                    if (!isActivityAlive()) return@OnClickListener
                    showCategoryPicker()
                }
                R.id.layout_account_2, R.id.tv_account_2 -> {
                    scope.launch(Dispatchers.IO) {
                        val assets = AppDatabase.getDatabase(ctx).assetDao().getAllAssetsList()
                        withContext(Dispatchers.Main) {
                            if (!isActivityAlive()) return@withContext
                            val isRepaymentMode = spType.selectedItemPosition == 3
                            val title = if (isRepaymentMode) ctx.getString(R.string.select_repayment_credit_card) else ctx.getString(R.string.select_to_account)
                            val assetFilter: ((Asset) -> Boolean)? = if (isRepaymentMode) {
                                    { asset -> asset.assetCategory == Asset.CATEGORY_CREDIT_CARD }
                                } else {
                                    null
                                }
                            val selectableAssets = assetFilter?.let { filter -> assets.filter(filter) } ?: assets
                            if (selectableAssets.isNotEmpty()) {
                                OverlayDialogs.showGridAssetPicker(ctx, tvAccount2.text.toString(), title, assetFilter) { selectedName ->
                                    if (selectedName.isBlank()) {
                                        // 清空转入账户：恢复占位文案，重置图标与汇率状态
                                        tvAccount2.text = ctx.getString(R.string.to_account)
                                        resetAccount2IconToEmoji()
                                        customTransferRate = null
                                        customTargetAmount = null
                                        savedTransferRateForEdit = null
                                        hasConfirmedExchangeRate = false
                                        pendingInvestmentSchedule = null
                                        hasCheckedInvestmentSchedulePrompt = false
                                        return@showGridAssetPicker
                                    }
                                    tvAccount2.text = selectedName
                                    refreshAccount2IconForName(selectedName)
                                    customTransferRate = null
                                    customTargetAmount = null
                                    savedTransferRateForEdit = null
                                    hasConfirmedExchangeRate = false
                                    pendingInvestmentSchedule = null
                                    hasCheckedInvestmentSchedulePrompt = false
                                    adjustTypeByToAccount(selectedName)
                                }
                            } else Utils.toast(ctx, ctx.getString(R.string.toast_add_asset_first))
                        }
                    }
                }
            }
        }

        layoutAccount.setOnClickListener(clickListener)
        tvAccount.setOnClickListener(clickListener)
        layoutCategory.setOnClickListener(clickListener)
        tvCategory.setOnClickListener(clickListener)
        layoutAccount2.setOnClickListener(clickListener)
        tvAccount2.setOnClickListener(clickListener)

        // Apply consistent press feedback to all form rows
        layoutAccount.applyFormRowPressFeedback()
        layoutCategory.applyFormRowPressFeedback()
        layoutAccount2.applyFormRowPressFeedback()
        layoutBook.applyFormRowPressFeedback()

        btnSwapAccounts?.setOnClickListener {
            swapAccounts()
        }
        btnSwapAccounts?.applyFormRowPressFeedback()

        // 分类行右侧"退款"标签：点击进入退款模式
        tvRefundToggle?.setOnClickListener {
            if (!isActivityAlive()) return@setOnClickListener
            enterRefundMode()
        }
        tvRefundToggle?.applyFormRowPressFeedback()

        // 退款来源账单行：整行点击弹出账单选择（全账本近30天，可跨账本）
        layoutRefundSource?.setOnClickListener {
            if (!isActivityAlive()) return@setOnClickListener
            showRefundSourcePicker()
        }

        // 退款行右侧"取消退款"标签：点击退出退款模式
        tvRefundBadge?.setOnClickListener {
            if (!isActivityAlive()) return@setOnClickListener
            exitRefundMode()
        }

        rootView.findViewById<View>(R.id.layout_time)?.setOnClickListener {
            val initialTimeMillis = parseUiTimeToMillis(tvTime.text?.toString().orEmpty())
            if (isActivityAlive()) {
                OverlayDialogs.showCustomTimePicker(ctx, initialTimeMillis = initialTimeMillis) {
                    displayUiTimeFromRaw(it)
                }
            }
        }
        rootView.findViewById<View>(R.id.layout_time)?.applyFormRowPressFeedback()
        btnTimeToday?.setOnClickListener {
            applyQuickDateOffset(daysOffset = 0)
        }
        btnTimeYesterday?.setOnClickListener {
            applyQuickDateOffset(daysOffset = -1)
        }
        layoutBook.setOnClickListener {
            showBookPickerDialog()
        }
        btnSave.setOnClickListener { v ->
            triggerSaveClick(v, collapseKeypad = false)
        }
        btnCancel.setOnClickListener {
            hideAmountKeypad()
            hideAiConfirmBar()
            if (isProcessingPendingBillQueue) {
                if (pendingBills.isNotEmpty()) {
                    Utils.toast(ctx, ctx.getString(R.string.toast_bill_skipped_next))
                    processNextPendingBill()
                } else {
                    isProcessingPendingBillQueue = false
                    updateQueueActionUi()
                    Utils.toast(ctx, ctx.getString(R.string.toast_bill_skipped))
                    onCloseRequest(true)
                }
            } else {
                if (pendingBills.isNotEmpty()) {
                    pendingBills.clear()
                    Utils.toast(ctx, ctx.getString(R.string.toast_multi_bill_canceled))
                }
                onCloseRequest(false)
            }
        }
        layoutAiTextEntry.setOnClickListener {
            hideAmountKeypad()
            aiAssistant.showInputPanel(hideStreamText = true) { fillDataToUi(it) }
        }
        // btnVoice 的触摸逻辑由 VoiceInputHandler.setupVoiceButton 接管，此处不设置 OnClickListener

        tvSaveDisabledHint?.setOnClickListener {
            showCategoryPicker()
        }
        btnAiChangeCategory?.setOnClickListener {
            showCategoryPicker()
        }
        btnAiConfirmSave?.setOnClickListener {
            hideAiConfirmBar()
            isSaving = true
            performSaveWithLock()
        }

        // 备注输入框：回车键收起输入法，不换行；聚焦备注/手续费时自动收起自定义数字键盘，避免与系统输入法冲突
        etRemark.dismissKeyboardOnEnter()
        installImeCloseWatcher()
        installRemarkFocusKeypadCollapse()
        etRemark.setOnClickListener { hideAmountKeypad() }
        etFee.setOnClickListener { hideAmountKeypad() }
        etRemark.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                hideAiConfirmBar()
                updateSaveButtonState()
                updateRemarkExpandIndicator()
                if (!suppressRemarkCallback) {
                    onRemarkChanged?.invoke(s?.toString().orEmpty())
                }
            }
        })
        btnExpandRemark?.setOnClickListener { showExpandRemarkDialog() }
        updateRemarkExpandIndicator()
        updateCategoryBadge()
        updateSaveButtonState()
    }

    private fun updateRemarkExpandIndicator() {
        val text = etRemark.text?.toString().orEmpty()
        val highlighted = text.length >= 14 || text.contains('\n')
        val tintColor = ContextCompat.getColor(
            ctx,
            if (highlighted) R.color.ai_accent else R.color.text_tertiary
        )
        btnExpandRemark?.let {
            androidx.core.widget.ImageViewCompat.setImageTintList(
                it,
                android.content.res.ColorStateList.valueOf(tintColor)
            )
        }
    }

    private fun showExpandRemarkDialog() {
        val view = LayoutInflater.from(ctx).inflate(R.layout.dialog_edit_remark, null)
        val tvCount = view.findViewById<TextView>(R.id.tv_remark_char_count)
        val etMulti = view.findViewById<EditText>(R.id.et_remark_multiline)
        val btnClear = view.findViewById<View>(R.id.btn_remark_clear)
        val btnCancel = view.findViewById<View>(R.id.btn_remark_cancel)
        val btnDone = view.findViewById<View>(R.id.btn_remark_done)

        val initial = etRemark.text?.toString().orEmpty()
        etMulti.setText(initial)
        etMulti.setSelection(initial.length)
        tvCount.text = "${initial.length} 字"

        etMulti.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                tvCount.text = "${s?.length ?: 0} 字"
            }
        })

        val dialog = AlertDialog.Builder(ctx)
            .setView(view)
            .create()

        btnClear.setOnClickListener {
            etMulti.setText("")
            etMulti.requestFocus()
        }
        btnCancel.setOnClickListener { dialog.dismiss() }
        btnDone.setOnClickListener {
            val updated = etMulti.text?.toString().orEmpty()
            etRemark.setText(updated)
            etRemark.setSelection(updated.length.coerceAtMost(etRemark.text?.length ?: 0))
            updateRemarkExpandIndicator()
            dialog.dismiss()
        }

        OverlayDialogs.showOverlayCenterDialog(
            dialog = dialog,
            ctx = ctx,
            widthRatio = 0.90f,
            cancelOnTouchOutside = true,
            useSolidPanelBackground = true
        )
        etMulti.post {
            etMulti.requestFocus()
            val imm = ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.showSoftInput(etMulti, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    /** 输入法从可见变为收起时回调一次（用户按返回键/手势收起键盘）。 */
    private fun installImeCloseWatcher() {
        var wasVisible = false
        rootView.viewTreeObserver.addOnGlobalLayoutListener {
            val rect = Rect()
            rootView.getWindowVisibleDisplayFrame(rect)
            val height = rootView.rootView.height
            val visible = height > 0 &&
                height - rect.bottom > (120 * ctx.resources.displayMetrics.density).toInt()
            if (wasVisible && !visible) {
                onImeClosed?.invoke()
            }
            wasVisible = visible
        }
    }

    /**
     * 监听全局焦点变化：当备注或手续费输入框获得焦点时，收起自定义计算器键盘，
     * 避免与系统输入法抢高度；同时不覆写外部控制器设置的 OnFocusChangeListener。
     */
    private fun installRemarkFocusKeypadCollapse() {
        val listener = ViewTreeObserver.OnGlobalFocusChangeListener { _, newFocus ->
            if (newFocus === etRemark || newFocus === etFee) {
                hideAmountKeypad()
            }
        }
        globalFocusListener = listener
        rootView.viewTreeObserver.addOnGlobalFocusChangeListener(listener)
    }

    private fun setupAmountKeypad() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            etMoney.showSoftInputOnFocus = false
        }
        etMoney.isLongClickable = true
        etMoney.isCursorVisible = false

        val keypadView = rootView.findViewById<View>(R.id.layout_amount_keypad) ?: return
        amountKeypadView = keypadView

        val inlinePreview = rootView.findViewById<TextView>(R.id.tv_amount_expr_preview)
            ?: keypadView.findViewById(R.id.tv_amount_preview)
        val keypad = AmountKeypad(
            container = keypadView,
            editText = etMoney,
            hapticsEnabled = { Prefs.isVibrateFeedbackEnabled(ctx) },
            // 确定键在主表单兼具 "="（求值）与 "确定"（收起键盘回表单）行为
            requireValidInputForConfirm = false,
            previewView = inlinePreview
        )
        keypad.onStateChanged = { updateKeypadConfirmButton() }
        keypad.confirmButton?.setOnClickListener { confirmAmountInput() }
        keypad.refresh()
        amountKeypad = keypad

        // 默认收起计算器键盘，表单主体与底部操作栏可见
        isAmountKeypadVisible = false
        resetBodyKeypadStageToForm()
        if (layoutAiConfirmBar?.visibility != View.VISIBLE && directResultInfo == null) {
            layoutFormActions?.visibility = View.VISIBLE
        }
        updateKeypadConfirmButton()
    }

    private fun resetBodyKeypadStageToForm() {
        keypadTransitionAnimator?.cancel()
        keypadTransitionAnimator = null
        amountKeypadView?.apply {
            visibility = View.GONE
            alpha = 1f
            translationY = 0f
        }
        formBodyView?.apply {
            visibility = View.VISIBLE
            alpha = 1f
            translationY = 0f
        }
    }

    private fun applyQuickDateOffset(daysOffset: Int) {
        val currentMillis = parseUiTimeToMillis(tvTime.text?.toString().orEmpty()) ?: System.currentTimeMillis()
        val timeCal = Calendar.getInstance().apply { timeInMillis = currentMillis }
        val targetCal = Calendar.getInstance().apply {
            add(Calendar.DAY_OF_YEAR, daysOffset)
            set(Calendar.HOUR_OF_DAY, timeCal.get(Calendar.HOUR_OF_DAY))
            set(Calendar.MINUTE, timeCal.get(Calendar.MINUTE))
            set(Calendar.SECOND, timeCal.get(Calendar.SECOND))
        }
        displayUiTime(targetCal.timeInMillis)
    }

    private fun updateTimeQuickChipStates() {
        val millis = parseUiTimeToMillis(tvTime.text?.toString().orEmpty()) ?: return
        val chip = Companion.resolveQuickDateChip(millis)
        val activeTextColor = ctx.getColor(R.color.on_brand_primary)
        val idleTextColor = ctx.getColor(R.color.text_secondary)
        btnTimeToday?.apply {
            val isToday = chip == QuickDateChip.TODAY
            if (isToday) setBackgroundResource(R.drawable.bg_time_quick_chip_active)
            else setBackgroundColor(Color.TRANSPARENT)
            setTextColor(if (isToday) activeTextColor else idleTextColor)
            setTypeface(null, if (isToday) Typeface.BOLD else Typeface.NORMAL)
        }
        btnTimeYesterday?.apply {
            val isYesterday = chip == QuickDateChip.YESTERDAY
            if (isYesterday) setBackgroundResource(R.drawable.bg_time_quick_chip_active)
            else setBackgroundColor(Color.TRANSPARENT)
            setTextColor(if (isYesterday) activeTextColor else idleTextColor)
            setTypeface(null, if (isYesterday) Typeface.BOLD else Typeface.NORMAL)
        }
    }

    private fun showAmountKeypad() {
        hideSystemImeIfOpen()
        etRemark.clearFocus()
        etFee.clearFocus()
        etMoney.isCursorVisible = true
        val keypad = amountKeypadView ?: return
        val formBody = formBodyView ?: return
        if (isAmountKeypadVisible) return
        // 进入编辑态前去掉格式化补出的尾零：12.00 -> 12，续写补尾数不再被多余小数挡住
        amountKeypad?.normalizeForEditing()
        // DIRECT 结果条不挡键盘：键盘展开时暂隐藏，收起后恢复。
        directResultBar?.visibility = View.GONE
        isAmountKeypadVisible = true
        updateKeypadConfirmButton()

        keypadTransitionAnimator?.cancel()
        val targetHeight = formBody.height.takeIf { it > 0 } ?: dp(280)
        keypad.layoutParams = keypad.layoutParams.apply { height = targetHeight }

        if (!formBody.isLaidOut) {
            keypad.visibility = View.VISIBLE
            keypad.alpha = 1f
            keypad.translationY = 0f
            formBody.visibility = View.INVISIBLE
            formBody.alpha = 1f
            formBody.translationY = 0f
            return
        }

        val formSlidePx = dp(6).toFloat()
        val keypadSlidePx = dp(10).toFloat()
        keypad.visibility = View.VISIBLE
        keypad.alpha = 0f
        keypad.translationY = keypadSlidePx
        formBody.visibility = View.VISIBLE
        formBody.alpha = 1f
        formBody.translationY = 0f

        keypadTransitionAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = KEYPAD_ANIM_DURATION_MS
            interpolator = formTransitionInterpolator
            addUpdateListener { va ->
                val f = va.animatedValue as Float
                formBody.alpha = 1f - f
                formBody.translationY = -formSlidePx * f
                keypad.alpha = f
                keypad.translationY = keypadSlidePx * (1f - f)
            }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                }
                override fun onAnimationEnd(animation: Animator) {
                    keypadTransitionAnimator = null
                    if (!cancelled) {
                        formBody.visibility = View.INVISIBLE
                        formBody.alpha = 1f
                        formBody.translationY = 0f
                        keypad.alpha = 1f
                        keypad.translationY = 0f
                    }
                }
            })
            start()
        }
    }

    fun hideAmountKeypad() {
        if (!isAmountKeypadVisible) return
        amountKeypad?.normalize()
        closeAmountKeypad()
    }

    fun handleBackPressed(): Boolean {
        if (isAmountKeypadVisible) {
            // 返回键只收起键盘；表达式可求值时规整为结果，不提交账单
            hideAmountKeypad()
            return true
        }
        if (directResultBar?.visibility == View.VISIBLE && directResultInfo != null) {
            dismissDirectResultBar()
            return true
        }
        if (layoutAiConfirmBar?.visibility == View.VISIBLE) {
            hideAiConfirmBar()
            return true
        }
        return false
    }

    private fun closeAmountKeypad() {
        isAmountKeypadVisible = false
        amountKeypad?.close()
        etMoney.isCursorVisible = false
        etMoney.clearFocus()
        // 键盘收起后恢复 DIRECT 结果条（若尚未关闭）。
        if (directResultInfo != null) {
            directResultBar?.visibility = View.VISIBLE
        }
        val keypad = amountKeypadView ?: return
        val formBody = formBodyView ?: return

        keypadTransitionAnimator?.cancel()

        if (!formBody.isLaidOut && !keypad.isLaidOut) {
            keypad.visibility = View.GONE
            keypad.alpha = 1f
            keypad.translationY = 0f
            formBody.visibility = View.VISIBLE
            formBody.alpha = 1f
            formBody.translationY = 0f
            return
        }

        val formSlidePx = dp(6).toFloat()
        val keypadSlidePx = dp(10).toFloat()
        formBody.visibility = View.VISIBLE
        formBody.alpha = 0f
        formBody.translationY = -formSlidePx

        keypadTransitionAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = KEYPAD_ANIM_DURATION_MS
            interpolator = formTransitionInterpolator
            addUpdateListener { va ->
                val f = va.animatedValue as Float
                keypad.alpha = 1f - f
                keypad.translationY = keypadSlidePx * f
                formBody.alpha = f
                formBody.translationY = -formSlidePx * (1f - f)
            }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                }
                override fun onAnimationEnd(animation: Animator) {
                    keypadTransitionAnimator = null
                    if (!cancelled) {
                        keypad.visibility = View.GONE
                        keypad.alpha = 1f
                        keypad.translationY = 0f
                        formBody.alpha = 1f
                        formBody.translationY = 0f
                    }
                }
            })
            start()
        }
    }

    private fun hideSystemImeIfOpen() {
        val imm = ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        imm.hideSoftInputFromWindow(rootView.windowToken, 0)
    }

    private fun updateKeypadConfirmButton() {
        val btn = amountKeypad?.confirmButton as? TextView ?: return
        val raw = etMoney.text?.toString().orEmpty()
        when (Companion.resolveKeypadConfirmAction(raw)) {
            KeypadConfirmAction.EQUALS -> {
                btn.text = "="
                val valid = amountKeypad?.isValid() == true
                btn.isEnabled = valid
                btn.alpha = if (valid) 1.0f else 0.45f
            }
            KeypadConfirmAction.CONFIRM -> {
                btn.text = ctx.getString(R.string.confirm_action)
                btn.isEnabled = true
                btn.alpha = 1.0f
            }
        }
    }

    private fun confirmAmountInput() {
        val raw = etMoney.text?.toString().orEmpty()
        if (Companion.resolveKeypadConfirmAction(raw) == KeypadConfirmAction.EQUALS) {
            if (Prefs.isVibrateFeedbackEnabled(ctx)) {
                amountKeypadView?.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            }
            if (amountKeypad?.isValid() == true) {
                amountKeypad?.normalize()
            }
            return
        }
        if (Prefs.isVibrateFeedbackEnabled(ctx)) {
            amountKeypad?.confirmButton?.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        }
        hideAmountKeypad()
    }

    private fun triggerSaveClick(view: View?, collapseKeypad: Boolean) {
        if (collapseKeypad) {
            hideAmountKeypad()
        }
        if (onSaveClickIntercept?.invoke() == true) {
            return
        }
        if (isSaveBlockedByPendingRule()) {
            Utils.toast(ctx, ctx.getString(R.string.please_select_category))
            showCategoryPicker()
            return
        }
        if (view == null) {
            handleSave()
            return
        }
        view.animate().cancel()
        view.animate()
            .scaleX(0.93f)
            .scaleY(0.93f)
            .setDuration(80L)
            .setInterpolator(com.taostudio.tapaccounting.ui.common.UiMotion.EXIT_EASING)
            .withEndAction {
                view.animate()
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(120L)
                    .setInterpolator(com.taostudio.tapaccounting.ui.common.UiMotion.STANDARD_EASING)
                    .withEndAction { handleSave() }
                    .start()
            }
            .start()
    }

    private fun parseAmountInput(): Double? {
        val raw = etMoney.text?.toString()?.trim().orEmpty()
        if (raw.isEmpty()) return null
        return AmountExpression.evaluate(raw)
    }

    /** 进入退款模式：隐藏分类行，显示退款来源账单行 */
    private fun enterRefundMode() {
        beginFormTransition()
        isRefundMode = true
        layoutCategory.visibility = View.GONE
        layoutRefundSource?.visibility = View.VISIBLE
        rootView.findViewById<View?>(R.id.line_refund_source)?.visibility = View.VISIBLE
    }

    /** 退款来源选择器（退款行点击 / 保存拦截共用）。 */
    private fun showRefundSourcePicker() {
        if (!isActivityAlive()) return
        OverlayDialogs.showRefundBillPickerDialog(
            ctx = ctx,
            onConfirm = { chosenBill -> applyRefundSource(chosenBill) },
        )
    }

    /**
     * P0-4：退款模式没选原账单时拦截保存，弹退款选择器让用户选，禁止普通落账。
     * 返回 true 表示已拦截（调用方直接 return）。
     * 只有显式退出退款模式（点「取消退款」/ clearRefundSource）后才按普通收入走。
     */
    private fun interceptUnlinkedRefundIfNeeded(): Boolean {
        if (!Companion.shouldInterceptUnlinkedRefund(isRefundMode, selectedRefundSourceBill != null)) {
            return false
        }
        Utils.toast(ctx, "退款需先关联原消费账单")
        showRefundSourcePicker()
        return true
    }

    /**
     * 供待记页/气泡预填或用户选账单后复用：进入退款模式并显示原账单。
     *
     * @param fillAmount 金额为空时是否用原账单金额填入
     * @param fillAsset 账户为空时是否用原账单账户填入
     * @param fillCategory 分类为空时是否用原账单分类填入
     */
    fun applyRefundSource(
        bill: com.taostudio.tapaccounting.data.local.entity.Bill,
        fillAmount: Boolean = true,
        fillAsset: Boolean = true,
        fillCategory: Boolean = true,
        editingExistingRefund: Boolean = false,
    ) {
        selectedRefundSourceBill = bill
        // 跨账本：表单账本跟随原支出账本，用户仍可手动再改，保存用最终账本。
        if (bill.bookName.isNotBlank() && bill.bookName != selectedFormBook) {
            selectedFormBook = BookAccountManager.resolveWritableBook(ctx, bill.bookName)
            tvBook.text = selectedFormBook
            Utils.toast(ctx, ctx.getString(R.string.refund_book_switched_fmt, selectedFormBook))
        }
        enterRefundMode()
        val df = java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault())
        val symbol = com.taostudio.tapaccounting.logic.CurrencyManager.getSymbol(bill.currency)
        val sourceTime = if (bill.time in 1..9_999_999_999L) bill.time * 1000L else bill.time
        val baseAmount = maxOf(bill.originalAmount, bill.amount)
        val currentAmount = parseAmountInput() ?: 0.0
        val alreadyTotal = (baseAmount - bill.amount).coerceAtLeast(0.0)
        val alreadyRefunded = if (editingExistingRefund) {
            (alreadyTotal - currentAmount).coerceAtLeast(0.0)
        } else {
            alreadyTotal
        }
        val remaining = if (editingExistingRefund) bill.amount + currentAmount else bill.amount
        val summary = "原账单：${bill.categoryName.ifEmpty { ctx.getString(R.string.uncategorized) }} " +
            "${df.format(java.util.Date(sourceTime))}  $symbol${AmountExpression.format(baseAmount)}\n" +
            "已退 ${symbol}${AmountExpression.format(alreadyRefunded)} · " +
            "还可退 ${symbol}${AmountExpression.format(remaining)} · " +
            "本次 ${symbol}${AmountExpression.format(currentAmount)}"
        tvRefundSourceBill?.text = summary
        tvRefundSourceBill?.setTextColor(ctx.getColor(R.color.danger_color))
        if (fillAmount) {
            if (currentAmount == 0.0) {
                etMoney.setText(AmountExpression.format(bill.amount))
            }
        }
        if (fillAsset &&
            (tvAccount.text.toString().contains(ctx.getString(R.string.select_asset).take(2)) ||
                tvAccount.text.isBlank())
        ) {
            tvAccount.text = bill.accountName
            refreshAccountIconForName(bill.accountName)
        }
        if (fillCategory) {
            val baseCategory = bill.categoryName
                .removePrefix("退款：")
                .removePrefix("退款·")
                .trim()
            tvCategory.text = baseCategory
            refreshCategoryIconForSelection(baseCategory)
        }
    }

    /** 显式退出退款模式（例如用户改回普通收入）。 */
    fun clearRefundSource() {
        fillGeneration++
        if (isRefundMode) exitRefundMode()
    }

    fun isInRefundMode(): Boolean = isRefundMode

    /** 退出退款模式：显示分类行，隐藏退款来源账单行，清空退款选择 */
    private fun exitRefundMode() {
        beginFormTransition()
        isRefundMode = false
        layoutCategory.visibility = View.VISIBLE
        layoutRefundSource?.visibility = View.GONE
        rootView.findViewById<View?>(R.id.line_refund_source)?.visibility = View.GONE
        selectedRefundSourceBill = null
        tvRefundSourceBill?.text = ctx.getString(R.string.select_refund_bill)
        tvRefundSourceBill?.setTextColor(ctx.getColor(R.color.text_secondary))
    }

    private fun showBookPickerDialog() {
        val books = BookAccountManager.getBookAccounts(ctx)
        if (books.isEmpty()) return
        OverlayDialogs.showBookPickerDialog(ctx, books, selectedFormBook) { chosen ->
            selectedFormBook = BookAccountManager.resolveWritableBook(ctx, chosen)
            tvBook.text = selectedFormBook
        }
    }

    /** 检查 ctx 对应的 Activity 是否仍然存活（防止 BadTokenException） */
    private fun isActivityAlive(): Boolean {
        if (ctx !is android.app.Activity) return true  // 非 Activity ctx（如悬浮窗）跳过检查
        return !ctx.isFinishing && !ctx.isDestroyed
    }

    private fun showExchangeDialog() {
        val money = parseAmountInput() ?: 0.0
        scope.launch(Dispatchers.IO) {
            val db = AppDatabase.getDatabase(ctx)
            val accountName1 = tvAccount.text.toString()
            val accountName2 = tvAccount2.text.toString()
            val asset1 = db.assetDao().getAssetByName(accountName1)
            val asset2 = if (accountName2 != ctx.getString(R.string.select_to_account) && accountName2 != ctx.getString(R.string.to_account) && accountName2.isNotEmpty())
                db.assetDao().getAssetByName(accountName2) else null
            
            val sourceCurrency = asset1?.currency?.takeIf { it.isNotEmpty() } ?: "CNY"
            val targetCurrency = asset2?.currency?.takeIf { it.isNotEmpty() } ?: "CNY"
            
            withContext(Dispatchers.Main) {
                val currentSpinnerCurrency = spCurrency.selectedItem as? String ?: "CNY"
                if (currentSpinnerCurrency != sourceCurrency) {
                    setCurrency(sourceCurrency)
                }
                // 如果转出账户和转入账户的币种相同，无需确认汇率，直接标记已确认
                if (sourceCurrency == targetCurrency) {
                    customTargetAmount = money
                    customTransferRate = 1.0
                    hasConfirmedExchangeRate = true
                } else {
                    // 币种不同，弹出汇率确认对话框
                    // 本对话框确认后不自动保存；dismiss（确认/取消）时释放 isSaving
                    OverlayDialogs.showExchangeRateDialog(
                        ctx,
                        money,
                        sourceCurrency,
                        targetCurrency,
                        customTransferRate ?: savedTransferRateForEdit,
                        onConfirm = { src, tgt, rate ->
                            etMoney.setText(AmountExpression.format(src))
                            customTargetAmount = tgt
                            customTransferRate = rate
                            hasConfirmedExchangeRate = true
                        },
                        onDismissed = { isSaving = false }
                    )
                }
            }
        }
    }

    /**
     * 支出/收入跨币种汇率确认弹窗。
     * 上方：用户选择的记账币种（spCurrency）。
     * 下方：账户自身币种（asset1.currency）。
     * 用户确认后，实际从账户扣减 customCurrencyTargetAmount（账户币种金额）。
     * 若用户再次点击 spCurrency 切换，会重置状态并重新弹出此窗口。
     */
    private fun showCurrencyExchangeDialog(onConfirmed: () -> Unit) {
        val money = parseAmountInput() ?: 0.0
        val selectedCurrency = spCurrency.selectedItem as? String ?: "CNY"
        scope.launch(Dispatchers.IO) {
            val db = AppDatabase.getDatabase(ctx)
            val accountName1 = tvAccount.text.toString()
            val asset1 = db.assetDao().getAssetByName(accountName1)
            val assetCurrency = asset1?.currency?.takeIf { it.isNotEmpty() } ?: "CNY"
            withContext(Dispatchers.Main) {
                var confirmedContinue = false
                OverlayDialogs.showExchangeRateDialog(
                    ctx,
                    money,
                    selectedCurrency,
                    assetCurrency,
                    customCurrencyRate,
                    onConfirm = { src, tgt, rate ->
                        // tgt = 账户币种的实际扣减金额
                        customCurrencyTargetAmount = tgt
                        customCurrencyRate = if (src != 0.0) rate else customCurrencyRate
                        hasConfirmedCurrencyRate = true
                        confirmedContinue = true
                        onConfirmed()
                    },
                    onDismissed = {
                        // 取消时释放锁；确认继续保存时保持锁直至写路径 finally 复位
                        if (!confirmedContinue) isSaving = false
                    },
                    isTransfer = false
                )
            }
        }
    }

    private fun showInvestmentScheduleDialog(
        transferTime: Long,
        targetName: String,
        annualInterestRate: Double,
        previousAnnualInterestRate: Double?,
        previousSettlementCycle: Int?,
        onConfirm: (InvestmentInterestService.InvestmentSchedule) -> Unit
    ) {
        val safeContext = ctx
        if (safeContext is Activity && safeContext.isFinishing) return

        val themeContext = ContextThemeWrapper(safeContext, R.style.Theme_TapAccounting)
        val content = LinearLayout(themeContext).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(10), dp(22), dp(4))
        }
        content.addView(TextView(themeContext).apply {
            text = ctx.getString(R.string.investment_transfer_hint, targetName)
            setTextColor(ctx.getColor(R.color.text_secondary))
            textSize = 14f
        })

        val rateRow = LinearLayout(themeContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(16), 0, dp(4))
        }
        rateRow.addView(TextView(themeContext).apply {
            text = ctx.getString(R.string.annual_interest_rate)
            textSize = 16f
            setTextColor(ctx.getColor(R.color.text_primary))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        val etAnnualRate = EditText(themeContext).apply {
            setSingleLine(true)
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or
                android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL or
                android.text.InputType.TYPE_NUMBER_FLAG_SIGNED
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            hint = ctx.getString(R.string.optional)
            textSize = 16f
            setTextColor(ctx.getColor(R.color.text_primary))
            setHintTextColor(ctx.getColor(R.color.text_tertiary))
            background = null
            if (annualInterestRate != 0.0) setText(AmountFormatHelper.formatRate(annualInterestRate))
            layoutParams = LinearLayout.LayoutParams(dp(96), LinearLayout.LayoutParams.WRAP_CONTENT)
        }

        var usePreviousRate = previousAnnualInterestRate != null
        previousAnnualInterestRate?.let { previousRate ->
            val rateModeGroup = RadioGroup(themeContext).apply {
                orientation = RadioGroup.VERTICAL
                setPadding(0, dp(14), 0, dp(2))
            }
            val previousId = View.generateViewId()
            val newId = View.generateViewId()
            rateModeGroup.addView(RadioButton(themeContext).apply {
                id = previousId
                text = ctx.getString(R.string.investment_rate_use_previous, AmountFormatHelper.formatRate(previousRate))
                textSize = 15f
                setTextColor(ctx.getColor(R.color.text_primary))
                isChecked = true
            })
            rateModeGroup.addView(RadioButton(themeContext).apply {
                id = newId
                text = ctx.getString(R.string.investment_rate_use_new)
                textSize = 15f
                setTextColor(ctx.getColor(R.color.text_primary))
            })
            rateModeGroup.setOnCheckedChangeListener { _, checkedId ->
                usePreviousRate = checkedId == previousId
                etAnnualRate.isEnabled = !usePreviousRate
                if (usePreviousRate) {
                    etAnnualRate.setText(AmountFormatHelper.formatRate(previousRate))
                } else if (annualInterestRate != 0.0) {
                    etAnnualRate.setText(AmountFormatHelper.formatRate(annualInterestRate))
                } else {
                    etAnnualRate.text = null
                }
            }
            content.addView(rateModeGroup)
            etAnnualRate.isEnabled = false
            etAnnualRate.setText(AmountFormatHelper.formatRate(previousRate))
        }

        rateRow.addView(etAnnualRate)
        rateRow.addView(TextView(themeContext).apply {
            text = "%"
            textSize = 16f
            setTextColor(ctx.getColor(R.color.text_secondary))
            setPadding(dp(4), 0, 0, 0)
        })
        content.addView(rateRow)
        content.addView(TextView(themeContext).apply {
            text = ctx.getString(R.string.interest_rate_hint)
            setTextColor(ctx.getColor(R.color.text_tertiary))
            textSize = 12f
            gravity = Gravity.END
        })

        val cycleOptions = InvestmentInterestService.cycleOptions()
        val cycleRow = LinearLayout(themeContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(14), 0, dp(4))
        }
        cycleRow.addView(TextView(themeContext).apply {
            text = ctx.getString(R.string.investment_settlement_cycle)
            textSize = 16f
            setTextColor(ctx.getColor(R.color.text_primary))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        val cycleSpinner = Spinner(themeContext).apply {
            adapter = ArrayAdapter(
                themeContext,
                android.R.layout.simple_spinner_dropdown_item,
                cycleOptions.map { it.first }
            )
            val initialCycle = previousSettlementCycle ?: com.taostudio.tapaccounting.data.local.entity.InvestmentLot.CYCLE_DAILY
            setSelection(cycleOptions.indexOfFirst { it.second == initialCycle }.coerceAtLeast(0))
        }
        cycleRow.addView(cycleSpinner, LinearLayout.LayoutParams(dp(116), LinearLayout.LayoutParams.WRAP_CONTENT))
        content.addView(cycleRow)

        var startEarningAt = InvestmentInterestService.plusDays(
            InvestmentInterestService.startOfDay(transferTime),
            1
        )

        lateinit var startRow: TextView
        lateinit var payoutRow: TextView

        fun bindRow(row: TextView, label: String, value: Long) {
            row.text = "$label    ${formatDateForSchedule(value)}"
        }
        fun refreshPayoutRow() {
            val cycle = cycleOptions[cycleSpinner.selectedItemPosition.coerceAtLeast(0)].second
            val firstPayoutAt = InvestmentInterestService.firstPayoutFor(startEarningAt, cycle)
            bindRow(payoutRow, ctx.getString(R.string.earning_first_payout), firstPayoutAt)
        }

        startRow = TextView(themeContext).apply {
            textSize = 16f
            setTextColor(ctx.getColor(R.color.text_primary))
            setPadding(0, dp(16), 0, dp(8))
            bindRow(this, ctx.getString(R.string.start_calculate_earning), startEarningAt)
            setOnClickListener {
                showOverlayFriendlyDatePicker(
                    initialTimeMillis = startEarningAt,
                    minTimeMillis = InvestmentInterestService.startOfDay(transferTime)
                ) { selected ->
                    startEarningAt = InvestmentInterestService.startOfDay(selected)
                    bindRow(startRow, ctx.getString(R.string.start_calculate_earning), startEarningAt)
                    refreshPayoutRow()
                }
            }
        }
        payoutRow = TextView(themeContext).apply {
            textSize = 16f
            setTextColor(ctx.getColor(R.color.text_secondary))
            setPadding(0, dp(16), 0, dp(8))
        }
        content.addView(startRow)
        content.addView(payoutRow)
        cycleSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                refreshPayoutRow()
            }
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
        refreshPayoutRow()
        content.addView(TextView(themeContext).apply {
            text = ctx.getString(R.string.investment_default_hint)
            setTextColor(ctx.getColor(R.color.text_tertiary))
            textSize = 12f
            setPadding(0, dp(10), 0, 0)
        })

        var continuedSave = false
        val dialog = AlertDialog.Builder(themeContext)
            .setTitle(ctx.getString(R.string.set_investment_time))
            .setView(content)
            .setNegativeButton(ctx.getString(R.string.cancel)) { _, _ ->
                // 取消也标记已询问，避免下次保存反复弹窗；按无结息计划继续保存
                hasCheckedInvestmentSchedulePrompt = true
                pendingInvestmentSchedule = null
                continuedSave = true
                performSaveWithLock()
            }
            .setPositiveButton(ctx.getString(R.string.confirm), null)
            .create()
        dialog.setOnDismissListener {
            // 外点取消等未继续保存的路径：释放 isSaving
            if (!continuedSave) isSaving = false
        }
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val annualRate = if (usePreviousRate) {
                    previousAnnualInterestRate ?: 0.0
                } else {
                    parseLocalizedAmount(etAnnualRate.text?.toString().orEmpty())
                }
                if (!InvestmentInterestService.isValidAnnualRate(annualRate)) {
                    etAnnualRate.error = "请输入大于 -100 且不超过 10000 的年利率"
                    return@setOnClickListener
                }
                hasCheckedInvestmentSchedulePrompt = true
                continuedSave = true
                onConfirm(
                    InvestmentInterestService.InvestmentSchedule(
                        startEarningAt = startEarningAt,
                        firstPayoutAt = InvestmentInterestService.firstPayoutFor(
                            startEarningAt,
                            cycleOptions[cycleSpinner.selectedItemPosition.coerceAtLeast(0)].second
                        ),
                        annualInterestRate = annualRate,
                        settlementCycle = cycleOptions[cycleSpinner.selectedItemPosition.coerceAtLeast(0)].second
                    )
                )
                dialog.dismiss()
            }
        }
        OverlayDialogs.showPageCenterDialog(
            dialog = dialog,
            ctx = safeContext,
            widthRatio = 0.88f,
            cancelOnTouchOutside = true,
            useSolidPanelBackground = true
        )
    }

    private fun formatDateForSchedule(timeMillis: Long): String {
        return SimpleDateFormat("yyyy-MM-dd E", Locale.getDefault()).format(Date(timeMillis))
    }

    private fun showOverlayFriendlyDatePicker(
        initialTimeMillis: Long,
        minTimeMillis: Long? = null,
        onDateSelected: (Long) -> Unit
    ) {
        val safeContext = ctx
        if (safeContext is Activity && safeContext.isFinishing) return

        val themeContext = ContextThemeWrapper(safeContext, R.style.Theme_TapAccounting)
        val minDay = minTimeMillis?.let { InvestmentInterestService.startOfDay(it) }
        var selectedDay = InvestmentInterestService.startOfDay(initialTimeMillis)
        if (minDay != null && selectedDay < minDay) selectedDay = minDay

        val visibleMonth = Calendar.getInstance().apply { timeInMillis = selectedDay }
        visibleMonth.set(Calendar.DAY_OF_MONTH, 1)

        val root = LinearLayout(themeContext).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(8), dp(18), dp(6))
        }
        val header = LinearLayout(themeContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val btnPrev = TextView(themeContext).apply {
            text = "<"
            textSize = 22f
            gravity = Gravity.CENTER
            setTextColor(ctx.getColor(R.color.text_primary))
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        val title = TextView(themeContext).apply {
            gravity = Gravity.CENTER
            textSize = 17f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(ctx.getColor(R.color.text_primary))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnNext = TextView(themeContext).apply {
            text = ">"
            textSize = 22f
            gravity = Gravity.CENTER
            setTextColor(ctx.getColor(R.color.text_primary))
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        header.addView(btnPrev)
        header.addView(title)
        header.addView(btnNext)
        root.addView(header)

        val weekRow = GridLayout(themeContext).apply {
            columnCount = 7
            setPadding(0, dp(8), 0, dp(4))
        }
        listOf("一", "二", "三", "四", "五", "六", "日").forEach { label ->
            weekRow.addView(TextView(themeContext).apply {
                text = label
                gravity = Gravity.CENTER
                textSize = 12f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(ctx.getColor(R.color.text_tertiary))
                layoutParams = GridLayout.LayoutParams().apply {
                    width = 0
                    height = dp(28)
                    columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                }
            })
        }
        root.addView(weekRow)

        val daysGrid = GridLayout(themeContext).apply {
            columnCount = 7
            rowCount = 6
        }
        root.addView(daysGrid)

        fun refreshCalendar() {
            title.text = SimpleDateFormat("yyyy年MM月", Locale.CHINA).format(visibleMonth.time)
            daysGrid.removeAllViews()

            val monthStart = visibleMonth.clone() as Calendar
            val firstDayOfWeek = monthStart.get(Calendar.DAY_OF_WEEK)
            val leadingBlanks = (firstDayOfWeek + 5) % 7
            val daysInMonth = monthStart.getActualMaximum(Calendar.DAY_OF_MONTH)
            val todayStart = InvestmentInterestService.startOfDay(System.currentTimeMillis())

            repeat(42) { index ->
                val dayNumber = index - leadingBlanks + 1
                val cell = TextView(themeContext).apply {
                    gravity = Gravity.CENTER
                    textSize = 15f
                    layoutParams = GridLayout.LayoutParams().apply {
                        width = 0
                        height = dp(42)
                        columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                    }
                }
                if (dayNumber !in 1..daysInMonth) {
                    cell.text = ""
                    cell.isEnabled = false
                } else {
                    val cellDay = (visibleMonth.clone() as Calendar).apply {
                        set(Calendar.DAY_OF_MONTH, dayNumber)
                        set(Calendar.HOUR_OF_DAY, 0)
                        set(Calendar.MINUTE, 0)
                        set(Calendar.SECOND, 0)
                        set(Calendar.MILLISECOND, 0)
                    }.timeInMillis
                    val enabled = minDay == null || cellDay >= minDay
                    cell.text = dayNumber.toString()
                    cell.isEnabled = enabled
                    cell.alpha = if (enabled) 1f else 0.35f
                    when {
                        cellDay == selectedDay -> {
                            cell.setTextColor(Color.WHITE)
                            cell.setBackgroundResource(R.drawable.bg_elegant_calendar_day_selected)
                        }
                        cellDay == todayStart -> {
                            cell.setTextColor(ctx.getColor(R.color.ai_accent))
                            cell.setBackgroundResource(R.drawable.bg_elegant_calendar_day_today)
                        }
                        else -> {
                            cell.setTextColor(ctx.getColor(R.color.text_primary))
                            cell.background = null
                        }
                    }
                    cell.setOnClickListener {
                        if (!enabled) return@setOnClickListener
                        selectedDay = cellDay
                        refreshCalendar()
                    }
                }
                daysGrid.addView(cell)
            }
        }

        btnPrev.setOnClickListener {
            visibleMonth.add(Calendar.MONTH, -1)
            refreshCalendar()
        }
        btnNext.setOnClickListener {
            visibleMonth.add(Calendar.MONTH, 1)
            refreshCalendar()
        }
        refreshCalendar()

        val dialog = AlertDialog.Builder(themeContext)
            .setTitle(ctx.getString(R.string.select_date))
            .setView(root)
            .setNegativeButton(ctx.getString(R.string.cancel), null)
            .setPositiveButton(ctx.getString(R.string.confirm)) { _, _ -> onDateSelected(selectedDay) }
            .create()
        OverlayDialogs.showPageCenterDialog(
            dialog = dialog,
            ctx = safeContext,
            widthRatio = 0.9f,
            cancelOnTouchOutside = true,
            useSolidPanelBackground = true
        )
    }

    private fun dp(value: Int): Int {
        return (value * rootView.resources.displayMetrics.density).toInt()
    }

    private fun parseLocalizedAmount(raw: String): Double {
        val value = raw.trim().removeSuffix("%").trim()
        if (value.isEmpty() || value == "-") return 0.0

        val localized = NumberFormat.getNumberInstance(Locale.getDefault())
        val parsePosition = ParsePosition(0)
        localized.parse(value, parsePosition)?.toDouble()
            ?.takeIf { parsePosition.index == value.length }
            ?.let { return it }

        val normalized = value
            .replace("\\s".toRegex(), "")
            .replace(',', '.')

        return normalized.toDoubleOrNull() ?: 0.0
    }

    private fun handleSave() {
        if (isSaving) return
        // DIRECT 结果条可见时，保存键只做关闭收尾，避免重复入账堆积。
        if (directResultInfo != null) {
            dismissDirectResultBar()
            return
        }
        val money = parseAmountInput() ?: 0.0
        if (money <= 0) {
            Utils.toast(ctx, ctx.getString(R.string.toast_input_amount))
            return
        }
        // P0-4：退款模式没选原账单直接拦截弹退款选择器，禁止按普通收入落账。
        if (interceptUnlinkedRefundIfNeeded()) return
        val spinnerPos = spType.selectedItemPosition
        // 0=支出,1=收入,2=转账,3=还款（本质 type=2 subType=REPAYMENT）
        val isRepayment = isAssetFeatureEnabled && spinnerPos == 3
        var type = if (spinnerPos > 2) 2 else spinnerPos
        if (!isAssetFeatureEnabled && type !in 0..1) {
            Utils.toast(ctx, ctx.getString(R.string.toast_no_asset_mode))
            return
        }

        // 待记模式保存校验与分类判定（P1-4：与待记卡/气泡统一）：
        // 没分类先弹分类选择器，备注不能替代分类直接写库。
        // 分类已确定（用户手选 / 规则或 AI 预填）才写库；DIRECT 结果条不变。
        if (captureId != null && !isRepayment && (type == 0 || type == 1)) {
            if (Companion.isPendingSaveBlockedByCategory(
                    captureId = captureId,
                    type = type,
                    isRepayment = isRepayment,
                    isRefundMode = isRefundMode,
                    categoryName = currentCategoryName(),
                )
            ) {
                Utils.toast(ctx, ctx.getString(R.string.please_select_category))
                showCategoryPicker()
                return
            }

            if (currentCategorySource == null) {
                currentCategorySource = BillRuleProvenance.Source.MANUAL
            }
            isSaving = true
            performSaveWithLock()
            return
        }

        // P0-5：所有入口（含汇率确认旁路）共用同一把锁，禁止双击/动画重入双写
        isSaving = true
        performSaveWithLock()
    }

    private fun performSaveWithLock() {
        val money = parseAmountInput() ?: 0.0
        if (money <= 0) {
            isSaving = false
            Utils.toast(ctx, ctx.getString(R.string.toast_input_amount))
            return
        }
        val spinnerPos = spType.selectedItemPosition
        val isRepayment = isAssetFeatureEnabled && spinnerPos == 3
        var type = if (spinnerPos > 2) 2 else spinnerPos

        // 开启多币种且为转账时，检查是否需要确认汇率
        if (isAssetFeatureEnabled && type == 2 && !isRepayment && Prefs.isShowMultiCurrency(ctx) && !hasConfirmedExchangeRate) {
            // 先检查转出账户和转入账户的币种是否相同
            val accountName1 = tvAccount.text.toString()
            val accountName2 = tvAccount2.text.toString()
            scope.launch(Dispatchers.IO) {
                val db = AppDatabase.getDatabase(ctx)
                val asset1 = db.assetDao().getAssetByName(accountName1)
                val asset2 = if (accountName2 != ctx.getString(R.string.select_to_account) && accountName2 != ctx.getString(R.string.to_account) && accountName2.isNotEmpty())
                    db.assetDao().getAssetByName(accountName2) else null
                
                val sourceCurrency = asset1?.currency?.takeIf { it.isNotEmpty() } ?: "CNY"
                val targetCurrency = asset2?.currency?.takeIf { it.isNotEmpty() } ?: "CNY"
                
            withContext(Dispatchers.Main) {
                val currentSpinnerCurrency = spCurrency.selectedItem as? String ?: "CNY"
                if (currentSpinnerCurrency != sourceCurrency) {
                    setCurrency(sourceCurrency)
                }
                // 如果币种相同，无需弹窗，直接标记为已确认
                if (sourceCurrency == targetCurrency) {
                        customTargetAmount = money
                        customTransferRate = 1.0
                        hasConfirmedExchangeRate = true
                        // 持锁继续保存（禁止再走 handleSave 入口）
                        performSaveWithLock()
                    } else {
                        // 币种不同，弹出汇率对话框（dismiss 时释放锁）
                        showExchangeDialog()
                    }
                }
            }
            return
        }

        // 开启多币种且为支出/收入，且选择币种与账户币种不同时，先弹汇率确认
        if (isAssetFeatureEnabled && (type == 0 || type == 1) && Prefs.isShowMultiCurrency(ctx) && !hasConfirmedCurrencyRate) {
            val selectedCurrency = spCurrency.selectedItem as? String ?: "CNY"
            val accountName1 = tvAccount.text.toString()
            scope.launch(Dispatchers.IO) {
                val asset1 = AppDatabase.getDatabase(ctx).assetDao().getAssetByName(accountName1)
                val assetCurrency = asset1?.currency?.takeIf { it.isNotEmpty() } ?: "CNY"
                withContext(Dispatchers.Main) {
                    if (selectedCurrency != assetCurrency) {
                        showCurrencyExchangeDialog { performSaveWithLock() }
                    } else {
                        // 币种一致，无需汇率确认，直接继续保存
                        customCurrencyRate = null
                        customCurrencyTargetAmount = null
                        hasConfirmedCurrencyRate = true
                        performSaveWithLock()
                    }
                }
            }
            return
        }

        val subType = if (isRepayment) Bill.SUBTYPE_REPAYMENT else Bill.SUBTYPE_NORMAL

        val accountName1 = if (isAssetFeatureEnabled) sanitizeAccountNameForSave(tvAccount.text.toString()) else ""
        val accountName2 = if (isAssetFeatureEnabled) sanitizeAccountNameForSave(tvAccount2.text.toString()) else ""

        if (editingBillId == null &&
            isAssetFeatureEnabled &&
            type == Bill.TYPE_TRANSFER &&
            !isRepayment &&
            !hasCheckedInvestmentSchedulePrompt &&
            pendingInvestmentSchedule == null
        ) {
            scope.launch(Dispatchers.IO) {
                val targetAsset = accountName2.takeIf { it.isNotBlank() }
                    ?.let { AppDatabase.getDatabase(ctx).assetDao().getAssetByName(it) }
                if (targetAsset?.assetCategory == Asset.CATEGORY_INVESTMENT) {
                    val previousLot = AppDatabase.getDatabase(ctx)
                        .investmentLotDao()
                        .getLatestOpenLotWithRateByAssetId(targetAsset.id)
                    val transferTime = parseUiTimeToMillis(tvTime.text?.toString().orEmpty()) ?: System.currentTimeMillis()
                    withContext(Dispatchers.Main) {
                        showInvestmentScheduleDialog(
                            transferTime = transferTime,
                            targetName = targetAsset.name,
                            annualInterestRate = targetAsset.annualInterestRate,
                            previousAnnualInterestRate = previousLot?.annualInterestRate,
                            previousSettlementCycle = previousLot?.settlementCycle
                        ) { schedule ->
                            pendingInvestmentSchedule = schedule
                            performSaveWithLock()
                        }
                    }
                    return@launch
                }
                hasCheckedInvestmentSchedulePrompt = true
                withContext(Dispatchers.Main) { performSaveWithLock() }
            }
            return
        }

        scope.launch(Dispatchers.IO) {
            try {
                val db = AppDatabase.getDatabase(ctx)
            val writableBook = BookAccountManager.resolveWritableBook(ctx, selectedFormBook)
            val timeStr = if (uiTimeMillis > 0L) uiTimeFullFormat.format(Date(uiTimeMillis)) else tvTime.text.toString()
            val parsedTimeLong = try {
                SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).parse(timeStr)?.time
            } catch (_: Exception) {
                null
            }
            val oldBill = editingBillId?.let { db.billDao().getBillById(it) }
            val timeLong = parsedTimeLong ?: oldBill?.time ?: System.currentTimeMillis()

            val asset1 = accountName1.takeIf { it.isNotBlank() }?.let { db.assetDao().getAssetByName(it) }
            val asset2 = if (type == 2) accountName2.takeIf { it.isNotBlank() }?.let { db.assetDao().getAssetByName(it) } else null

            if (isRepayment) {
                when {
                    asset1 == null || asset2 == null -> {
                        withContext(Dispatchers.Main) {
                            Utils.toast(ctx, ctx.getString(R.string.toast_repayment_require_both))
                        }
                        return@launch
                    }
                    asset1.assetCategory == Asset.CATEGORY_CREDIT_CARD -> {
                        withContext(Dispatchers.Main) {
                            Utils.toast(ctx, ctx.getString(R.string.toast_repayment_from_not_credit))
                        }
                        return@launch
                    }
                    asset2.assetCategory != Asset.CATEGORY_CREDIT_CARD -> {
                        withContext(Dispatchers.Main) {
                            Utils.toast(ctx, ctx.getString(R.string.toast_repayment_to_must_credit))
                        }
                        return@launch
                    }
                }
            }

            if (type == Bill.TYPE_TRANSFER && !isRepayment && (asset1 == null || asset2 == null)) {
                withContext(Dispatchers.Main) {
                    Utils.toast(ctx, ctx.getString(R.string.toast_transfer_require_both))
                }
                return@launch
            }

            val selectedCurrency = spCurrency.selectedItem as? String ?: "CNY"
            val effectiveCurrency = if (type == Bill.TYPE_TRANSFER) {
                asset1?.currency?.takeIf { it.isNotEmpty() } ?: selectedCurrency
            } else {
                selectedCurrency
            }
            val ratesReady = ensureRequiredRatesReady(
                type = type,
                isRepayment = isRepayment,
                selectedCurrency = effectiveCurrency,
                sourceAsset = asset1,
                targetAsset = asset2
            )
            if (!ratesReady) {
                return@launch
            }

            var finalCategory = sanitizeCategoryNameForSave(tvCategory.text.toString())
            if (type == 2) {
                finalCategory = if (isRepayment) "还款" else "转账"
            }
            
            // 读取手续费（仅转账，非还款）
            val feeVal = if (type == 2 && !isRepayment) {
                etFee.text.toString().toDoubleOrNull() ?: 0.0
            } else 0.0

            // Calculate Rates and Target Amount
            var finalRate = 1.0
            var sourceDelta = money
            var targetDelta = money
            
            if (type == 2) {
                // Determine Source Delta (in Asset1 Currency)
                val rateSource = CurrencyManager.getRate(asset1?.currency ?: "CNY") ?: 1.0
                val rateTrans = CurrencyManager.getRate(selectedCurrency) ?: 1.0
                
                // Convert Transaction Amount -> Source Asset Currency
                // amount(Trans) * (Rate(CNY->Source) / Rate(CNY->Trans))? No.
                // Trans(USD). Source(CNY).
                // 100 USD = 100 * Rate(USD->CNY) CNY.
                // Rate(USD->CNY) = Rate(CNY->CNY) / Rate(CNY->USD) ?? No.
                // Rate in Manager is (1 Unit -> ? CNY) ??
                // Let's check CurrencyManager.kt read_file.
                // DEFAULT_RATES = mapOf("CNY" to 1.0, "USD" to 0.14). 
                // "USD" to 0.14 means 1 CNY = 0.14 USD? Or 1 USD = 0.14 CNY?
                // PREF_KEY_RATES... API_URL = .../latest/CNY.
                // Usually API returns: Base CNY. rates: {"USD": 0.14, ...}
                // Meaning 1 CNY = 0.14 USD.
                // So Rate(CNY->USD) = 0.14.
                // So to convert USD to CNY.
                // Amount(USD) / 0.14 = Amount(CNY).
                
                val sourceRateMapVal = CurrencyManager.getRate(asset1?.currency ?: "CNY") ?: 1.0
                if (sourceRateMapVal != 0.0) {
                     // Transaction(Selected) -> Source(Asset)
                     // Trans -> CNY -> Source
                     // Amt(Trans) / Rate(CNY->Trans) * Rate(CNY->Source) ?
                     // Amt(Trans) / Rate(CNY->Trans) = Amt(CNY).
                     // Amt(CNY) * Rate(CNY->Source) = Amt(Source).
                     val rateTransMapVal = CurrencyManager.getRate(effectiveCurrency) ?: 1.0
                     if (rateTransMapVal != 0.0) {
                         sourceDelta = (money / rateTransMapVal) * sourceRateMapVal
                     }
                }
                
                // Determine Target Delta
                // If customTargetAmount set, use it.
                // Else calc: Trans -> CNY -> Target
                if (customTransferRate != null) {
                    finalRate = customTransferRate!!
                    targetDelta = money * finalRate
                } else if (customTargetAmount != null) {
                    targetDelta = customTargetAmount!!
                    if (money != 0.0) finalRate = targetDelta / money
                } else {
                     val rateTargetMapVal = CurrencyManager.getRate(asset2?.currency ?: "CNY") ?: 1.0
                     val rateTransMapVal = CurrencyManager.getRate(effectiveCurrency) ?: 1.0
                     if (rateTransMapVal != 0.0) {
                         targetDelta = (money / rateTransMapVal) * rateTargetMapVal
                         if (money != 0.0) finalRate = targetDelta / money
                     }
                }
            } else {
                // 支出/收入：若用户已在汇率窗口确认实际扣减金额，直接使用；
                // 否则按汇率表自动换算（currency 与账户一致时 sourceDelta == money）。
                if (customCurrencyRate != null) {
                    sourceDelta = money * customCurrencyRate!!
                } else if (customCurrencyTargetAmount != null) {
                    sourceDelta = customCurrencyTargetAmount!!
                } else {
                    val rateTransMapVal = CurrencyManager.getRate(effectiveCurrency) ?: 1.0
                    val sourceRateMapVal = CurrencyManager.getRate(asset1?.currency ?: "CNY") ?: 1.0
                    if (rateTransMapVal != 0.0) {
                        sourceDelta = (money / rateTransMapVal) * sourceRateMapVal
                    }
                }
                // 将记账时的换算比率存入 exchangeRate（统一折算为 CNY 等值）；
                // 统计时用 amount * exchangeRate 得到 CNY 等值，避免因汇率波动导致历史数据失真。
                // 例：记了 10 PLN（账户也是 PLN）：rate=0.56，exchangeRate = 1/0.56 ≈ 1.785
                //     统计：10 * 1.785 ≈ 17.85 CNY ✅
                if (effectiveCurrency == "CNY") {
                    finalRate = 1.0
                } else {
                    // exchangeRate 始终保存"该币种 -> CNY"的换算率，
                    // 这样默认人民币统计和详情页"≈人民币"都能稳定成立。
                    finalRate = BillAssetImpactService.estimateExchangeRateToCny(effectiveCurrency)
                }
            }

            // 跨币种：账户为 CNY 时，把用户确认的扣款汇率写入 exchangeRate，使余额扣减与确认一致
            if (type != 2 && customCurrencyRate != null && asset1?.currency == "CNY" && effectiveCurrency != "CNY") {
                finalRate = customCurrencyRate!!
            }

            val resolvedCategoryId = if (type == 2) {
                null
            } else if (finalCategory.isBlank()) {
                null
            } else {
                val categoryDbType = if (type == 1) 1 else 0
                // 必须按「父 - 子」整条路径反查：二级分类名不唯一（宠物 - 药品 / 医疗 - 药品），
                // 只看叶子名会把宠物用药挂到医疗的「药品」上。
                CategoryPathResolver.resolve(
                    categories = db.categoryDao().getCategoriesListByType(categoryDbType),
                    type = categoryDbType,
                    rawPath = finalCategory
                )?.id
            }

            var rBill = Bill(
                id = editingBillId ?: 0L,
                // P1-7: 入库金额按币种舍入，避免零小数货币写脏
                amount = BillAssetImpactService.roundMoneyForCurrency(money, effectiveCurrency),
                type = type,
                subType = subType,
                accountName = accountName1,
                accountId = asset1?.id,
                toAccountId = asset2?.id,
                toAccountName = if (type == 2) accountName2 else "",
                categoryId = resolvedCategoryId,
                categoryName = finalCategory,
                time = timeLong,
                remark = etRemark.text.toString(),
                currency = effectiveCurrency,
                exchangeRate = finalRate,
                fee = feeVal,
                bookName = writableBook,
                excludeFromStats = oldBill?.excludeFromStats ?: formExcludeFromStats,
                paymentGroupId = pendingQueuePaymentGroupId?.takeIf {
                    isProcessingPendingBillQueue && cbQueuePaymentGroup?.isChecked == true &&
                        (type == Bill.TYPE_EXPENSE || type == Bill.TYPE_INCOME) && subType == Bill.SUBTYPE_NORMAL
                }
            )

            var didReplaceExisting = false
            if (editingBillId != null && oldBill != null) {
                try {
                    rBill = BillMutationService.replaceBill(
                        db = db,
                        oldBill = oldBill,
                        newBill = rBill,
                        applyAssetImpact = true
                    )
                    didReplaceExisting = true
                } catch (e: IllegalArgumentException) {
                    withContext(Dispatchers.Main) {
                        Utils.toast(ctx, ctx.getString(R.string.toast_save_failed))
                    }
                    return@launch
                }
            } else if (editingBillId != null && oldBill == null) {
                // 目标账单已被删除：降级为新增，避免静默丢失
                rBill = rBill.copy(id = 0L)
            }

            // === 退款来源处理：若选择了退款来源账单，修改 rBill 为退款账单类型 ===
            val refundSourceBill = selectedRefundSourceBill
            var latestRefundSource: com.taostudio.tapaccounting.data.local.entity.Bill? = null
            if (refundSourceBill != null && type == 1 && !didReplaceExisting) {
                latestRefundSource = db.billDao().getBillById(refundSourceBill.id)
                if (latestRefundSource != null
                    && latestRefundSource.type == com.taostudio.tapaccounting.data.local.entity.Bill.TYPE_EXPENSE
                    && latestRefundSource.subType != com.taostudio.tapaccounting.data.local.entity.Bill.SUBTYPE_REFUND) {
                    val sourceCategory = if (latestRefundSource.categoryName.startsWith("退款："))
                        latestRefundSource.categoryName.removePrefix("退款：").trim()
                    else if (latestRefundSource.categoryName.startsWith("退款·"))
                        latestRefundSource.categoryName.removePrefix("退款·").trim()  // 兼容旧数据
                    else latestRefundSource.categoryName.trim()
                    rBill = rBill.copy(
                        subType = com.taostudio.tapaccounting.data.local.entity.Bill.SUBTYPE_REFUND,
                        relatedBillId = latestRefundSource.id,
                        categoryName = "退款：$sourceCategory",
                        originalAmount = BillAssetImpactService.roundMoneyForCurrency(money, effectiveCurrency)
                    )
                } else {
                    // 来源账单已失效：禁止静默按普通收入处理，弹选择器让用户重新选
                    //（只有显式退出退款模式后才按普通收入走）。
                    val msg = ctx.getString(R.string.refund_invalid)
                    withContext(Dispatchers.Main) {
                        Utils.toast(ctx, msg)
                        showRefundSourcePicker()
                    }
                    return@launch
                }
            }

            val scheduleForInvestment = pendingInvestmentSchedule
            val pendingCaptureId = captureId
            if (!didReplaceExisting) {
                if (latestRefundSource != null) {
                    try {
                        rBill = BillMutationService.saveRefundBill(
                            db = db,
                            originalBill = latestRefundSource,
                            refundBill = rBill,
                            targetBookName = selectedFormBook,
                            captureId = pendingCaptureId,
                            requestId = requestId,
                        )
                    } catch (e: IllegalArgumentException) {
                        withContext(Dispatchers.Main) {
                            Utils.toast(ctx, ctx.getString(R.string.toast_refund_exceeds_balance))
                        }
                        return@launch
                    } catch (e: IllegalStateException) {
                        withContext(Dispatchers.Main) {
                            Utils.toast(ctx, ctx.getString(R.string.toast_original_bill_invalid))
                        }
                        return@launch
                    }
                } else {
                    rBill = if (scheduleForInvestment != null &&
                        rBill.type == Bill.TYPE_TRANSFER &&
                        asset2?.assetCategory == Asset.CATEGORY_INVESTMENT
                    ) {
                        InvestmentInterestService.insertTransferWithLot(
                            db = db,
                            bill = rBill,
                            targetAsset = asset2,
                            schedule = scheduleForInvestment
                        )
                    } else {
                        BillMutationService.upsertBillAndApplyImpact(
                            db = db,
                            bill = rBill,
                            applyAssetImpact = true,
                            captureId = captureId,
                            requestId = requestId
                        )
                    }
                }
                if (latestRefundSource != null && pendingCaptureId != null) {
                    runCatching {
                        db.paymentCaptureDao().updateRefundSourceBillId(
                            id = pendingCaptureId,
                            billId = latestRefundSource.id,
                            needsLink = false,
                            updatedAt = System.currentTimeMillis(),
                        )
                    }
                }
                // 退款/投资转账等分支不经过带 captureId 的入账：补一条回执，
                // 否则这笔待记会一直停在收件箱里（悬浮窗细改保存后最明显）。
                if (pendingCaptureId != null) {
                    if (db.externalImportDao().getByCaptureId(pendingCaptureId) == null) {
                        BillMutationService.recordCaptureImport(
                            db = db,
                            captureId = pendingCaptureId,
                            billId = rBill.id,
                            requestId = requestId
                        )
                    }
                    if (isAssetFeatureEnabled && userPickedAccount1 && asset1 != null) {
                        runCatching {
                            CapturePluginClient.updateCaptureDraft(
                                context = ctx,
                                captureId = pendingCaptureId,
                                assetName = asset1.name,
                                rememberAsset = true,
                            )
                        }
                    }
                }
                // 所有新账单/编辑账单都记录分类来源；手动新账默认“用户自选”。
                if (rBill.id > 0L && rBill.type in 0..1 && rBill.categoryName.isNotBlank()) {
                    val existingProv = runCatching {
                        db.billRuleProvenanceDao().getByBillId(rBill.id)
                    }.getOrNull()
                    val provSource = currentCategorySource
                        ?: existingProv?.source
                        ?: BillRuleProvenance.Source.MANUAL
                    try {
                        db.billRuleProvenanceDao().upsert(
                            BillRuleProvenance(
                                billId = rBill.id,
                                captureId = pendingCaptureId ?: existingProv?.captureId,
                                source = provSource,
                                ruleId = currentCategoryRuleId ?: existingProv?.ruleId,
                                keyword = currentRuleKeyword ?: existingProv?.keyword,
                            )
                        )
                    } catch (_: Exception) {}
                }
                // 本次捕获已消费：表单可能继续留着记下一笔，不能复用同一个 captureId。
                captureId = null
                requestId = null
                userPickedAccount1 = false
            }

            withContext(Dispatchers.Main) {
                val saveToastMsg = if (pendingCaptureId != null && finalCategory.isNotBlank()) {
                    "已记入 $finalCategory"
                } else {
                    ctx.getString(R.string.toast_accounting_success)
                }
                Utils.toast(ctx, saveToastMsg)
                if (Prefs.isSaveVibrateEnabled(ctx)) {
                    Utils.vibrate(ctx, 50)
                }
                // Reset custom transfer data
                customTransferRate = null
                customTargetAmount = null
                savedTransferRateForEdit = null
                hasConfirmedExchangeRate = false
                pendingInvestmentSchedule = null
                hasCheckedInvestmentSchedulePrompt = false
                // Reset custom currency rate data
                customCurrencyTargetAmount = null
                customCurrencyRate = null
                hasConfirmedCurrencyRate = false
                // 保存成功后清除编辑态，避免后续新记账误走 replace
                editingBillId = null
                // 重置退款来源选择（如果保存后表单不关闭继续使用，退出退款模式）
                if (isRefundMode) exitRefundMode()
                tvRefundToggle?.visibility = if (spType.selectedItemPosition == 1) View.VISIBLE else View.GONE
                
                // ----------- AI 纠错拦截逻辑 -----------
                val originalText = lastAiSuggestOriginalText
                if (originalText != null && Prefs.isAiPromptCorrectionEnabled(ctx)) {
                    val changedType = if (lastAiSuggestType != null && lastAiSuggestType != type) type else null
                    
                    val normalizedSuggestCat = lastAiSuggestCategory?.replace(" ", "")?.replace("/::/", "-")?.replace("/:::/", "-") ?: ""
                    val normalizedFinalCat = finalCategory.replace(" ", "")
                    val changedCat = if (normalizedSuggestCat.isNotEmpty() && normalizedSuggestCat != normalizedFinalCat) finalCategory else null
                    
                    val normalizedSuggestAcc1 = lastAiSuggestAccount1?.replace(" ", "") ?: ""
                    val normalizedFinalAcc1 = accountName1.replace(" ", "")
                    val changedAcc1 = if (isAssetFeatureEnabled && normalizedSuggestAcc1.isNotEmpty() && normalizedSuggestAcc1 != normalizedFinalAcc1) accountName1 else null
                    
                    val normalizedSuggestAcc2 = lastAiSuggestAccount2?.replace(" ", "") ?: ""
                    val normalizedFinalAcc2 = accountName2.replace(" ", "")
                    val changedAcc2 = if (isAssetFeatureEnabled && normalizedSuggestAcc2.isNotEmpty() && normalizedSuggestAcc2 != normalizedFinalAcc2) accountName2 else null

                    var actualChangedCat = changedCat
                    if (type == 2) {
                        actualChangedCat = null
                    }
                    
                    var actualChangedAcc2 = changedAcc2
                    if (type == 0 || type == 1) {
                        actualChangedAcc2 = null
                    }

                    if (changedType != null || actualChangedCat != null) {
                        lastAiSuggestOriginalText = null
                        val acc1ToSuggest = if (changedType != null) (changedAcc1 ?: accountName1) else null

                        val suggestion = RuleCreateSuggestion(
                            billId = rBill.id,
                            originalText = originalText,
                            beforeType = lastAiSuggestType,
                            beforeCategory = lastAiSuggestCategory?.takeIf { it.isNotBlank() },
                            finalType = changedType ?: type,
                            finalCategory = actualChangedCat ?: finalCategory,
                            finalAcc1 = acc1ToSuggest,
                            finalAcc2 = actualChangedAcc2
                        )
                        handleRulePromptAfterBookkeeping(suggestion)
                        return@withContext
                    }
                }
                lastAiSuggestOriginalText = null

                // 账单编辑态：分类或备注变更都走统一修正入口
                if (didReplaceExisting && oldBill != null &&
                    (oldBill.categoryName != rBill.categoryName || oldBill.remark != rBill.remark)
                ) {
                    RuleCorrectionCoordinator.onUserEditedBill(
                        ctx = ctx,
                        billId = oldBill.id,
                        oldCategory = oldBill.categoryName,
                        newCategory = rBill.categoryName,
                        oldRemark = oldBill.remark,
                        newRemark = rBill.remark,
                        onFinished = {
                            if (pendingBills.isNotEmpty()) {
                                processNextPendingBill()
                            } else {
                                onCloseRequest(true)
                            }
                        }
                    )
                    return@withContext
                }

                // DIRECT 结果条：AI 直接入账成功后不直接关窗，先展示分类/金额 + 撤销规则 / 改分类。
                // 结果条关闭后走既有收尾（队列下一笔或 onCloseRequest）。
                val aiModeNow = CapturePrefs.getAiCategoryMode(ctx)
                val showDirect = shouldShowDirectResultBar(
                    pendingCaptureId = pendingCaptureId,
                    finalCategory = finalCategory,
                    source = currentCategorySource,
                    type = type,
                    aiMode = aiModeNow,
                    hasPendingQueue = pendingBills.isNotEmpty(),
                )
                if (showDirect) {
                    hideAmountKeypad()
                    val info = DirectResultInfo(
                        billId = rBill.id,
                        captureId = pendingCaptureId,
                        categoryName = finalCategory,
                        amount = money,
                        currency = effectiveCurrency,
                        type = type,
                        note = rBill.remark,
                        ruleId = currentCategoryRuleId,
                        keyword = currentRuleKeyword,
                        source = currentCategorySource,
                    )
                    // 复用同一实例：重复保存只更新文案与挂起收尾，不堆视图。
                    showDirectResultBar(info) {
                        maybeAskLearnRule(finalCategory, type, rBill.remark, didReplaceExisting) {
                            finishSaveFlow()
                        }
                    }
                    return@withContext
                } else {
                    maybeAskLearnRule(finalCategory, type, rBill.remark, didReplaceExisting) {
                        finishSaveFlow()
                    }
                }
            }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                withContext(Dispatchers.Main + NonCancellable) {
                    Utils.toast(
                        ctx,
                        if (e is com.taostudio.tapaccounting.logic.MissingCurrencyRateException)
                            "保存失败：缺少汇率，请先在「汇率」页更新后重试"
                        else "保存失败，请稍后重试"
                    )
                }
            } finally {
                withContext(Dispatchers.Main + NonCancellable) {
                    isSaving = false
                }
            }
        }
    }

    private suspend fun ensureRequiredRatesReady(
        type: Int,
        isRepayment: Boolean,
        selectedCurrency: String,
        sourceAsset: Asset?,
        targetAsset: Asset?
    ): Boolean {
        if (!Prefs.isShowMultiCurrency(ctx)) return true

        val requiredCurrencies = linkedSetOf<String>()
        requiredCurrencies.add(selectedCurrency.trim().uppercase(Locale.ROOT))
        sourceAsset?.currency?.trim()?.uppercase(Locale.ROOT)?.takeIf { it.isNotBlank() }?.let { requiredCurrencies.add(it) }

        if (type == Bill.TYPE_TRANSFER && !isRepayment) {
            targetAsset?.currency?.trim()?.uppercase(Locale.ROOT)?.takeIf { it.isNotBlank() }?.let { requiredCurrencies.add(it) }
        }

        fun missingRates(currencies: Set<String>): Set<String> {
            return currencies
                .filter { code -> code != "CNY" && CurrencyManager.getRate(code) == null }
                .toSet()
        }

        val missingBefore = missingRates(requiredCurrencies)
        if (missingBefore.isEmpty()) return true

        withContext(Dispatchers.Main) {
            Utils.toast(ctx, ctx.getString(R.string.toast_refreshing_rates))
        }

        val refreshSuccess = suspendCancellableCoroutine<Boolean> { cont ->
            CurrencyManager.updateRates(ctx) { success ->
                if (cont.isActive) cont.resume(success)
            }
        }

        val missingAfter = missingRates(requiredCurrencies)
        if (missingAfter.isNotEmpty()) {
            withContext(Dispatchers.Main) {
                showMissingRatesBlockingDialog(missingAfter, refreshSuccess)
            }
            return false
        }

        withContext(Dispatchers.Main) {
            Utils.toast(ctx, ctx.getString(R.string.toast_rates_updated))
        }
        return true
    }

    private var isMissingRateDialogShowing = false

    private fun showMissingRatesBlockingDialog(missingCurrencies: Set<String>, refreshSuccess: Boolean) {
        val missingText = missingCurrencies.joinToString("、")
        val suffix = if (refreshSuccess) "" else ctx.getString(R.string.pending_confirm)
        val message = ctx.getString(R.string.missing_rates_message, missingText + suffix)

        val safeContext = ctx
        if (safeContext !is Activity || safeContext.isFinishing) {
            Utils.toast(safeContext, message)
            return
        }

        if (isMissingRateDialogShowing) return
        isMissingRateDialogShowing = true

        val dialog = AlertDialog.Builder(ContextThemeWrapper(safeContext, R.style.Theme_TapAccounting))
            .setTitle(ctx.getString(R.string.missing_rates_title))
            .setMessage(message)
            .setCancelable(true)
            .setNegativeButton(ctx.getString(R.string.later)) { dialog, _ ->
                dialog.dismiss()
            }
            .setNeutralButton(ctx.getString(R.string.copy_missing_currencies)) { _, _ ->
                val clipboard = safeContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                if (clipboard != null) {
                    clipboard.setPrimaryClip(ClipData.newPlainText("missing_currencies", missingText))
                    Utils.toast(safeContext, safeContext.getString(R.string.toast_copied, missingText))
                } else {
                    Utils.toast(safeContext, safeContext.getString(R.string.toast_copy_failed))
                }
            }
            .setPositiveButton(ctx.getString(R.string.go_update_rates)) { dialog, _ ->
                dialog.dismiss()
                runCatching {
                    safeContext.startActivity(Intent(safeContext, ExchangeRateActivity::class.java))
                }.onFailure {
                    Utils.toast(safeContext, safeContext.getString(R.string.toast_cannot_open_rates))
                }
            }
            .setOnDismissListener {
                isMissingRateDialogShowing = false
            }
            .create()
        OverlayDialogs.showPageCenterDialog(
            dialog = dialog,
            ctx = safeContext,
            widthRatio = 0.88f,
            cancelOnTouchOutside = true,
            useSolidPanelBackground = true
        )
    }

    private var hasFinishedSaveFlow = false

    private data class RuleCreateSuggestion(
        val billId: Long,
        val originalText: String,
        val beforeType: Int?,
        val beforeCategory: String?,
        val finalType: Int,
        val finalCategory: String?,
        val finalAcc1: String?,
        val finalAcc2: String?
    )

    private fun handleRulePromptAfterBookkeeping(suggestion: RuleCreateSuggestion) {
        val safeContext = ctx
        if (safeContext is Activity && safeContext.isFinishing) {
            finishSaveFlow()
            return
        }

        // 主记账 AI 纠错也走统一修正协调器；没有 provenance 时会按备注创建新规则。
        RuleCorrectionCoordinator.onUserCorrectCategory(
            ctx = safeContext,
            billId = suggestion.billId,
            oldCategory = suggestion.beforeCategory,
            newCategory = suggestion.finalCategory,
            note = suggestion.originalText,
            merchant = null,
            onFinished = { finishSaveFlow() }
        )
    }

    private fun showCreateRuleDialog(
        originalText: String,
        finalType: Int,
        finalCat: String?,
        finalAcc1: String?,
        finalAcc2: String?,
        finishOnDone: Boolean = true
    ) {
        val categoryToSave = if (finalType == 2) null else finalCat
        hasFinishedSaveFlow = false
        RuleDialogHelper.showDialog(
            ctx = ctx,
            rule = null,
            referenceText = originalText,
            defaultType = finalType,
            defaultCat = categoryToSave,
            defaultAcc1 = finalAcc1,
            defaultAcc2 = finalAcc2,
            isOverlay = ctx !is android.app.Activity,
            categoryOnlyLearnMode = true,
            onSave = { newRule ->
                scope.launch(Dispatchers.IO) {
                    val saveResult = saveRuleWithDedupDecision(newRule)
                    withContext(Dispatchers.Main) {
                        when (saveResult) {
                            RuleSaveResult.SAVED -> Utils.toast(ctx, ctx.getString(R.string.rule_saved))
                            RuleSaveResult.SKIPPED -> Utils.toast(ctx, ctx.getString(R.string.rule_save_canceled))
                        }

                        if (finishOnDone && !hasFinishedSaveFlow) {
                            hasFinishedSaveFlow = true
                            finishSaveFlow()
                        }
                    }
                }
            },
            onDelete = null,
            onCancel = { 
                if (finishOnDone && !hasFinishedSaveFlow) {
                    hasFinishedSaveFlow = true
                    finishSaveFlow()
                } else {
                    Utils.toast(ctx, ctx.getString(R.string.toast_rule_add_canceled))
                }
            }
        )
    }

    private enum class RuleSaveResult { SAVED, SKIPPED }

    private suspend fun saveRuleWithDedupDecision(newRule: AiRule): RuleSaveResult {
        val db = AppDatabase.getDatabase(ctx)
        val dao = db.accountingRuleDao()
        val keyword = newRule.keyword.trim()
        val existingRules = dao.findAllByKeyword(keyword)

        if (existingRules.isEmpty()) {
            upsertUserAccountingRule(db, newRule, existingId = null)
            return RuleSaveResult.SAVED
        }

        val normalizedNewCategory = normalizeRuleCategory(newRule.targetCategory)
        val sameCategoryRule = existingRules.firstOrNull {
            normalizeRuleCategory(it.targetCategory) == normalizedNewCategory
        }
        if (sameCategoryRule != null) {
            upsertUserAccountingRule(db, newRule, existingId = sameCategoryRule.id)
            return RuleSaveResult.SAVED
        }

        val chosen = withContext(Dispatchers.Main) {
            promptRuleConflictDecision(
                keyword = newRule.keyword,
                existingCategory = existingRules.firstOrNull()?.targetCategory,
                newCategory = newRule.targetCategory
            )
        }

        return when (chosen) {
            RuleConflictDecision.OVERWRITE -> {
                upsertUserAccountingRule(db, newRule, existingId = existingRules.firstOrNull()?.id)
                RuleSaveResult.SAVED
            }
            RuleConflictDecision.CANCEL_RECORD,
            RuleConflictDecision.DISMISS -> RuleSaveResult.SKIPPED
        }
    }

    /** 记账习惯规则统一写入 accounting_rules；旧 ai_rule 只读兼容，不再双写。 */
    private suspend fun upsertUserAccountingRule(db: AppDatabase, newRule: AiRule, existingId: Long?) {
        val dao = db.accountingRuleDao()
        val keyword = newRule.keyword.trim()
        val now = System.currentTimeMillis()
        val existing = existingId?.let { id -> dao.findAllByKeyword(keyword).firstOrNull { it.id == id } }
        val rule = if (existing != null) {
            existing.copy(
                keyword = keyword,
                targetCategory = newRule.targetCategory,
                targetType = newRule.targetType ?: existing.targetType,
                targetAccount1 = newRule.targetAccount1 ?: existing.targetAccount1,
                targetAccount2 = newRule.targetAccount2 ?: existing.targetAccount2,
                source = AccountingRule.Source.USER,
                enabled = newRule.isEnabled,
                updatedAt = now
            )
        } else {
            AccountingRule(
                id = 0L,
                keyword = keyword,
                matchField = AccountingRule.MatchField.REMARK,
                matchMode = AccountingRule.MatchMode.ALL_TOKENS,
                targetCategory = newRule.targetCategory,
                targetType = newRule.targetType,
                targetAccount1 = newRule.targetAccount1,
                targetAccount2 = newRule.targetAccount2,
                source = AccountingRule.Source.USER,
                enabled = newRule.isEnabled,
                createdAt = now,
                updatedAt = now
            )
        }
        dao.upsert(rule)
        com.taostudio.tapaccounting.capture.rules.AccountingRuleEngine.invalidateCache()
    }

    private enum class RuleConflictDecision { OVERWRITE, CANCEL_RECORD, DISMISS }

    private suspend fun promptRuleConflictDecision(
        keyword: String,
        existingCategory: String?,
        newCategory: String?
    ): RuleConflictDecision = suspendCancellableCoroutine { cont ->
        val safeContext = ctx
        if (safeContext !is Activity || safeContext.isFinishing) {
            cont.resume(RuleConflictDecision.DISMISS)
            return@suspendCancellableCoroutine
        }

        val existingLabel = existingCategory?.takeIf { it.isNotBlank() } ?: ctx.getString(R.string.category_not_set)
        val newLabel = newCategory?.takeIf { it.isNotBlank() } ?: ctx.getString(R.string.category_not_set)

        val part1 = ctx.getString(R.string.duplicate_rule_dialog_message, keyword, existingLabel)
        val part2 = ctx.getString(R.string.cancel_rule_save)
        val msg = part1 + "\n\n" + part2
        val dialog = AlertDialog.Builder(ContextThemeWrapper(safeContext, R.style.Theme_TapAccounting))
            .setTitle(ctx.getString(R.string.duplicate_keyword_title))
            .setMessage(msg)
            .setPositiveButton(ctx.getString(R.string.overwrite)) { d, _ ->
                d.dismiss()
                if (cont.isActive) cont.resume(RuleConflictDecision.OVERWRITE)
            }
            .setNegativeButton(ctx.getString(R.string.cancel_rule_save)) { d, _ ->
                d.dismiss()
                if (cont.isActive) cont.resume(RuleConflictDecision.CANCEL_RECORD)
            }
            .setOnCancelListener {
                if (cont.isActive) cont.resume(RuleConflictDecision.DISMISS)
            }
            .create()

        OverlayDialogs.showPageCenterDialog(
            dialog = dialog,
            ctx = safeContext,
            widthRatio = 0.88f,
            cancelOnTouchOutside = true,
            useSolidPanelBackground = true
        )
    }

    private fun normalizeRuleCategory(category: String?): String {
        return category
            ?.replace(" ", "")
            ?.replace("/::/", "-")
            ?.replace("/:::/", "-")
            ?.replace(">", "-")
            ?.trim()
            .orEmpty()
    }

    /**
     * ASK 模式：保存成功后问一次是否把这条备注→分类记成规则。
     * 用户选择后再进入关窗/下一笔流程，用户点“记住”才写 accounting_rules。
     */
    private fun maybeAskLearnRule(
        category: String,
        type: Int,
        note: String,
        didReplaceExisting: Boolean,
        onFinished: () -> Unit,
    ) {
        if (didReplaceExisting) {
            onFinished()
            return
        }
        if (CapturePrefs.getRuleLearnMode(ctx) != CapturePrefs.RULE_LEARN_ASK) {
            onFinished()
            return
        }
        if (type != 0 && type != 1) {
            onFinished()
            return
        }
        val cleanNote = note.trim()
        val cleanCategory = category.trim()
        if (cleanNote.isEmpty() || cleanCategory.isEmpty()) {
            onFinished()
            return
        }
        val leaf = cleanCategory.substringAfterLast(" - ").substringAfterLast(" > ").trim()
        if (leaf == "其他" || leaf == "差额调整") {
            onFinished()
            return
        }

        val entry = RuleLearningManager.RuleLearnEntry(cleanNote, cleanCategory, type)
        // 与列表/批量/气泡/拆分共用同一套 ASK 提示。
        if (!RuleAskCoordinator.showIfNeeded(ctx, listOf(entry), onFinished)) {
            onFinished()
        }
    }

    private fun finishSaveFlow() {
        if (pendingBills.isNotEmpty()) {
            processNextPendingBill()
        } else {
            onCloseRequest(true)
        }
    }

    private val pendingBills = mutableListOf<JSONObject>()
    private var isProcessingPendingBillQueue: Boolean = false
    private var totalPendingBillCount: Int = 0
    /** 图片识别出多笔时，同一队列共用的扣款组 ID（见 [PaymentGroups]）。 */
    private var pendingQueuePaymentGroupId: String? = null

    private fun updateQueueActionUi() {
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

    private fun processNextPendingBill() {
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

    fun setCurrency(currencyCode: String) {
        val normalized = currencyCode.trim().uppercase(Locale.ROOT)
        if (normalized.isBlank()) return

        val enabledCodes = CurrencyManager.getEnabledCurrencies(ctx).toMutableList().apply {
            if (!contains("CNY")) add(0, "CNY")
        }
        if (!enabledCodes.contains(normalized)) {
            enabledCodes.add(normalized)
            CurrencyManager.setEnabledCurrencies(ctx, enabledCodes)
            setupCurrencySpinner()
        }

        val index = enabledCodes.indexOf(normalized)
        if (index >= 0) {
            isProgrammaticCurrencyChange = true
            spCurrency.setSelection(index)
            isProgrammaticCurrencyChange = false
            updateCurrencyPrefix(normalized)
        }
    }

    private fun convertAmountBetweenCurrencies(amount: Double, fromCurrency: String, toCurrency: String): Double =
        TransferConstraintGuard.convertAmountBetweenCurrencies(
            amount,
            fromCurrency,
            toCurrency,
            CurrencyManager::getRate
        )

    private var lastAiSuggestType: Int? = null
    private var lastAiSuggestCategory: String? = null
    private var lastAiSuggestAccount1: String? = null
    private var lastAiSuggestAccount2: String? = null
    private var lastAiSuggestOriginalText: String? = null

    fun fillDataToUi(json: JSONObject, showToast: Boolean = true, forceMultiMode: Boolean = false) {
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
                    val savedBills = BatchBillInserter.insertBills(
                        ctx = ctx,
                        json = json,
                        billsArray = billsArray,
                        fallbackBookName = fallbackBookName,
                        isAssetFeatureEnabled = isAssetFeatureEnabled
                    )
                    withContext(Dispatchers.Main) {
                        Utils.toast(ctx, ctx.getString(R.string.toast_auto_saved_bills, savedBills.size))
                        // 只有用户明确选了「一键全部入账」才追问合并；
                        // 「多笔不弹窗」这类静默保存不打扰用户。
                        if (explicitBatch && BatchBillInserter.canMergeAsOnePayment(json, savedBills)) {
                            MergePaymentDialog.show(ctx, savedBills) { onCloseRequest(true) }
                        } else {
                            onCloseRequest(true)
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
            if (refundSourceId > 0L) {
                scope.launch(Dispatchers.IO) {
                    val bill = AppDatabase.getDatabase(ctx).billDao().getBillById(refundSourceId)
                    withContext(Dispatchers.Main) {
                        // 表单可能已被后续填充覆盖，过期回调直接丢弃，避免串单。
                        if (myGeneration != fillGeneration || !isActivityAlive()) return@withContext
                        if (bill != null) {
                            applyRefundSource(
                                bill = bill,
                                fillAmount = false,
                                editingExistingRefund = editingBillId != null,
                            )
                        } else {
                            enterRefundMode()
                        }
                    }
                }
            } else {
                enterRefundMode()
            }
        } else if (isRefundMode) {
            exitRefundMode()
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

    private fun enforceTransferAssetConstraintIfNeeded(json: JSONObject, showToast: Boolean) {
        if (!TransferConstraintGuard.shouldEnforceTransferConstraint(
                isAssetFeatureEnabled,
                json.optInt("type", -1),
                json.optInt("subType", 0)
            )
        ) return

        val (fromName, toName) = TransferConstraintGuard.transferAssetNames(json)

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
                }
                if (showToast) {
                    Utils.toast(ctx, ctx.getString(R.string.toast_transfer_to_expense))
                }
            }
        }
    }

    companion object {
        private const val KEYPAD_ANIM_DURATION_MS = 160L

        internal enum class KeypadConfirmAction {
            EQUALS,
            CONFIRM
        }

        internal enum class QuickDateChip {
            TODAY,
            YESTERDAY,
            NONE
        }

        /**
         * 数字键盘确认键行为判定（纯函数，便于单测）：
         * 含算术运算符时执行 `=` 就地求值规整，否则显示 `确定` 并收起键盘切回表单。
         * 实现见 [TransferConstraintGuard.isKeypadEqualsAction]，此处仅委托映射。
         */
        internal fun resolveKeypadConfirmAction(rawAmount: String): KeypadConfirmAction =
            if (TransferConstraintGuard.isKeypadEqualsAction(rawAmount)) {
                KeypadConfirmAction.EQUALS
            } else {
                KeypadConfirmAction.CONFIRM
            }

        /**
         * 快捷日期胶囊高亮判定（纯函数，便于单测）：
         * 将选定时间戳与当前日期对比，归属为今天、昨天或其它日期。
         * 实现见 [TransferConstraintGuard.resolveQuickDateChip]，此处仅委托映射。
         */
        internal fun resolveQuickDateChip(
            selectedMillis: Long,
            nowMillis: Long = System.currentTimeMillis()
        ): QuickDateChip = when (TransferConstraintGuard.resolveQuickDateChip(selectedMillis, nowMillis)) {
            TransferConstraintGuard.QuickDateChip.TODAY -> QuickDateChip.TODAY
            TransferConstraintGuard.QuickDateChip.YESTERDAY -> QuickDateChip.YESTERDAY
            TransferConstraintGuard.QuickDateChip.NONE -> QuickDateChip.NONE
        }

        /**
         * DIRECT 结果条出现条件（纯函数，便于单测）：
         * 待记入账（captureId 非空）、收支、已分类、来源为 AI、AI 模式为 DIRECT 且无队列待处理。
         * 实现见 [TransferConstraintGuard.shouldShowDirectResultBar]，此处仅委托。
         */
        internal fun shouldShowDirectResultBar(
            pendingCaptureId: String?,
            finalCategory: String,
            source: String?,
            type: Int,
            aiMode: String,
            hasPendingQueue: Boolean,
        ): Boolean = TransferConstraintGuard.shouldShowDirectResultBar(
            pendingCaptureId,
            finalCategory,
            source,
            type,
            aiMode,
            hasPendingQueue
        )

        /** 结果条文案（纯函数）：已入账分类 + 金额。实现见 [TransferConstraintGuard.directResultText]。 */
        internal fun directResultTextFor(info: DirectResultInfo): String =
            TransferConstraintGuard.directResultText(
                info.categoryName,
                info.amount,
                CurrencyManager.getSymbol(info.currency)
            )

        /**
         * 是否应拦截“退款模式但没选原账单”的保存（纯函数，便于单测）：
         * 退款模式（[isRefundMode]）下没选原账单必须弹退款选择器，禁止按普通收入落账；
         * 只有显式退出退款模式（isRefundMode=false）后才按普通收入走。
         * 实现见 [RefundModeController.shouldInterceptUnlinkedRefund]，此处仅委托。
         */
        internal fun shouldInterceptUnlinkedRefund(
            isRefundMode: Boolean,
            hasRefundSource: Boolean,
        ): Boolean = RefundModeController.shouldInterceptUnlinkedRefund(isRefundMode, hasRefundSource)

        /**
         * 待记单笔保存是否因缺分类拦截（纯函数，便于单测，P1-4 口径）：
         * 待记模式收支缺分类一律拦截弹分类选择器，备注不能替代分类直接写库；
         * 退款模式（分类继承原账单）、转账/还款不拦截。
         * 实现见 [TransferConstraintGuard.isPendingSaveBlockedByCategory]，此处仅委托。
         */
        internal fun isPendingSaveBlockedByCategory(
            captureId: String?,
            type: Int,
            isRepayment: Boolean,
            isRefundMode: Boolean,
            categoryName: String?,
        ): Boolean = TransferConstraintGuard.isPendingSaveBlockedByCategory(
            captureId,
            type,
            isRepayment,
            isRefundMode,
            categoryName
        )
    }

}
