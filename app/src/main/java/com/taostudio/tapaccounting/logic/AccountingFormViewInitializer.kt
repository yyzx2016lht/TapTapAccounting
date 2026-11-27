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
import android.os.SystemClock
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
 * Target 1.3 视图初始化模块：可见性、Spinner/币种、账本默认值、监听器装配与 dp 换算。
 * 所有实现均为 [AccountingFormController] 的同包扩展，状态仍由控制器单点持有。
 */

internal fun AccountingFormController.setupListeners() {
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
            R.id.layout_account, R.id.tv_account -> showFromAccountPicker()
            R.id.layout_category, R.id.tv_category -> {
                if (onCategoryClickIntercept?.invoke() == true) return@OnClickListener
                if (!isActivityAlive()) return@OnClickListener
                showCategoryPicker()
            }
            R.id.layout_account_2, R.id.tv_account_2 -> showToAccountPicker()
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

    rootView.findViewById<View>(R.id.layout_time)?.setOnClickListener { showDateTimePicker() }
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
        // 小键盘刚收起（确定连点落在 AI 入口位置）时吞掉本次点击，停顿后恢复正常。
        if (shouldSuppressAiEntry(SystemClock.elapsedRealtime())) return@setOnClickListener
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

    // 备注槽作为触发器：点击弹出贴键盘专属备注输入栏，主记账卡片保持静止不动
    etRemark.isFocusable = false
    etRemark.isFocusableInTouchMode = false
    etRemark.isCursorVisible = false
    etRemark.isClickable = true
    val openRemarkBar = View.OnClickListener {
        hideAmountKeypad()
        showRemarkInputBar()
    }
    etRemark.setOnClickListener(openRemarkBar)
    (etRemark.parent as? View)?.setOnClickListener(openRemarkBar)
    installImeCloseWatcher()
    installRemarkFocusKeypadCollapse()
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

internal fun AccountingFormController.setupVisibility() {
    rootView.findViewById<LinearLayout>(R.id.layout_ai_entry)?.visibility = if (Prefs.isShowAiText(ctx)) View.VISIBLE else View.GONE
    btnVoice.visibility = if (Prefs.isShowAiVoice(ctx)) View.VISIBLE else View.GONE
    val isMultiCurrency = Prefs.isShowMultiCurrency(ctx)
    spCurrency.visibility = if (isMultiCurrency) View.VISIBLE else View.GONE
    spCurrency.isEnabled = isMultiCurrency
    spCurrency.isClickable = isMultiCurrency
    if (!isMultiCurrency) {
        spCurrency.adapter = singleCurrencyAdapter("CNY")
    } else {
        setupCurrencySpinner()
    }
    layoutBook.visibility = if (Prefs.isShowBookEntry(ctx)) View.VISIBLE else View.GONE
    rootView.findViewById<View?>(R.id.line_book)?.visibility = layoutBook.visibility

    // 记账页面 AI 对话入口按钮
    val btnOpenAiChat = rootView.findViewById<android.view.View>(R.id.btn_open_ai_chat)
    btnOpenAiChat?.visibility = View.GONE
}

internal fun AccountingFormController.isCurrentUiMultiMode(): Boolean = true

internal fun AccountingFormController.setupSpinner() {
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

internal fun AccountingFormController.applyAssetFeatureMode() {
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

internal fun AccountingFormController.setupCurrencySpinner() {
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

internal fun AccountingFormController.updateCurrencyPrefix(currencyCode: String?) {
    val code = currencyCode?.takeIf { it.isNotBlank() } ?: "CNY"
    val symbol = CurrencyData.getInfo(code)?.symbol ?: CurrencyManager.getSymbol(code)
    tvAmountCurrencyPrefix?.text = symbol.ifBlank { code }
}

/**
 * 切换 spCurrency 的交互模式：
 * - isTransferMode=true：禁用下拉，点击直接弹汇率窗口（作为汇率设置入口）
 * - isTransferMode=false：恢复正常 Spinner 下拉选择
 */
internal fun AccountingFormController.updateCurrencySpinnerMode(isTransferMode: Boolean) {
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
                updateCurrencyPrefix(safeSelectedCurrency())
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

internal fun AccountingFormController.setupDefaults() {
    displayUiTime(defaultTimeMillis ?: System.currentTimeMillis())
    if (BookAccountManager.isBookCollapsed(ctx, selectedFormBook)) {
        selectedFormBook = BookAccountManager.getDefaultBook(ctx)
    }
    tvBook.text = selectedFormBook
}

internal fun AccountingFormController.setCurrencyImpl(currencyCode: String) {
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
        try {
            if (!Prefs.isShowMultiCurrency(ctx)) {
                // 单币种展示模式：下拉隐藏且适配器只有 1 项，直接换成目标币种。
                // 否则 setSelection(index>=1) 会留下非法选中位，
                // 下次读 selectedItem 即抛 IndexOutOfBounds（编辑外币账单保存失败的根因）。
                spCurrency.adapter = singleCurrencyAdapter(normalized)
                spCurrency.setSelection(0)
            } else if (index < (spCurrency.adapter?.count ?: 0)) {
                spCurrency.setSelection(index)
            }
        } finally {
            isProgrammaticCurrencyChange = false
        }
        updateCurrencyPrefix(normalized)
    }
}

/**
 * Spinner 在单币种模式下只有 1 项，历史选中位可能越界；
 * 直接读 selectedItem 会抛 IndexOutOfBounds（且保存链路跑在 IO 线程，适配器可能正在主线程替换）。
 * 所有读取记账币种的地方必须走这里。
 */
internal fun AccountingFormController.safeSelectedCurrency(default: String = "CNY"): String {
    return try {
        val adapter = spCurrency.adapter ?: return default
        val pos = spCurrency.selectedItemPosition
        if (pos in 0 until adapter.count) {
            (adapter.getItem(pos) as? String) ?: default
        } else {
            default
        }
    } catch (_: Exception) {
        default
    }
}

internal fun AccountingFormController.singleCurrencyAdapter(code: String): ArrayAdapter<String> {
    return object : ArrayAdapter<String>(ctx, android.R.layout.simple_spinner_item, listOf(code)) {
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val v = super.getView(position, convertView, parent) as TextView
            v.text = code
            v.textSize = 13f
            v.setTextColor(ctx.getColor(R.color.text_secondary))
            v.gravity = Gravity.CENTER
            return v
        }
    }
}

internal fun AccountingFormController.dp(value: Int): Int {
    return (value * rootView.resources.displayMetrics.density).toInt()
}
