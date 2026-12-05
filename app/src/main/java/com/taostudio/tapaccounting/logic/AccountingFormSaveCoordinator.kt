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
 * Target 1.3 保存协调模块：保存锁、校验守卫、汇率确认、入库/编辑事务与保存后回调。
 * 所有实现均为 [AccountingFormController] 的同包扩展，状态仍由控制器单点持有，避免双份状态。
 */

internal fun AccountingFormController.triggerSaveClick(view: View?, collapseKeypad: Boolean) {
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

internal fun AccountingFormController.parseAmountInput(): Double? {
    val raw = etMoney.text?.toString()?.trim().orEmpty()
    if (raw.isEmpty()) return null
    return AmountExpression.evaluate(raw)
}

internal fun AccountingFormController.showExchangeDialog() {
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
            val currentSpinnerCurrency = safeSelectedCurrency()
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
internal fun AccountingFormController.showCurrencyExchangeDialog(onConfirmed: () -> Unit) {
    val money = parseAmountInput() ?: 0.0
    val selectedCurrency = safeSelectedCurrency()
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

internal fun AccountingFormController.showInvestmentScheduleDialog(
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

internal fun AccountingFormController.formatDateForSchedule(timeMillis: Long): String {
    return SimpleDateFormat("yyyy-MM-dd E", Locale.getDefault()).format(Date(timeMillis))
}

internal fun AccountingFormController.parseLocalizedAmount(raw: String): Double {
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

internal fun AccountingFormController.handleSave() {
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
        if (AccountingFormController.isPendingSaveBlockedByCategory(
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

internal fun AccountingFormController.performSaveWithLock() {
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
            val currentSpinnerCurrency = safeSelectedCurrency()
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
        val selectedCurrency = safeSelectedCurrency()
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

        val selectedCurrency = safeSelectedCurrency()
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
                android.util.Log.e("SAVE_DEBUG", "replaceBill IAE: editingBillId=$editingBillId oldId=${oldBill?.id} newAmount=${rBill.amount} newType=${rBill.type} msg=${e.message}", e)
                withContext(Dispatchers.Main) {
                    Utils.toast(ctx, ctx.getString(R.string.toast_save_failed))
                }
                return@launch
            } catch (e: Exception) {
                android.util.Log.e("SAVE_DEBUG", "replaceBill unexpected: editingBillId=$editingBillId oldId=${oldBill?.id} newAmount=${rBill.amount} newType=${rBill.type} err=${e.javaClass.name}: ${e.message}", e)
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

        // 保存/编辑成功后把本次真实使用的资产沉淀下来：
        // 悬浮窗预填可能已由 AssetNameResolver 解析成真实资产，用户不再手动点选；
        // 此时也必须写映射并回写待记，否则账单有资产、待记/历史捕获仍是原始渠道名。
        if (pendingCaptureId != null && isAssetFeatureEnabled && asset1 != null) {
            runCatching {
                CapturePluginClient.updateCaptureDraft(
                    context = ctx,
                    captureId = pendingCaptureId,
                    assetName = asset1.name,
                    // 退款是“退回到哪个账户”，不能把原支付渠道改绑到退款账户。
                    rememberAsset = !isRefundMode,
                )
            }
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
                val info = AccountingFormController.DirectResultInfo(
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
            android.util.Log.e("SAVE_DEBUG", "performSave outer failed: editingBillId=$editingBillId type detectors err=${e.javaClass.name}: ${e.message}", e)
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

internal suspend fun AccountingFormController.ensureRequiredRatesReady(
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

internal fun AccountingFormController.showMissingRatesBlockingDialog(missingCurrencies: Set<String>, refreshSuccess: Boolean) {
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

internal data class RuleCreateSuggestion(
    val billId: Long,
    val originalText: String,
    val beforeType: Int?,
    val beforeCategory: String?,
    val finalType: Int,
    val finalCategory: String?,
    val finalAcc1: String?,
    val finalAcc2: String?
)

internal fun AccountingFormController.handleRulePromptAfterBookkeeping(suggestion: RuleCreateSuggestion) {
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

internal fun AccountingFormController.showCreateRuleDialog(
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

internal enum class RuleSaveResult { SAVED, SKIPPED }

internal suspend fun AccountingFormController.saveRuleWithDedupDecision(newRule: AiRule): RuleSaveResult {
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
internal suspend fun AccountingFormController.upsertUserAccountingRule(db: AppDatabase, newRule: AiRule, existingId: Long?) {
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

internal enum class RuleConflictDecision { OVERWRITE, CANCEL_RECORD, DISMISS }

internal suspend fun AccountingFormController.promptRuleConflictDecision(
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

internal fun AccountingFormController.normalizeRuleCategory(category: String?): String {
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
internal fun AccountingFormController.maybeAskLearnRule(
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

internal fun AccountingFormController.finishSaveFlow() {
    if (pendingBills.isNotEmpty()) {
        processNextPendingBill()
    } else {
        onCloseRequest(true)
    }
}

internal fun AccountingFormController.sanitizeAccountNameForSave(name: String): String =
    name.trim().takeUnless { isAccountPlaceholder(it) }.orEmpty()

internal fun AccountingFormController.sanitizeCategoryNameForSave(name: String): String {
    val text = name.trim()
    if (text.isEmpty()) return ""
    if (text == ctx.getString(R.string.select_category) ||
        text == ctx.getString(R.string.tap_select_category) ||
        text == ctx.getString(R.string.select_category_label)
    ) return ""
    return text
}
