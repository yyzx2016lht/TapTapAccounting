package com.taostudio.tapaccounting.logic

import com.taostudio.tapaccounting.BillColors
import android.animation.ObjectAnimator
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
import android.widget.*
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.view.ContextThemeWrapper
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
    )

    private var onRemarkChanged: ((String) -> Unit)? = null
    private var suppressRemarkCallback = false
    private var onCategoryChanged: ((String) -> Unit)? = null
    private var suppressCategoryCallback = false

    /** 输入法收起（用户点返回/收起键盘）时回调；待记悬浮窗用它触发自动分类。 */
    var onImeClosed: (() -> Unit)? = null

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
        time = tvTime.text?.toString().orEmpty(),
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
            clearAiSuggestionState()
            resetTransientRateState()
            hideAiConfirmBar()
            editingBillId = snapshot.editingBillId
            val maxType = ((spType.adapter?.count ?: 1) - 1).coerceAtLeast(0)
            spType.setSelection(snapshot.typePosition.coerceIn(0, maxType))
            etMoney.setText(snapshot.amount)
            tvAccount.text = snapshot.accountName
            tvAccount2.text = snapshot.toAccountName
            refreshAccountIconForName(snapshot.accountName)
            refreshAccount2IconForName(snapshot.toAccountName)
            applyCategoryName(snapshot.categoryName, snapshot.categorySource, snapshot.categoryRuleId)
            etRemark.setText(snapshot.remark)
            etFee.setText(snapshot.fee)
            tvTime.text = snapshot.time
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
            if (snapshot.isRefundMode) {
                enterRefundMode()
            } else if (isRefundMode) {
                exitRefundMode()
            }
            selectedRefundSourceBill = snapshot.refundSourceBill
            if (snapshot.refundSourceBill != null) {
                tvRefundSourceBill?.text =
                    snapshot.refundSourceLabel ?: ctx.getString(R.string.select_refund_bill)
                tvRefundSourceBill?.setTextColor(Color.parseColor("#E53935"))
            } else {
                tvRefundSourceBill?.text = ctx.getString(R.string.select_refund_bill)
                tvRefundSourceBill?.setTextColor(Color.parseColor("#888888"))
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
            hideAmountKeypad()
            clearAiSuggestionState()
            resetTransientRateState()
            hideAiConfirmBar()
            if (isRefundMode) exitRefundMode()
            editingBillId = null
            selectedFormBook = BookAccountManager.resolveWritableBook(
                ctx,
                BookAccountManager.getDefaultBook(ctx),
            )
            resetToBlankBill()
            setCurrency("CNY")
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
        if (!isPendingMode()) return false
        val spinnerPos = spType.selectedItemPosition
        val isRepayment = isAssetFeatureEnabled && spinnerPos == 3
        val type = if (spinnerPos > 2) 2 else spinnerPos
        if (isRepayment || (type != 0 && type != 1)) return false
        val hasCategory = currentCategoryName().isNotBlank()
        val hasRemark = etRemark.text?.toString()?.trim().orEmpty().isNotBlank()
        return !hasCategory && !hasRemark
    }

    fun updateSaveButtonState() {
        val blocked = isSaveBlockedByPendingRule()
        if (blocked) {
            btnSave.alpha = 0.45f
            tvSaveDisabledHint?.visibility = View.VISIBLE
        } else {
            btnSave.alpha = 1.0f
            tvSaveDisabledHint?.visibility = View.GONE
        }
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
        }
    }

    private fun showAiConfirmBar() {
        layoutFormActions?.visibility = View.GONE
        layoutAiConfirmBar?.visibility = View.VISIBLE
        updateCategoryBadge()
    }

    private fun hideAiConfirmBar() {
        layoutAiConfirmBar?.visibility = View.GONE
        layoutFormActions?.visibility = View.VISIBLE
    }

    /** 清空待记预填，恢复为空白记账状态。 */
    fun resetToBlankBill() {
        this.captureId = null
        this.requestId = null
        this.formExcludeFromStats = false
        this.currentCategorySource = null
        this.currentCategoryRuleId = null
        this.currentRuleKeyword = null
        etMoney.setText("")
        spType.setSelection(0)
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
        updateSaveButtonState()
    }

    /** P1-29: 界面销毁时取消协程。 */
    fun destroy() {
        aiAssistantInstance?.shutdown()
        aiAssistantInstance = null
        scope.cancel()
    }
    private var editingBillId: Long? = null
    private var formExcludeFromStats: Boolean = false
    private var currentCategorySource: String? = null
    private var currentCategoryRuleId: Long? = null
    private var currentRuleKeyword: String? = null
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
    private var amountKeypadView: View? = null
    private var amountKeypad: AmountKeypad? = null
    private var isAmountKeypadVisible: Boolean = false
    /** layout_form_body 首次布局后记录的高度，用于键盘显示时保持面板总高度不变 */
    private var formBodyMeasuredHeight: Int = 0

    // 退款来源账单相关（收入模式下可选退款来源）
    private val layoutRefundSource: View? = rootView.findViewById(R.id.layout_refund_source)
    private val tvRefundSourceBill: TextView? = rootView.findViewById(R.id.tv_refund_source_bill)
    /** 分类行右侧的"退款"切换标签（收入模式时显示，点击进入退款模式） */
    private val tvRefundToggle: TextView? = rootView.findViewById(R.id.tv_refund_toggle)
    /** 退款行右侧的"取消退款"标签 */
    private val tvRefundBadge: View? = rootView.findViewById(R.id.tv_refund_badge)
    /** 用户选中的退款来源支出账单，null 表示未选择（普通收入） */
    private var selectedRefundSourceBill: com.taostudio.tapaccounting.data.local.entity.Bill? = null
    /** 当前是否处于退款模式（分类行被退款来源行替换） */
    private var isRefundMode: Boolean = false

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
        setupCurrencySpinner()
        setupListeners()
        setupAmountKeypad()
        setupDefaults()
        btnCancel.text = ctx.getString(R.string.cancel)
        btnSave.text = ctx.getString(R.string.save_and_record)
        applyAssetFeatureMode()
        refreshSelectionIcons()
    }

    private fun refreshSelectionIcons() {
        refreshAccountIconForName(tvAccount.text?.toString().orEmpty())
        refreshAccount2IconForName(tvAccount2.text?.toString().orEmpty())
        refreshCategoryIconForSelection(tvCategory.text?.toString().orEmpty())
    }

    private fun resetAccountIconToEmoji() {
        ivAccountIcon?.visibility = View.GONE
        tvAccountIconEmoji?.visibility = View.VISIBLE
        tvAccountAmount?.text = "--"
    }

    private fun resetAccount2IconToEmoji() {
        ivAccount2Icon?.visibility = View.GONE
        tvAccount2IconEmoji?.visibility = View.VISIBLE
        tvAccount2Amount?.text = "--"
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
            Glide.with(ctx)
                .load(CategoryIcons.OTHER_ICON)
                .into(it)
            it.setColorFilter(Color.parseColor("#90A4AE"))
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
            if (asset.icon.isBlank()) {
                ivAccountIcon?.visibility = View.GONE
                tvAccountIconEmoji?.visibility = View.VISIBLE
                return@launch
            }
            tvAccountIconEmoji?.visibility = View.GONE
            ivAccountIcon?.visibility = View.VISIBLE
            ivAccountIcon?.let {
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
                Glide.with(ctx)
                    .load(icon)
                    .into(it)
                it.setColorFilter(tintColor)
            }
        }
    }

    private fun setupVisibility() {
        rootView.findViewById<LinearLayout>(R.id.layout_ai_entry)?.visibility = if (Prefs.isShowAiText(ctx)) View.VISIBLE else View.GONE
        btnVoice.visibility = if (Prefs.isShowAiVoice(ctx)) View.VISIBLE else View.GONE
        spCurrency.visibility = View.VISIBLE
        val isMultiCurrency = Prefs.isShowMultiCurrency(ctx)
        spCurrency.isEnabled = isMultiCurrency
        spCurrency.isClickable = isMultiCurrency
        if (!isMultiCurrency) {
            val cnyAdapter = object : ArrayAdapter<String>(ctx, android.R.layout.simple_spinner_item, listOf("CNY")) {
                override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                    val v = super.getView(position, convertView, parent) as TextView
                    v.text = "\uD83C\uDDE8\uD83C\uDDF3 CNY"
                    v.textSize = 14f
                    v.setTextColor(Color.parseColor("#999999"))
                    v.gravity = Gravity.CENTER
                    return v
                }
            }
            spCurrency.adapter = cnyAdapter
        } else {
            setupCurrencySpinner()
        }
        layoutBook.visibility = if (Prefs.isShowBookEntry(ctx)) View.VISIBLE else View.GONE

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
                v.setTextColor(Color.parseColor("#333333"))
                v.gravity = Gravity.CENTER
                return v
            }
            override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View {
                val v = super.getDropDownView(position, convertView, parent) as TextView
                v.textSize = 16f
                v.setPadding(32, 32, 32, 32)
                // 标出当前类型：品牌色 + 加粗 + 浅品牌底（全 App 的"选中态=品牌色"约定）
                val isCurrent = position == spType.selectedItemPosition
                v.setTextColor(if (isCurrent) ctx.getColor(R.color.brand_primary) else Color.parseColor("#333333"))
                v.setBackgroundColor(if (isCurrent) ctx.getColor(R.color.brand_primary_soft) else Color.TRANSPARENT)
                v.setTypeface(null, if (isCurrent) Typeface.BOLD else Typeface.NORMAL)
                return v
            }
        }
        spType.adapter = adapter
    }

    private fun applyAssetFeatureMode() {
        if (!isAssetFeatureEnabled) {
            layoutAccount.visibility = View.GONE
            layoutAccount2.visibility = View.GONE
            rootView.findViewById<View?>(R.id.line_account_2)?.visibility = View.GONE
            refreshAccount2IconForName("")
            layoutFee.visibility = View.GONE
            rootView.findViewById<View?>(R.id.line_fee)?.visibility = View.GONE
            tvAccount.text = ""
            tvAccount2.text = ""
            refreshSelectionIcons()
        }
        onTypeChanged(spType.selectedItemPosition.coerceAtMost(if (isAssetFeatureEnabled) 3 else 1))
    }

    /** 统一处理 spinner position 变化：0=支出,1=收入,2=转账,3=还款 */
    private fun onTypeChanged(position: Int) {
        if (!isAssetFeatureEnabled && position > 1) {
            spType.setSelection(0)
            return
        }
        val isTransfer   = position == 2
        val isRepayment  = position == 3

        when (position) {
            0 -> etMoney.setTextColor(BillColors.expense)
            1 -> etMoney.setTextColor(BillColors.income)
            2 -> etMoney.setTextColor(Color.parseColor("#8A8A8E"))
            3 -> etMoney.setTextColor(Color.parseColor("#FF9800"))
        }

        // 转账/还款：显示转入账户
        if (isAssetFeatureEnabled) {
            layoutAccount.visibility = View.VISIBLE
            layoutAccount2.visibility = if (isTransfer || isRepayment) View.VISIBLE else View.GONE
            rootView.findViewById<View?>(R.id.line_account_2)?.visibility = layoutAccount2.visibility
            btnSwapAccounts?.visibility = if (isTransfer || isRepayment) View.VISIBLE else View.GONE
        } else {
            layoutAccount.visibility = View.GONE
            layoutAccount2.visibility = View.GONE
            rootView.findViewById<View?>(R.id.line_account_2)?.visibility = View.GONE
            btnSwapAccounts?.visibility = View.GONE
        }

        // 分类：仅支出/收入时显示
        layoutCategory.visibility = if (!isTransfer && !isRepayment) View.VISIBLE else View.GONE

        // 手续费：仅转账时显示
        layoutFee.visibility = if (isAssetFeatureEnabled && isTransfer) View.VISIBLE else View.GONE
        rootView.findViewById<View?>(R.id.line_fee)?.visibility = layoutFee.visibility

        // 退款模式控制：收入模式下分类行右侧显示"退款"切换标签，非收入模式强制退出退款模式
        if (position == 1) {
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
        when (position) {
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
                v.textSize = 14f
                v.setTextColor(Color.parseColor("#333333"))
                v.gravity = Gravity.CENTER
                return v
            }
            override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View {
                val v = super.getDropDownView(position, convertView, parent) as TextView
                val code = enabledCodes[position]
                val info = CurrencyData.getInfo(code)
                v.text = info?.let { "${it.flagEmoji} ${it.code} - ${it.nameZh}" } ?: code
                v.textSize = 16f
                v.setPadding(32, 32, 32, 32)
                return v
            }
        }
        spCurrency.adapter = adapter
        
        val defaultIdx = enabledCodes.indexOf("CNY")
        if (defaultIdx >= 0) spCurrency.setSelection(defaultIdx)
        // 初始状态不设置 onItemSelectedListener，由 updateCurrencySpinnerMode 控制行为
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
        tvTime.text = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
            .format(Date(defaultTimeMillis ?: System.currentTimeMillis()))
        if (BookAccountManager.isBookCollapsed(ctx, selectedFormBook)) {
            selectedFormBook = BookAccountManager.getDefaultBook(ctx)
        }
        tvBook.text = selectedFormBook
    }

    private fun parseUiTimeToMillis(text: String): Long? {
        val value = text.trim()
        if (value.isEmpty()) return null
        return try {
            SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).parse(value)?.time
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
            if (asset.icon.isBlank()) {
                ivAccount2Icon?.visibility = View.GONE
                tvAccount2IconEmoji?.visibility = View.VISIBLE
                return@launch
            }
            tvAccount2IconEmoji?.visibility = View.GONE
            ivAccount2Icon?.visibility = View.VISIBLE
            ivAccount2Icon?.let {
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
                    spType.setSelection(3)
                } else if (selected?.assetCategory != Asset.CATEGORY_CREDIT_CARD && currentPos == 3) {
                    spType.setSelection(2)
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

        val clickListener = View.OnClickListener { v ->
            hideAmountKeypad()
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
            hideAmountKeypad()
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
            OverlayDialogs.showRefundBillPickerDialog(
                ctx = ctx,
                onConfirm = { chosenBill -> applyRefundSource(chosenBill) },
            )
        }

        // 退款行右侧"取消退款"标签：点击退出退款模式
        tvRefundBadge?.setOnClickListener {
            if (!isActivityAlive()) return@setOnClickListener
            exitRefundMode()
        }

        rootView.findViewById<View>(R.id.layout_time)?.setOnClickListener {
            hideAmountKeypad()
            val initialTimeMillis = parseUiTimeToMillis(tvTime.text?.toString().orEmpty())
            if (isActivityAlive()) {
                OverlayDialogs.showCustomTimePicker(ctx, initialTimeMillis = initialTimeMillis) { tvTime.text = it }
            }
        }
        rootView.findViewById<View>(R.id.layout_time)?.applyFormRowPressFeedback()
        layoutBook.setOnClickListener {
            hideAmountKeypad()
            showBookPickerDialog()
        }
        btnSave.setOnClickListener { v ->
            hideAmountKeypad()
            if (isSaveBlockedByPendingRule()) {
                Utils.toast(ctx, ctx.getString(R.string.pending_save_hint_need_category_or_remark))
                showCategoryPicker()
                return@setOnClickListener
            }
            // Press feedback: quick scale-down then restore
            v.animate().cancel()
            v.animate()
                .scaleX(0.93f)
                .scaleY(0.93f)
                .setDuration(80L)
                .setInterpolator(com.taostudio.tapaccounting.ui.common.UiMotion.EXIT_EASING)
                .withEndAction {
                    v.animate()
                        .scaleX(1f)
                        .scaleY(1f)
                        .setDuration(120L)
                        .setInterpolator(com.taostudio.tapaccounting.ui.common.UiMotion.STANDARD_EASING)
                        .withEndAction { handleSave() }
                        .start()
                }
                .start()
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

        // 备注输入框：回车键收起输入法，不换行
        etRemark.dismissKeyboardOnEnter()
        installImeCloseWatcher()
        etRemark.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                hideAiConfirmBar()
                updateSaveButtonState()
                if (!suppressRemarkCallback) {
                    onRemarkChanged?.invoke(s?.toString().orEmpty())
                }
            }
        })
        updateCategoryBadge()
        updateSaveButtonState()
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

    private fun setupAmountKeypad() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            etMoney.showSoftInputOnFocus = false
        }
        etMoney.isLongClickable = true
        etMoney.isCursorVisible = false

        val keypadView = rootView.findViewById<View>(R.id.layout_amount_keypad) ?: return
        amountKeypadView = keypadView

        // 等 layout_form_body 首次测量完成后记录其高度，键盘将使用完全相同的高度显示
        val formBody = rootView.findViewById<View>(R.id.layout_form_body)
        formBody?.post {
            if (formBodyMeasuredHeight == 0 && formBody.height > 0) {
                formBodyMeasuredHeight = formBody.height
            }
        }

        val keypad = AmountKeypad(
            container = keypadView,
            editText = etMoney,
            hapticsEnabled = { Prefs.isVibrateFeedbackEnabled(ctx) },
            // 金额为空/半成品时也允许点确定收起键盘，方便先去改账本、分类等其他信息（确定键不提交账单）
            requireValidInputForConfirm = false
        )
        keypad.confirmButton?.setOnClickListener { confirmAmountInput() }
        keypad.refresh()
        amountKeypad = keypad
    }

    private fun showAmountKeypad() {
        etMoney.isCursorVisible = true
        val keypad = amountKeypadView ?: return
        if (isAmountKeypadVisible) return
        // 进入编辑态前去掉格式化补出的尾零：12.00 -> 12，续写补尾数不再被多余小数挡住
        amountKeypad?.normalizeForEditing()
        val formBody = rootView.findViewById<View>(R.id.layout_form_body)
        // 若还未记录高度（极少情况），此刻补测
        if (formBodyMeasuredHeight == 0 && formBody != null && formBody.height > 0) {
            formBodyMeasuredHeight = formBody.height
        }
        // 将键盘高度精确设为表单体高度，保证面板总高度不变
        if (formBodyMeasuredHeight > 0) {
            val lp = keypad.layoutParams
            lp.height = formBodyMeasuredHeight
            keypad.layoutParams = lp
        }
        formBody?.visibility = View.GONE
        keypad.visibility = View.VISIBLE
        isAmountKeypadVisible = true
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
        if (layoutAiConfirmBar?.visibility == View.VISIBLE) {
            hideAiConfirmBar()
            return true
        }
        return false
    }

    private fun closeAmountKeypad() {
        amountKeypadView?.visibility = View.GONE
        rootView.findViewById<View>(R.id.layout_form_body)?.visibility = View.VISIBLE
        isAmountKeypadVisible = false
        amountKeypad?.close()
        etMoney.isCursorVisible = false
        etMoney.clearFocus()
    }

    private fun confirmAmountInput() {
        // 输入为空/非法时也收起键盘，不修改金额、不阻拦
        hideAmountKeypad()
    }

    private fun parseAmountInput(): Double? {
        val raw = etMoney.text?.toString()?.trim().orEmpty()
        if (raw.isEmpty()) return null
        return AmountExpression.evaluate(raw)
    }

    /** 进入退款模式：隐藏分类行，显示退款来源账单行 */
    private fun enterRefundMode() {
        isRefundMode = true
        layoutCategory.visibility = View.GONE
        layoutRefundSource?.visibility = View.VISIBLE
        rootView.findViewById<View?>(R.id.line_refund_source)?.visibility = View.VISIBLE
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
        tvRefundSourceBill?.setTextColor(android.graphics.Color.parseColor("#E53935"))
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
        if (isRefundMode) exitRefundMode()
    }

    fun isInRefundMode(): Boolean = isRefundMode

    /** 退出退款模式：显示分类行，隐藏退款来源账单行，清空退款选择 */
    private fun exitRefundMode() {
        isRefundMode = false
        layoutCategory.visibility = View.VISIBLE
        layoutRefundSource?.visibility = View.GONE
        rootView.findViewById<View?>(R.id.line_refund_source)?.visibility = View.GONE
        selectedRefundSourceBill = null
        tvRefundSourceBill?.text = ctx.getString(R.string.select_refund_bill)
        tvRefundSourceBill?.setTextColor(Color.parseColor("#888888"))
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
                    }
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
            setTextColor(Color.parseColor("#667085"))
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
            setTextColor(Color.parseColor("#1F2A38"))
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
            setTextColor(Color.parseColor("#1F2A38"))
            setHintTextColor(Color.parseColor("#8A9099"))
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
                setTextColor(Color.parseColor("#1F2A38"))
                isChecked = true
            })
            rateModeGroup.addView(RadioButton(themeContext).apply {
                id = newId
                text = ctx.getString(R.string.investment_rate_use_new)
                textSize = 15f
                setTextColor(Color.parseColor("#1F2A38"))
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
            setTextColor(Color.parseColor("#667085"))
            setPadding(dp(4), 0, 0, 0)
        })
        content.addView(rateRow)
        content.addView(TextView(themeContext).apply {
            text = ctx.getString(R.string.interest_rate_hint)
            setTextColor(Color.parseColor("#8A9099"))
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
            setTextColor(Color.parseColor("#1F2A38"))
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
            setTextColor(Color.parseColor("#1F2A38"))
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
            setTextColor(Color.parseColor("#667085"))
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
            setTextColor(Color.parseColor("#8A9099"))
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
            setTextColor(Color.parseColor("#324860"))
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        val title = TextView(themeContext).apply {
            gravity = Gravity.CENTER
            textSize = 17f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(Color.parseColor("#24374F"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnNext = TextView(themeContext).apply {
            text = ">"
            textSize = 22f
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#324860"))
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
                setTextColor(Color.parseColor("#98A2B3"))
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
                            cell.setTextColor(Color.parseColor("#5C6BC0"))
                            cell.setBackgroundResource(R.drawable.bg_elegant_calendar_day_today)
                        }
                        else -> {
                            cell.setTextColor(Color.parseColor("#24374F"))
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
        val money = parseAmountInput() ?: 0.0
        if (money <= 0) {
            Utils.toast(ctx, ctx.getString(R.string.toast_input_amount))
            return
        }
        val spinnerPos = spType.selectedItemPosition
        // 0=支出,1=收入,2=转账,3=还款（本质 type=2 subType=REPAYMENT）
        val isRepayment = isAssetFeatureEnabled && spinnerPos == 3
        var type = if (spinnerPos > 2) 2 else spinnerPos
        if (!isAssetFeatureEnabled && type !in 0..1) {
            Utils.toast(ctx, ctx.getString(R.string.toast_no_asset_mode))
            return
        }

        // 待记模式保存校验与分类判定
        if (captureId != null && !isRepayment && (type == 0 || type == 1)) {
            val currentCat = currentCategoryName()
            val currentRemark = etRemark.text?.toString()?.trim().orEmpty()

            if (currentCat.isBlank() && currentRemark.isBlank()) {
                Utils.toast(ctx, ctx.getString(R.string.pending_save_hint_need_category_or_remark))
                showCategoryPicker()
                return
            }

            // Priority 1: User explicitly selected category
            if (currentCat.isNotBlank() && currentCategorySource == BillRuleProvenance.Source.MANUAL) {
                isSaving = true
                performSaveWithLock()
                return
            }

            // If category is already present (e.g. from existing rule or confirmation)
            if (currentCat.isNotBlank()) {
                if (currentCategorySource == null) {
                    currentCategorySource = BillRuleProvenance.Source.MANUAL
                }
                isSaving = true
                performSaveWithLock()
                return
            }

            // No category, but remark is present!
            val cId = captureId ?: return
            btnSave.isEnabled = false
            scope.launch {
                try {
                    // Priority 2: Check local rule via AccountingRuleEngine.matchNote
                    val ruleMatch = withContext(Dispatchers.IO) {
                        com.taostudio.tapaccounting.capture.rules.AccountingRuleEngine.matchNote(ctx, currentRemark)
                    }
                    if (ruleMatch != null) {
                        applyCategoryName(ruleMatch.categoryName, BillRuleProvenance.Source.RULE, ruleMatch.ruleId)
                        currentRuleKeyword = ruleMatch.keyword
                        withContext(Dispatchers.IO) {
                            CapturePluginClient.updateCaptureDraft(
                                context = ctx,
                                captureId = cId,
                                note = currentRemark,
                                categoryName = ruleMatch.categoryName,
                                categorySource = BillRuleProvenance.Source.RULE,
                            )
                        }
                        isSaving = true
                        performSaveWithLock()
                        return@launch
                    }

                    // Priority 3: AI classification
                    if (Prefs.getAiKey(ctx).isBlank()) {
                        Utils.toast(ctx, ctx.getString(R.string.toast_ai_no_key))
                        showCategoryPicker()
                        return@launch
                    }

                    btnSave.text = ctx.getString(R.string.toast_ai_classifying)
                    val aiCategory = try {
                        withContext(Dispatchers.IO) {
                            CaptureImportService.classifySingleNote(ctx, cId, currentRemark, type)
                        }
                    } catch (e: Exception) {
                        null
                    }

                    if (!isActivityAlive() || captureId != cId) return@launch
                    val latestRemark = etRemark.text?.toString()?.trim().orEmpty()
                    if (latestRemark != currentRemark) return@launch
                    if (currentCategoryName().isNotBlank()) return@launch

                    if (aiCategory.isNullOrBlank()) {
                        Utils.toast(ctx, ctx.getString(R.string.toast_ai_classify_failed))
                        showCategoryPicker()
                        return@launch
                    }

                    // AI succeeded
                    applyCategoryName(aiCategory, BillRuleProvenance.Source.AI)
                    withContext(Dispatchers.IO) {
                        CapturePluginClient.updateCaptureDraft(
                            context = ctx,
                            captureId = cId,
                            note = currentRemark,
                            categoryName = aiCategory,
                            categorySource = BillRuleProvenance.Source.AI,
                        )
                    }

                    val aiMode = CapturePrefs.getAiCategoryMode(ctx)
                    if (aiMode == CapturePrefs.AI_CATEGORY_CONFIRM) {
                        showAiConfirmBar()
                    } else {
                        isSaving = true
                        performSaveWithLock()
                    }
                } finally {
                    btnSave.isEnabled = true
                    btnSave.text = ctx.getString(R.string.save_and_record)
                }
            }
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
            val timeStr = tvTime.text.toString()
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
                db.categoryDao().getCategoriesListByType(categoryDbType)
                    .firstOrNull { it.name == finalCategory.substringAfterLast(" - ").substringAfterLast(" > ").trim() }
                    ?.id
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
                    latestRefundSource = null // 来源账单无效，按普通收入处理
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

                maybeAskLearnRule(finalCategory, type, rBill.remark, pendingCaptureId)

                if (pendingBills.isNotEmpty()) {
                    processNextPendingBill()
                } else {
                    onCloseRequest(true)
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
     * 不阻塞关窗；用户点“记住”才写 accounting_rules。
     */
    private fun maybeAskLearnRule(
        category: String,
        type: Int,
        note: String,
        captureId: String?,
    ) {
        if (captureId == null) return
        if (CapturePrefs.getRuleLearnMode(ctx) != CapturePrefs.RULE_LEARN_ASK) return
        if (type != 0 && type != 1) return
        val cleanNote = note.trim()
        val cleanCategory = category.trim()
        if (cleanNote.isEmpty() || cleanCategory.isEmpty()) return
        val leaf = cleanCategory.substringAfterLast(" - ").substringAfterLast(" > ").trim()
        if (leaf == "其他" || leaf == "差额调整") return

        val entry = RuleLearningManager.RuleLearnEntry(cleanNote, cleanCategory, type)
        // 与列表/批量/气泡/拆分共用同一套 ASK 提示。
        RuleAskCoordinator.showIfNeeded(ctx, listOf(entry))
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
            btnSave.text = ctx.getString(R.string.save_and_record)
        }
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
        }
    }

    private fun convertAmountBetweenCurrencies(amount: Double, fromCurrency: String, toCurrency: String): Double {
        if (fromCurrency.equals(toCurrency, ignoreCase = true)) return amount
        val fromRate = CurrencyManager.getRate(fromCurrency) ?: 1.0
        val toRate = CurrencyManager.getRate(toCurrency) ?: 1.0
        if (fromRate == 0.0) return amount
        return (amount / fromRate) * toRate
    }

    private var lastAiSuggestType: Int? = null
    private var lastAiSuggestCategory: String? = null
    private var lastAiSuggestAccount1: String? = null
    private var lastAiSuggestAccount2: String? = null
    private var lastAiSuggestOriginalText: String? = null

    fun fillDataToUi(json: JSONObject, showToast: Boolean = true, forceMultiMode: Boolean = false) {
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
            if (spinnerPos in 0..maxSpinnerPos) spType.setSelection(spinnerPos)
        }
        
        val assetNameFromJson = json.optString("asset_name", json.optString("account", ""))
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
                                spType.setSelection(3)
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
        if (time.isNotEmpty()) tvTime.text = time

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
        if (!isAssetFeatureEnabled) return
        if (json.optInt("type", -1) != Bill.TYPE_TRANSFER) return
        if (json.optInt("subType", 0) == Bill.SUBTYPE_REPAYMENT) return

        val fromName = json.optString("asset_name", json.optString("account", "")).trim()
        val toName = json.optString("to_asset_name", json.optString("to_account", "")).trim()

        scope.launch(Dispatchers.IO) {
            val db = AppDatabase.getDatabase(ctx)
            val fromAsset = db.assetDao().getAssetByName(fromName)
            val toAsset = db.assetDao().getAssetByName(toName)
            val validTransfer = fromName.isNotEmpty() && toName.isNotEmpty() && fromAsset != null && toAsset != null
            if (validTransfer) return@launch

            withContext(Dispatchers.Main) {
                if (spType.selectedItemPosition == 2) {
                    spType.setSelection(0)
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

}
