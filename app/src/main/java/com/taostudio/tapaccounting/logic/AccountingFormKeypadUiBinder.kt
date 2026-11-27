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
 * Target 1.3 数字键盘/类型切换模块：键盘 160ms 舞台动画、表达式预览、快捷日期胶囊、类型分段控件与全彩图标渲染。
 * 所有实现均为 [AccountingFormController] 的同包扩展，状态仍由控制器单点持有。
 */

internal fun AccountingFormController.refreshSelectionIcons() {
    refreshAccountIconForName(tvAccount.text?.toString().orEmpty())
    refreshAccount2IconForName(tvAccount2.text?.toString().orEmpty())
    refreshCategoryIconForSelection(tvCategory.text?.toString().orEmpty())
}

internal fun AccountingFormController.resetAccountIconToEmoji() {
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

internal fun AccountingFormController.resetAccount2IconToEmoji() {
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

internal fun AccountingFormController.formatAssetBalance(asset: Asset): String {
    val symbol = CurrencyManager.getSymbol(asset.currency)
    val amount = String.format(Locale.getDefault(), "%.2f", asset.balance)
    return "$symbol$amount"
}

/** 未选中分类（或分类解析不到图标）时的占位：显示「其他」分类的四格图标。 */
internal fun AccountingFormController.showDefaultCategoryIcon() {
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

internal fun AccountingFormController.refreshAccountIconForName(name: String) {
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

internal fun AccountingFormController.refreshCategoryIconForSelection(selection: String) {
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

internal fun AccountingFormController.beginFormTransition() {
    val container = rootView as? ViewGroup ?: return
    if (!container.isLaidOut) return
    val transition = AutoTransition().apply {
        duration = 190L
        interpolator = formTransitionInterpolator
    }
    TransitionManager.beginDelayedTransition(container, transition)
}

internal fun AccountingFormController.updateSegmentedTypeUi(position: Int) {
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
internal fun AccountingFormController.installTypeSegmentLayoutSync() {
    val container = layoutTypeSegmented ?: return
    container.addOnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
        if (right - left != oldRight - oldLeft) {
            val maxIdx = if (isAssetFeatureEnabled) 3 else 1
            updateSegmentedTypeUi(spType.selectedItemPosition.coerceIn(0, maxIdx))
        }
    }
}

internal fun AccountingFormController.moveTypeThumbTo(target: View, animate: Boolean) {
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
internal fun AccountingFormController.selectType(position: Int) {
    val maxIdx = if (isAssetFeatureEnabled) 3 else 1
    val safePos = position.coerceIn(0, maxIdx)
    spType.setSelection(safePos, false)
    onTypeChanged(safePos)
}

/** 统一处理 spinner position 变化：0=支出,1=收入,2=转账,3=还款 */
internal fun AccountingFormController.onTypeChanged(position: Int) {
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

internal fun AccountingFormController.displayUiTime(millis: Long) {
    uiTimeMillis = millis
    tvTime.text = uiTimeShortFormat.format(Date(millis))
    updateTimeQuickChipStates()
}

internal fun AccountingFormController.displayUiTimeFromRaw(raw: String) {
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

internal fun AccountingFormController.parseUiTimeToMillis(text: String): Long? {
    if (uiTimeMillis > 0L) return uiTimeMillis
    val value = text.trim()
    if (value.isEmpty()) return null
    return try {
        uiTimeFullFormat.parse(value)?.time
    } catch (e: Exception) {
        null
    }
}

internal fun AccountingFormController.refreshAccount2IconForName(name: String) {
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

internal fun AccountingFormController.setupAmountKeypad() {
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

internal fun AccountingFormController.resetBodyKeypadStageToForm() {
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

internal fun AccountingFormController.applyQuickDateOffset(daysOffset: Int) {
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

internal fun AccountingFormController.updateTimeQuickChipStates() {
    val millis = parseUiTimeToMillis(tvTime.text?.toString().orEmpty()) ?: return
    val chip = AccountingFormController.resolveQuickDateChip(millis)
    val activeTextColor = ctx.getColor(R.color.on_brand_primary)
    val idleTextColor = ctx.getColor(R.color.text_secondary)
    btnTimeToday?.apply {
        val isToday = chip == AccountingFormController.Companion.QuickDateChip.TODAY
        if (isToday) setBackgroundResource(R.drawable.bg_time_quick_chip_active)
        else setBackgroundColor(Color.TRANSPARENT)
        setTextColor(if (isToday) activeTextColor else idleTextColor)
        setTypeface(null, if (isToday) Typeface.BOLD else Typeface.NORMAL)
    }
    btnTimeYesterday?.apply {
        val isYesterday = chip == AccountingFormController.Companion.QuickDateChip.YESTERDAY
        if (isYesterday) setBackgroundResource(R.drawable.bg_time_quick_chip_active)
        else setBackgroundColor(Color.TRANSPARENT)
        setTextColor(if (isYesterday) activeTextColor else idleTextColor)
        setTypeface(null, if (isYesterday) Typeface.BOLD else Typeface.NORMAL)
    }
}

internal fun AccountingFormController.showAmountKeypad() {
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
    val targetHeight = formBody.height.coerceAtLeast(dp(280))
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
        duration = AccountingFormController.KEYPAD_ANIM_DURATION_MS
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

internal fun AccountingFormController.hideAmountKeypadImpl() {
    if (!isAmountKeypadVisible) return
    amountKeypad?.normalize()
    closeAmountKeypad()
}

internal fun AccountingFormController.handleBackPressedImpl(): Boolean {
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

internal fun AccountingFormController.closeAmountKeypad() {
    isAmountKeypadVisible = false
    // 小键盘收起瞬间打点：下方露出的 AI 入口在短窗口内忽略点击，防「确定」连点误触。
    markKeypadClosedForAiGuard(SystemClock.elapsedRealtime())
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
        duration = AccountingFormController.KEYPAD_ANIM_DURATION_MS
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

internal fun AccountingFormController.hideSystemImeIfOpen() {
    val imm = ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
    imm.hideSoftInputFromWindow(rootView.windowToken, 0)
}

internal fun AccountingFormController.updateKeypadConfirmButton() {
    val btn = amountKeypad?.confirmButton as? TextView ?: return
    val raw = etMoney.text?.toString().orEmpty()
    when (AccountingFormController.resolveKeypadConfirmAction(raw)) {
        AccountingFormController.Companion.KeypadConfirmAction.EQUALS -> {
            btn.text = "="
            val valid = amountKeypad?.isValid() == true
            btn.isEnabled = valid
            btn.alpha = if (valid) 1.0f else 0.45f
        }
        AccountingFormController.Companion.KeypadConfirmAction.CONFIRM -> {
            btn.text = ctx.getString(R.string.confirm_action)
            btn.isEnabled = true
            btn.alpha = 1.0f
        }
    }
}

internal fun AccountingFormController.confirmAmountInput() {
    val raw = etMoney.text?.toString().orEmpty()
    if (AccountingFormController.resolveKeypadConfirmAction(raw) == AccountingFormController.Companion.KeypadConfirmAction.EQUALS) {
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
