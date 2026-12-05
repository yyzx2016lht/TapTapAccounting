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
    internal val ctx: Context,
    internal val rootView: View,
    internal val onCloseRequest: (isSaved: Boolean) -> Unit,
    /** 当容器高度锁定后回调（悬浮窗需要同步更新 WindowManager params 高度，防止跳动） */
    val onHeightLocked: ((lockedHeight: Int) -> Unit)? = null,
    /** 「记一笔」的默认时间；null 表示用当前时间（见 BillEntryDefaults） */
    internal val defaultTimeMillis: Long? = null,
    /** 支付捕获插件的幂等键；普通记账为 null（见 :capture-contract）。 */
    internal var captureId: String? = null,
    /** 批次追踪 id，只做日志，不参与幂等。 */
    internal var requestId: String? = null
) {
    internal val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())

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

    // ---- Target 1.3：以下公开入口保持签名不变，实现委托到同包模块 ----
    fun showCategoryPicker() = showCategoryPickerImpl()

    fun hideAmountKeypad() = hideAmountKeypadImpl()

    fun handleBackPressed(): Boolean = handleBackPressedImpl()

    fun setCurrency(currencyCode: String) = setCurrencyImpl(currencyCode)

    fun fillDataToUi(json: JSONObject, showToast: Boolean = true, forceMultiMode: Boolean = false) =
        fillDataToUiImpl(json, showToast, forceMultiMode)

    fun applyRefundSource(
        bill: com.taostudio.tapaccounting.data.local.entity.Bill,
        fillAmount: Boolean = true,
        fillAsset: Boolean = true,
        fillCategory: Boolean = true,
        editingExistingRefund: Boolean = false,
    ) = applyRefundSourceImpl(bill, fillAmount, fillAsset, fillCategory, editingExistingRefund)

    fun clearRefundSource() = clearRefundSourceImpl()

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

    internal var userPickedAccount1 = false

    internal var onRemarkChanged: ((String) -> Unit)? = null
    internal var suppressRemarkCallback = false
    internal var onCategoryChanged: ((String) -> Unit)? = null
    internal var suppressCategoryCallback = false

    /** 输入法收起（用户点返回/收起键盘）时回调；待记悬浮窗用它触发自动分类。 */
    var onImeClosed: (() -> Unit)? = null

    /**
     * 保存键点击前置拦截：返回 true 表示调用方接管本次点击（例如待记的「拆分记账」）。
     * 用 OnClickListener 钩子而不是 OnTouchListener，保留原生按压态/涟漪/performClick。
     */
    var onSaveClickIntercept: (() -> Boolean)? = null

    /** 分类行点击前置拦截（同上，拆分模式下改为提示走拆单预览）。 */
    var onCategoryClickIntercept: (() -> Boolean)? = null

    /** 拆分模式保存按钮状态守卫：返回 true 表示调用方已接管 btnSave 与 tvSaveDisabledHint。 */
    var splitSaveGuardHandler: (() -> Boolean)? = null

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
        currencyCode = safeSelectedCurrency(),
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

    internal fun restoreBlankDraft() {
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

    internal fun clearAiSuggestionState() {
        lastAiSuggestOriginalText = null
        lastAiSuggestType = null
        lastAiSuggestCategory = null
        lastAiSuggestAccount1 = null
        lastAiSuggestAccount2 = null
    }

    internal fun resetTransientRateState() {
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
        if (directResultInfo == null && splitSaveGuardHandler?.invoke() == true) {
            updateKeypadConfirmButton()
            return
        }
        tvSaveDisabledHint?.setText(R.string.pending_save_hint_need_category_or_remark)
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

    internal fun updateCategoryBadge() {
        val badge = tvCategorySourceBadge ?: return
        if (isRefundMode || captureId == null || currentCategoryName().isBlank()) {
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



    // ---- DIRECT 结果条（AI 直接入账后的结果提示 + 撤销规则 / 改分类）----

    /**
     * 显示结果条：复用同一视图（不叠加）；收起金额键盘避免遮挡；关闭后走延迟收尾。
     * 结果条位于表单底部（layout_form_content 内、金额键盘之前）。
     */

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
        runCatching { remarkBarDialog?.dismiss() }
        remarkBarDialog = null
        directResultBar?.visibility = View.GONE
        directResultInfo = null
        pendingAfterDirectResult = null
        directRecategoryHook = null
        onSaveClickIntercept = null
        onCategoryClickIntercept = null
        splitSaveGuardHandler = null
        aiAssistantInstance?.shutdown()
        aiAssistantInstance = null
        scope.cancel()
    }
    internal var editingBillId: Long? = null

    /** 表单时间行的真实时间戳；显示文本是精简后的 MM-dd HH:mm。 */
    internal var uiTimeMillis: Long = 0L
    internal var formExcludeFromStats: Boolean = false
    internal var currentCategorySource: String? = null
    internal var currentCategoryRuleId: Long? = null
    internal var currentRuleKeyword: String? = null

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

    internal var directResultBar: LinearLayout? = null
    internal var directResultText: TextView? = null
    internal var directResultInfo: DirectResultInfo? = null
    /** 结果条关闭后要执行的收尾（挂起的 onCloseRequest）；null 表示无挂起。 */
    internal var pendingAfterDirectResult: (() -> Unit)? = null
    /** 改分类一次钩子：在 showCategoryPicker 回调后持久化已入账账单的分类。 */
    internal var directRecategoryHook: ((String) -> Unit)? = null

    internal val saveLock = SaveReentryLock()
    internal var isSaving: Boolean
        get() = saveLock.isLocked()
        set(value) {
            if (value) saveLock.tryAcquire() else saveLock.release()
        }
    internal val etMoney: EditText = rootView.findViewById(R.id.et_amount)
    internal val spType: Spinner = rootView.findViewById(R.id.spinner_type)
    internal val layoutAccount: View = rootView.findViewById(R.id.layout_account)
    internal val tvAccount: TextView = rootView.findViewById(R.id.tv_account)
    internal val ivAccountIcon: ImageView? = rootView.findViewById(R.id.iv_account_icon)
    internal val tvAccountIconEmoji: TextView? = rootView.findViewById(R.id.tv_account_icon_emoji)
    internal val layoutAccount2: View = rootView.findViewById(R.id.layout_account_2)
    internal val tvAccount2: TextView = rootView.findViewById(R.id.tv_account_2)
    internal val ivAccount2Icon: ImageView? = rootView.findViewById(R.id.iv_account_2_icon)
    internal val tvAccount2IconEmoji: TextView? = rootView.findViewById(R.id.tv_account_2_icon_emoji)
    internal val tvAccountAmount: TextView? = rootView.findViewById(R.id.tv_account_amount)
    internal val tvAccount2Amount: TextView? = rootView.findViewById(R.id.tv_account_2_amount)
    internal val btnSwapAccounts: View? = rootView.findViewById(R.id.btn_swap_accounts)
    internal val layoutCategory: View = rootView.findViewById(R.id.layout_category)
    internal val tvCategory: TextView = rootView.findViewById(R.id.tv_category)
    internal val tvCategorySourceBadge: TextView? = rootView.findViewById(R.id.tv_category_source_badge)
    internal val ivCategoryIcon: ImageView? = rootView.findViewById(R.id.iv_category_icon)
    internal val tvCategoryIconEmoji: TextView? = rootView.findViewById(R.id.tv_category_icon_emoji)
    internal val layoutFee: View = rootView.findViewById(R.id.layout_fee)
    internal val etFee: EditText = rootView.findViewById(R.id.et_fee)
    internal val tvTime: TextView = rootView.findViewById(R.id.tv_time)
    internal val etRemark: EditText = rootView.findViewById(R.id.et_remark)
    internal val btnExpandRemark: ImageView? = rootView.findViewById(R.id.btn_expand_remark)
    internal val tvSaveDisabledHint: TextView? = rootView.findViewById(R.id.tv_save_disabled_hint)
    internal val layoutFormActions: LinearLayout? = rootView.findViewById(R.id.layout_form_actions)
    internal val layoutAiConfirmBar: LinearLayout? = rootView.findViewById(R.id.layout_ai_confirm_bar)
    internal val btnAiChangeCategory: Button? = rootView.findViewById(R.id.btn_ai_change_category)
    internal val btnAiConfirmSave: Button? = rootView.findViewById(R.id.btn_ai_confirm_save)
    internal val btnSave: Button = rootView.findViewById(R.id.btn_save)
    internal val btnCancel: Button = rootView.findViewById(R.id.btn_cancel)
    internal val tvTitle: TextView? = rootView.findViewById(R.id.tv_title)
    internal val cbQueuePaymentGroup: android.widget.CheckBox? = rootView.findViewById(R.id.cb_queue_payment_group)
    val btnVoice: ImageView = rootView.findViewById(R.id.btn_ai_voice)
    val layoutAiEntry: LinearLayout = rootView.findViewById(R.id.layout_ai_entry)
    val layoutAiTextEntry: LinearLayout = rootView.findViewById(R.id.layout_ai_text_entry)
    val btnAiIcon: ImageView = rootView.findViewById(R.id.btn_ai_magic)
    internal val spCurrency: Spinner = rootView.findViewById(R.id.spinner_currency)
    internal val layoutBook: View = rootView.findViewById(R.id.layout_book)
    internal val tvBook: TextView = rootView.findViewById(R.id.tv_book)
    internal val tvFormModeBadge: TextView? = rootView.findViewById(R.id.tv_form_mode_badge)
    internal val tvAmountCurrencyPrefix: TextView? = rootView.findViewById(R.id.tv_amount_currency_prefix)
    internal val layoutTypeSegmented: View? = rootView.findViewById(R.id.layout_type_segmented)
    internal val viewTypeActiveThumb: View? = rootView.findViewById(R.id.view_type_active_thumb)
    internal val segTypeExpense: TextView? = rootView.findViewById(R.id.seg_type_expense)
    internal val segTypeIncome: TextView? = rootView.findViewById(R.id.seg_type_income)
    internal val segTypeTransfer: TextView? = rootView.findViewById(R.id.seg_type_transfer)
    internal val segTypeRepayment: TextView? = rootView.findViewById(R.id.seg_type_repayment)
    internal var typeThumbAnimator: ValueAnimator? = null
    /** 最近一次真正应用过的类型位置；用于吸收 GONE Spinner/代码回填的重复回调。 */
    internal var lastAppliedTypePosition: Int = -1
    internal var amountColorAnimator: ValueAnimator? = null
    internal var lastSegmentedPosition: Int = -1
    internal val thumbInterpolator = PathInterpolator(0.22f, 1f, 0.36f, 1f)
    internal val formTransitionInterpolator = PathInterpolator(0.2f, 0f, 0f, 1f)
    internal val btnTimeToday: TextView? = rootView.findViewById(R.id.btn_time_today)
    internal val btnTimeYesterday: TextView? = rootView.findViewById(R.id.btn_time_yesterday)
    internal val formBodyView: View? = rootView.findViewById(R.id.layout_form_body)
    internal val scrollFormFields: androidx.core.widget.NestedScrollView? = rootView.findViewById(R.id.scroll_form_fields)
    internal var remarkBarDialog: android.app.Dialog? = null
    fun isRemarkInputBarShowing(): Boolean = remarkBarDialog?.isShowing == true

    /** 将当前聚焦的输入框（如手续费）滚动到内部滚动区可见范围。 */
    fun scrollFocusedInputIntoView() {
        val scroll = scrollFormFields ?: return
        val focused = if (etFee.hasFocus()) etFee else return
        scroll.post {
            val content = scroll.getChildAt(0) as? ViewGroup ?: return@post
            val rect = Rect()
            focused.getDrawingRect(rect)
            rect.bottom += dp(12)
            content.offsetDescendantRectToMyCoords(focused, rect)
            scroll.requestChildRectangleOnScreen(content, rect, false)
        }
    }
    internal var isEditBillMode: Boolean = false
    internal var amountKeypadView: View? = null
    internal var amountKeypad: AmountKeypad? = null
    internal var isAmountKeypadVisible: Boolean = false
    internal var keypadTransitionAnimator: ValueAnimator? = null
    /** 小键盘收起时刻（elapsedRealtime）：收起后短窗口内忽略 AI 入口点击，防「确定」连点误触。 */
    internal var keypadClosedAtUptimeMs: Long = 0L
    internal fun markKeypadClosedForAiGuard(nowUptimeMs: Long) {
        keypadClosedAtUptimeMs = nowUptimeMs
    }
    internal fun shouldSuppressAiEntry(nowUptimeMs: Long): Boolean =
        TransferConstraintGuard.shouldSuppressAiEntry(keypadClosedAtUptimeMs, nowUptimeMs)
    internal var globalFocusListener: ViewTreeObserver.OnGlobalFocusChangeListener? = null

    // 退款来源账单相关（收入模式下可选退款来源）
    internal val layoutRefundSource: View? = rootView.findViewById(R.id.layout_refund_source)
    internal val tvRefundSourceBill: TextView? = rootView.findViewById(R.id.tv_refund_source_bill)
    /** 分类行右侧的"退款"切换标签（收入模式时显示，点击进入退款模式） */
    internal val tvRefundToggle: TextView? = rootView.findViewById(R.id.tv_refund_toggle)
    /** 退款行右侧的"取消退款"标签 */
    internal val tvRefundBadge: View? = rootView.findViewById(R.id.tv_refund_badge)
    /** 用户选中的退款来源支出账单，null 表示未选择（普通收入） */
    internal var selectedRefundSourceBill: com.taostudio.tapaccounting.data.local.entity.Bill? = null
    /**
     * 退款模式状态机（唯一真相源，见 [RefundModeController]）：
     * 原账单对象仍由 [selectedRefundSourceBill] 持有（Android/DB 侧），模式位转移规则归控制器。
     * 既有读写点保持 `isRefundMode` 不变，零感知。
     */
    internal val refundModeController = RefundModeController()
    /** 当前是否处于退款模式（分类行被退款来源行替换） */
    internal var isRefundMode: Boolean
        get() = refundModeController.isInRefundMode()
        set(value) {
            if (value) refundModeController.enterRefundMode() else refundModeController.exitRefundMode()
        }
    /** 表单填充代次：每次 fillDataToUi / 主动清退款态时 +1，异步回调过期直接丢弃。 */
    internal var fillGeneration: Long = 0L

    /** 当前表单选定的账本（独立于全局选中账本，初始值同步全局） */
    internal var selectedFormBook: String =
        BookAccountManager.resolveWritableBook(ctx, BookAccountManager.getSelectedBook(ctx))

    internal var aiAssistantInstance: AiAssistant? = null
    internal val aiAssistant: AiAssistant
        get() = aiAssistantInstance ?: AiAssistant(ctx).also { aiAssistantInstance = it }
    internal val isAssetFeatureEnabled: Boolean
        get() = Prefs.isAssetFeatureEnabled(ctx)

    internal var customTransferRate: Double? = null
    internal var customTargetAmount: Double? = null
    internal var savedTransferRateForEdit: Double? = null
    internal var isSpinnersInitialized = false
    /** 转账模式下用户是否已打开过汇率窗口并确认 */
    internal var hasConfirmedExchangeRate: Boolean = false

    // 支出/收入跨币种汇率确认
    /** 当选择的币种与账户1币种不同时，用户是否已确认过汇率 */
    internal var hasConfirmedCurrencyRate: Boolean = false
    /** 用户在汇率窗口中确认的实际扣减金额（账户币种） */
    internal var customCurrencyTargetAmount: Double? = null
    /** 支出/收入场景中用户手动确认的汇率 */
    internal var customCurrencyRate: Double? = null
    /** 程序自动调用 setCurrency() 时置 true，避免触发用户切换逻辑 */
    internal var isProgrammaticCurrencyChange: Boolean = false
    internal var pendingInvestmentSchedule: InvestmentInterestService.InvestmentSchedule? = null
    internal var hasCheckedInvestmentSchedulePrompt: Boolean = false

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





    /** B-06: 表单时间行只显示「MM-dd HH:mm」，秒数与年份不再挤占视觉。 */
    internal val uiTimeShortFormat: SimpleDateFormat
        get() = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())

    internal val uiTimeFullFormat: SimpleDateFormat
        get() = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())











    /** 进入退款模式：隐藏分类行，显示退款来源账单行 */







    internal var isMissingRateDialogShowing = false


    internal var hasFinishedSaveFlow = false




    internal val pendingBills = mutableListOf<JSONObject>()
    internal var isProcessingPendingBillQueue: Boolean = false
    internal var totalPendingBillCount: Int = 0
    /** 图片识别出多笔时，同一队列共用的扣款组 ID（见 [PaymentGroups]）。 */
    internal var pendingQueuePaymentGroupId: String? = null



    internal var lastAiSuggestType: Int? = null
    internal var lastAiSuggestCategory: String? = null
    internal var lastAiSuggestAccount1: String? = null
    internal var lastAiSuggestAccount2: String? = null
    internal var lastAiSuggestOriginalText: String? = null



    companion object {
        internal const val KEYPAD_ANIM_DURATION_MS = 160L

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
         * 编辑已有账单（[editingBillId] != null）时原账单可能已删除或尚在异步加载中，
         * 放行保存以免死锁；仅新增/待记模式按未关联退款拦截。
         */
        internal fun shouldInterceptUnlinkedRefund(
            isRefundMode: Boolean,
            hasRefundSource: Boolean,
            editingBillId: Long?,
        ): Boolean = editingBillId == null &&
            shouldInterceptUnlinkedRefund(isRefundMode, hasRefundSource)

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
