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
import android.view.WindowManager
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
 * Target 1.3 选择器模块：分类/资产/目标资产/账本/币种/时间/退款来源以及备注编辑等弹窗与回调。
 * 所有实现均为 [AccountingFormController] 的同包扩展，状态仍由控制器单点持有。
 */

internal fun AccountingFormController.showCategoryPickerImpl() {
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

internal fun AccountingFormController.isAccountPlaceholder(name: String): Boolean {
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

internal fun AccountingFormController.adjustTypeByToAccount(toAccountName: String) {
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

internal fun AccountingFormController.swapAccounts() {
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

internal fun AccountingFormController.updateRemarkExpandIndicator() {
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

internal fun AccountingFormController.showExpandRemarkDialog() {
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

/**
 * 贴键盘专属备注输入栏（方案 A）：
 * 点击主卡片备注槽时，主卡片保持完全静止，输入栏通过 WindowInsetsAnimationCompat
 * 逐帧跟随软键盘平滑升降，无双重压暗、无两段跳动，实时回写 `etRemark`。
 */
internal fun AccountingFormController.showRemarkInputBar() {
    if (remarkBarDialog?.isShowing == true) return
    if (ctx is Activity && !isActivityAlive()) return

    val barView = LayoutInflater.from(ctx).inflate(R.layout.dialog_remark_input_bar, null)
    barView.elevation = dp(10).toFloat()
    barView.alpha = 0f
    barView.translationY = dp(48).toFloat()
    barView.isClickable = true

    val container = android.widget.FrameLayout(ctx).apply {
        layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        )
        addView(
            barView,
            android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM,
            ),
        )
    }

    val etInput = barView.findViewById<EditText>(R.id.et_remark_bar_input)
    val btnClear = barView.findViewById<ImageView>(R.id.btn_remark_bar_clear)
    val btnDone = barView.findViewById<TextView>(R.id.btn_remark_bar_done)
    val btnSaveBar = barView.findViewById<TextView>(R.id.btn_remark_bar_save)

    val initial = etRemark.text?.toString().orEmpty()
    etInput.setText(initial)
    etInput.setSelection(initial.length)
    btnClear.visibility = if (initial.isEmpty()) View.GONE else View.VISIBLE

    fun syncSaveBtnState() {
        val enabled = btnSave.isEnabled
        btnSaveBar.isEnabled = enabled
        btnSaveBar.alpha = if (enabled) 1.0f else 0.45f
    }
    syncSaveBtnState()

    val dialog = android.app.Dialog(ctx, android.R.style.Theme_Translucent_NoTitleBar)
    dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
    dialog.setContentView(container)
    dialog.setCanceledOnTouchOutside(true)
    remarkBarDialog = dialog

    var hasShownIme = false
    var isImeAnimating = false
    var isDismissing = false
    var lastImeBottom = 0
    var fallbackDismissPosted = false
    var savedFromBar = false

    fun finishDismiss() {
        if (dialog.isShowing) {
            runCatching { dialog.dismiss() }
        }
    }

    fun hideImeAndDismiss(immediate: Boolean = false) {
        if (isDismissing) return
        isDismissing = true
        val imm = ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(etInput.windowToken, 0)
        if (immediate || !hasShownIme) {
            finishDismiss()
        } else if (!fallbackDismissPosted) {
            fallbackDismissPosted = true
            container.postDelayed({ finishDismiss() }, 280L)
        }
    }

    container.setOnClickListener { hideImeAndDismiss() }

    etInput.addTextChangedListener(object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
        override fun afterTextChanged(s: Editable?) {
            val text = s?.toString().orEmpty()
            btnClear.visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
            if (etRemark.text?.toString().orEmpty() != text) {
                etRemark.setText(text)
                etRemark.setSelection(text.length.coerceAtMost(etRemark.text?.length ?: 0))
                updateRemarkExpandIndicator()
            }
            syncSaveBtnState()
        }
    })

    etInput.setOnEditorActionListener { _, actionId, _ ->
        if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_DONE ||
            actionId == android.view.inputmethod.EditorInfo.IME_ACTION_NEXT ||
            actionId == android.view.inputmethod.EditorInfo.IME_ACTION_UNSPECIFIED
        ) {
            hideImeAndDismiss()
            true
        } else {
            false
        }
    }

    btnClear.setOnClickListener {
        etInput.setText("")
        etInput.requestFocus()
    }
    btnDone.setOnClickListener { hideImeAndDismiss() }
    btnSaveBar.setOnClickListener {
        savedFromBar = true
        hideImeAndDismiss(immediate = true)
        btnSave.performClick()
    }

    dialog.setOnCancelListener {
        hideImeAndDismiss(immediate = true)
    }

    dialog.window?.let { win ->
        win.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
        win.decorView.setPadding(0, 0, 0, 0)
        win.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        win.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
        win.statusBarColor = Color.TRANSPARENT
        win.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            win.attributes.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        if (ctx !is Activity) {
            @Suppress("DEPRECATION")
            win.setType(
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                } else {
                    WindowManager.LayoutParams.TYPE_PHONE
                }
            )
        }
        val lp = win.attributes
        lp.width = WindowManager.LayoutParams.MATCH_PARENT
        lp.height = WindowManager.LayoutParams.MATCH_PARENT
        lp.gravity = Gravity.BOTTOM
        lp.y = 0
        lp.dimAmount = 0f
        lp.windowAnimations = 0
        win.attributes = lp
        androidx.core.view.WindowCompat.setDecorFitsSystemWindows(win, false)
        win.setSoftInputMode(
            WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING or
                WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE
        )

        androidx.core.view.ViewCompat.setWindowInsetsAnimationCallback(
            container,
            object : androidx.core.view.WindowInsetsAnimationCompat.Callback(DISPATCH_MODE_STOP) {
                override fun onPrepare(animation: androidx.core.view.WindowInsetsAnimationCompat) {
                    if ((animation.typeMask and androidx.core.view.WindowInsetsCompat.Type.ime()) != 0) {
                        isImeAnimating = true
                    }
                }

                override fun onProgress(
                    insets: androidx.core.view.WindowInsetsCompat,
                    runningAnimations: MutableList<androidx.core.view.WindowInsetsAnimationCompat>
                ): androidx.core.view.WindowInsetsCompat {
                    val imeAnim = runningAnimations.firstOrNull {
                        (it.typeMask and androidx.core.view.WindowInsetsCompat.Type.ime()) != 0
                    } ?: return insets
                    val imeBottom = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.ime()).bottom
                    barView.translationY = -imeBottom.toFloat()
                    val fraction = imeAnim.interpolatedFraction.coerceIn(0f, 1f)
                    val closing = isDismissing || (hasShownIme && imeBottom < lastImeBottom)
                    barView.alpha = if (closing) {
                        (1f - fraction * 1.25f).coerceIn(0f, 1f)
                    } else {
                        (fraction * 1.4f).coerceIn(0f, 1f)
                    }
                    lastImeBottom = imeBottom
                    return insets
                }

                override fun onEnd(animation: androidx.core.view.WindowInsetsAnimationCompat) {
                    if ((animation.typeMask and androidx.core.view.WindowInsetsCompat.Type.ime()) == 0) return
                    isImeAnimating = false
                    val rootInsets = androidx.core.view.ViewCompat.getRootWindowInsets(container)
                    val imeBottom = rootInsets?.getInsets(androidx.core.view.WindowInsetsCompat.Type.ime())?.bottom ?: 0
                    lastImeBottom = imeBottom
                    if (imeBottom > 0 && !isDismissing) {
                        hasShownIme = true
                        barView.translationY = -imeBottom.toFloat()
                        barView.alpha = 1f
                    } else if (hasShownIme || isDismissing) {
                        finishDismiss()
                    }
                }
            }
        )

        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(container) { _, insets ->
            if (!isImeAnimating) {
                val imeBottom = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.ime()).bottom
                val navBottom = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.navigationBars()).bottom
                lastImeBottom = imeBottom
                if (imeBottom > 0 && !isDismissing) {
                    hasShownIme = true
                    barView.translationY = -imeBottom.toFloat()
                    if (barView.alpha < 1f) {
                        barView.animate().alpha(1f).setDuration(120L).start()
                    }
                } else if (imeBottom == 0 && (hasShownIme || isDismissing)) {
                    finishDismiss()
                } else if (!hasShownIme && !isDismissing) {
                    // 键盘尚未弹起前保持隐身并停在底部导航栏上方，避免闪现再跳动。
                    barView.translationY = -navBottom.toFloat()
                }
            }
            insets
        }
    }

    dialog.setOnDismissListener {
        if (remarkBarDialog === dialog) {
            remarkBarDialog = null
        }
        // 独立全屏输入栏关闭时主悬浮窗不会再收到 IME 收起事件，
        // 这里补发一次，保证待记/悬浮窗修改场景仍能触发 AI 分类。
        if (!savedFromBar) {
            onImeClosed?.invoke()
        }
    }

    dialog.show()
    etInput.post {
        etInput.requestFocus()
        etInput.setSelection(etInput.text?.length ?: 0)
        val imm = ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.showSoftInput(etInput, InputMethodManager.SHOW_IMPLICIT)
    }
    // 兜底：若系统使用悬浮键盘/外接键盘导致 imeBottom 始终为 0，220ms 后平滑显示在底部。
    container.postDelayed({
        if (dialog.isShowing && !isDismissing && !hasShownIme && barView.alpha < 1f) {
            barView.animate().alpha(1f).translationY(0f).setDuration(150L).start()
        }
    }, 220L)
}

internal fun AccountingFormController.installImeCloseWatcher() {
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
internal fun AccountingFormController.installRemarkFocusKeypadCollapse() {
    val listener = ViewTreeObserver.OnGlobalFocusChangeListener { _, newFocus ->
        if (newFocus === etRemark || newFocus === etFee) {
            hideAmountKeypad()
            scrollFocusedInputIntoView()
        }
    }
    globalFocusListener = listener
    rootView.viewTreeObserver.addOnGlobalFocusChangeListener(listener)
}

internal fun AccountingFormController.enterRefundMode() {
    beginFormTransition()
    isRefundMode = true
    layoutCategory.visibility = View.GONE
    layoutRefundSource?.visibility = View.VISIBLE
    rootView.findViewById<View?>(R.id.line_refund_source)?.visibility = View.VISIBLE
    updateCategoryBadge()
    updateSaveButtonState()
}

/** 退款来源选择器（退款行点击 / 保存拦截共用）。 */
internal fun AccountingFormController.showRefundSourcePicker() {
    if (!isActivityAlive()) return
    OverlayDialogs.showRefundBillPickerDialog(
        ctx = ctx,
        onConfirm = { chosenBill -> applyRefundSource(chosenBill) },
    )
}

/**
 * P0-4：退款模式没选原账单时拦截保存，弹退款选择器让用户选，禁止普通落账。
 * 返回 true 表示已拦截（调用方直接 return）。
 * 只有显式退出退款模式（点「取消退款」/ clearRefundSource）后才按普通收入走；
 * 编辑已有退款账单（editingBillId != null）时不阻塞保存，避免原账单已删或未加载完时死锁。
 */
internal fun AccountingFormController.interceptUnlinkedRefundIfNeeded(): Boolean {
    if (!AccountingFormController.shouldInterceptUnlinkedRefund(
            isRefundMode = isRefundMode,
            hasRefundSource = selectedRefundSourceBill != null,
            editingBillId = editingBillId,
        )
    ) {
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
internal fun AccountingFormController.applyRefundSourceImpl(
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
    updateCategoryBadge()
    updateSaveButtonState()
}

/** 显式退出退款模式（例如用户改回普通收入）。 */
internal fun AccountingFormController.clearRefundSourceImpl() {
    fillGeneration++
    selectedRefundSourceBill = null
    if (isRefundMode) exitRefundMode()
}

internal fun AccountingFormController.isInRefundMode(): Boolean = isRefundMode

/** 退出退款模式：显示分类行，隐藏退款来源账单行，清空退款选择 */
internal fun AccountingFormController.exitRefundMode() {
    beginFormTransition()
    isRefundMode = false
    layoutCategory.visibility = View.VISIBLE
    layoutRefundSource?.visibility = View.GONE
    rootView.findViewById<View?>(R.id.line_refund_source)?.visibility = View.GONE
    selectedRefundSourceBill = null
    tvRefundSourceBill?.text = ctx.getString(R.string.select_refund_bill)
    tvRefundSourceBill?.setTextColor(ctx.getColor(R.color.text_secondary))
    updateCategoryBadge()
    updateSaveButtonState()
}

internal fun AccountingFormController.showBookPickerDialog() {
    val books = BookAccountManager.getBookAccounts(ctx)
    if (books.isEmpty()) return
    OverlayDialogs.showBookPickerDialog(ctx, books, selectedFormBook) { chosen ->
        selectedFormBook = BookAccountManager.resolveWritableBook(ctx, chosen)
        tvBook.text = selectedFormBook
    }
}

/** 检查 ctx 对应的 Activity 是否仍然存活（防止 BadTokenException） */
internal fun AccountingFormController.isActivityAlive(): Boolean {
    if (ctx !is android.app.Activity) return true  // 非 Activity ctx（如悬浮窗）跳过检查
    return !ctx.isFinishing && !ctx.isDestroyed
}

internal fun AccountingFormController.showOverlayFriendlyDatePicker(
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

internal fun AccountingFormController.showFromAccountPicker() {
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

internal fun AccountingFormController.showToAccountPicker() {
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

internal fun AccountingFormController.showDateTimePicker() {
    val initialTimeMillis = parseUiTimeToMillis(tvTime.text?.toString().orEmpty())
    if (isActivityAlive()) {
        OverlayDialogs.showCustomTimePicker(ctx, initialTimeMillis = initialTimeMillis) {
            displayUiTimeFromRaw(it)
        }
    }
}
