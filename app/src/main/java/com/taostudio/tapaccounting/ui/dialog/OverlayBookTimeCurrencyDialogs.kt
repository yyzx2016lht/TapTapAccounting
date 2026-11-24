package com.taostudio.tapaccounting.ui.dialog

import android.content.Context
import android.content.Intent
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager.BadTokenException
import android.widget.EditText
import android.widget.ImageView
import android.widget.NumberPicker
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.view.ContextThemeWrapper
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.taostudio.tapaccounting.BookAccountManager
import com.taostudio.tapaccounting.R
import java.util.Calendar
import java.util.Locale

/**
 * 账本 / 时间 / 汇率相关 Overlay 对话框实现。
 * 由 [OverlayDialogs] 对外暴露同名 facade，本对象只做实现。
 */
internal object OverlayBookTimeCurrencyDialogs {

    fun showBookPickerDialog(
        ctx: Context,
        books: List<String>,
        currentBook: String,
        onCancel: (() -> Unit)? = null,
        onConfirm: (String) -> Unit
    ) {
        val themeContext = ContextThemeWrapper(ctx, R.style.Theme_TapAccounting)
        val view = LayoutInflater.from(themeContext).inflate(R.layout.dialog_book_picker, null)
        val dialog = AlertDialog.Builder(themeContext).setView(view).create()
        dialog.setOnCancelListener { onCancel?.invoke() }
        val rv = view.findViewById<RecyclerView>(R.id.rv_books)
        val sourceBooks = books
            .map { BookAccountManager.normalizeBookName(it) }
            .filter { it.isNotBlank() }
            .distinct()
        val includeAllBook = sourceBooks.contains(BookAccountManager.ALL_BOOK)
        val defaultBook = BookAccountManager.getDefaultBook(ctx, sourceBooks)
        val currentSelection = BookAccountManager.normalizeBookName(currentBook)
        var collapsedGroupExpanded = false
        fun displayBooks(): List<String> = BookAccountManager.getDisplayBookAccounts(
            context = ctx,
            books = sourceBooks,
            includeAllBook = includeAllBook,
            collapsedGroupExpanded = collapsedGroupExpanded,
            defaultBookName = defaultBook
        )
        var visibleBooks = displayBooks()
        var selectedIndex = visibleBooks.indexOfFirst { it == currentSelection }

        // 账本很多时限制列表高度，避免弹窗过长；列表内部保持可滚动
        val density = ctx.resources.displayMetrics.density
        val itemHeightPx = (52f * density).toInt()
        val maxListHeightPx = (ctx.resources.displayMetrics.heightPixels * 0.46f).toInt()
        val estimatedListHeight = sourceBooks.size * itemHeightPx
        rv.layoutParams = rv.layoutParams.apply {
            height = if (estimatedListHeight > maxListHeightPx) {
                maxListHeightPx
            } else {
                ViewGroup.LayoutParams.WRAP_CONTENT
            }
        }
        rv.isNestedScrollingEnabled = true
        rv.overScrollMode = View.OVER_SCROLL_NEVER

        val adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
                val itemView = LayoutInflater.from(themeContext).inflate(R.layout.item_book_picker, parent, false)
                return object : RecyclerView.ViewHolder(itemView) {}
            }

            override fun getItemCount(): Int = visibleBooks.size

            override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
                val book = visibleBooks[position]
                val itemView = holder.itemView
                val tvName = itemView.findViewById<TextView>(R.id.tv_book_name)
                val ivCheck = itemView.findViewById<ImageView>(R.id.iv_book_selected)
                val ivIcon = itemView.findViewById<ImageView>(R.id.iv_book_icon)
                val isSelected = book == currentSelection
                tvName.text = book
                tvName.setTextColor(if (isSelected) ContextCompat.getColor(ctx, R.color.brand_primary) else ContextCompat.getColor(ctx, R.color.text_primary))
                ivCheck.visibility = if (isSelected) View.VISIBLE else View.GONE
                ivIcon.alpha = if (isSelected) 1f else 0.75f
                itemView.background = ContextCompat.getDrawable(
                    themeContext,
                    if (isSelected) R.drawable.bg_book_item_selected else R.drawable.bg_book_item_normal
                )
                itemView.setOnClickListener {
                    if (book == BookAccountManager.COLLAPSED_BOOK_GROUP) {
                        collapsedGroupExpanded = !collapsedGroupExpanded
                        visibleBooks = displayBooks()
                        selectedIndex = visibleBooks.indexOfFirst { it == currentSelection }
                        notifyDataSetChanged()
                        return@setOnClickListener
                    }
                    onConfirm(book)
                    dialog.dismiss()
                }
            }
        }
        rv.layoutManager = LinearLayoutManager(themeContext)
        rv.adapter = adapter
        OverlayDialogs.applyBottomPickerEnterAnimation(dialog, view, rv) {
            if (selectedIndex >= 0) {
                rv.post {
                    // Keep picker in IDLE state on first frame to avoid
                    // occasional first-tap loss caused by settling scroll.
                    rv.stopScroll()
                    rv.scrollToPosition(selectedIndex)
                }
            }
        }
         OverlayDialogs.showStyledDialog(
            dialog = dialog,
            ctx = ctx,
            widthRatio = 0.9f,
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
            y = (56 * ctx.resources.displayMetrics.density).toInt(),
            clearDecorPadding = true
        )
    }

    fun showCustomTimePicker(
        ctx: Context,
        initialTimeMillis: Long? = null,
        onConfirm: (String) -> Unit
    ) {
        val themeContext = ContextThemeWrapper(ctx, R.style.Theme_TapAccounting)
        val view = LayoutInflater.from(themeContext).inflate(R.layout.layout_custom_time_picker, null)
        val dialog = AlertDialog.Builder(themeContext).setView(view).create()
        val cal = Calendar.getInstance().apply {
            initialTimeMillis?.let { timeInMillis = it }
        }
        val currentYear = Calendar.getInstance().get(Calendar.YEAR)
        val initialYear = cal.get(Calendar.YEAR)
        // 不再使用业务硬编码年份，改为宽范围动态窗口，覆盖历史补录和未来计划场景
        val minYearBound = minOf(1900, initialYear - 50, currentYear - 50)
        val maxYearBound = maxOf(2200, initialYear + 50, currentYear + 50)
        val npYear = view.findViewById<NumberPicker>(R.id.np_year).apply {
            minValue = minYearBound
            maxValue = maxYearBound
            value = cal.get(Calendar.YEAR)
            wrapSelectorWheel = false
        }
        val npMonth = view.findViewById<NumberPicker>(R.id.np_month).apply {
            minValue = 1
            maxValue = 12
            value = cal.get(Calendar.MONTH) + 1
            wrapSelectorWheel = true
            setFormatter { String.format(Locale.getDefault(), "%02d", it) }
        }
        val npDay = view.findViewById<NumberPicker>(R.id.np_day).apply {
            minValue = 1
            maxValue = 31
            value = cal.get(Calendar.DAY_OF_MONTH)
            wrapSelectorWheel = true
            setFormatter { String.format(Locale.getDefault(), "%02d", it) }
        }
        val npHour = view.findViewById<NumberPicker>(R.id.np_hour).apply {
            minValue = 0
            maxValue = 23
            value = cal.get(Calendar.HOUR_OF_DAY)
            wrapSelectorWheel = true
            setFormatter { String.format(Locale.getDefault(), "%02d", it) }
        }
        val npMin = view.findViewById<NumberPicker>(R.id.np_minute).apply {
            minValue = 0
            maxValue = 59
            value = cal.get(Calendar.MINUTE)
            wrapSelectorWheel = true
            setFormatter { String.format(Locale.getDefault(), "%02d", it) }
        }

        var suppressLinkedUpdate = false

        fun applyDateToPickers(calendar: Calendar) {
            suppressLinkedUpdate = true
            npYear.value = calendar.get(Calendar.YEAR)
            npMonth.value = calendar.get(Calendar.MONTH) + 1
            val newMaxDay = customTimePickerMaxDayOf(npYear.value, npMonth.value)
            npDay.maxValue = newMaxDay
            npDay.value = calendar.get(Calendar.DAY_OF_MONTH).coerceAtMost(newMaxDay)
            suppressLinkedUpdate = false
        }

        fun buildDateWithValues(
            year: Int = npYear.value,
            month: Int = npMonth.value,
            day: Int = npDay.value,
            hour: Int = npHour.value,
            minute: Int = npMin.value
        ): Calendar {
            return buildCustomTimePickerCalendar(year, month, day, hour, minute)
        }

        npDay.maxValue = customTimePickerMaxDayOf(npYear.value, npMonth.value)

        npYear.setOnValueChangedListener { _, _, newVal ->
            if (suppressLinkedUpdate) return@setOnValueChangedListener
            val newMaxDay = customTimePickerMaxDayOf(newVal, npMonth.value)
            suppressLinkedUpdate = true
            npDay.maxValue = newMaxDay
            if (npDay.value > newMaxDay) npDay.value = newMaxDay
            suppressLinkedUpdate = false
        }

        npMonth.setOnValueChangedListener { _, oldVal, newVal ->
            if (suppressLinkedUpdate) return@setOnValueChangedListener
            val current = buildDateWithValues(month = oldVal)
            when {
                oldVal == 12 && newVal == 1 -> current.add(Calendar.YEAR, 1)
                oldVal == 1 && newVal == 12 -> current.add(Calendar.YEAR, -1)
                else -> current.set(Calendar.MONTH, newVal - 1)
            }
            applyDateToPickers(current)
        }

        npDay.setOnValueChangedListener { _, oldVal, newVal ->
            if (suppressLinkedUpdate) return@setOnValueChangedListener
            val currentMaxDay = customTimePickerMaxDayOf(npYear.value, npMonth.value)
            val current = buildDateWithValues(day = oldVal)
            when {
                oldVal == currentMaxDay && newVal == 1 -> current.add(Calendar.DAY_OF_MONTH, 1)
                oldVal == 1 && newVal >= 28 -> current.add(Calendar.DAY_OF_MONTH, -1)
                else -> current.set(Calendar.DAY_OF_MONTH, newVal)
            }
            applyDateToPickers(current)
        }

        npHour.setOnValueChangedListener { _, oldVal, newVal ->
            if (suppressLinkedUpdate) return@setOnValueChangedListener
            when {
                oldVal == 23 && newVal == 0 -> {
                    val current = buildDateWithValues(hour = oldVal)
                    current.add(Calendar.HOUR_OF_DAY, 1)
                    applyDateToPickers(current)
                    suppressLinkedUpdate = true
                    npHour.value = current.get(Calendar.HOUR_OF_DAY)
                    suppressLinkedUpdate = false
                }
                oldVal == 0 && newVal == 23 -> {
                    val current = buildDateWithValues(hour = oldVal)
                    current.add(Calendar.HOUR_OF_DAY, -1)
                    applyDateToPickers(current)
                    suppressLinkedUpdate = true
                    npHour.value = current.get(Calendar.HOUR_OF_DAY)
                    suppressLinkedUpdate = false
                }
            }
        }

        npMin.setOnValueChangedListener { _, oldVal, newVal ->
            if (suppressLinkedUpdate) return@setOnValueChangedListener
            when {
                oldVal == 59 && newVal == 0 -> {
                    val current = buildDateWithValues(minute = oldVal)
                    current.add(Calendar.MINUTE, 1)
                    applyDateToPickers(current)
                    suppressLinkedUpdate = true
                    npHour.value = current.get(Calendar.HOUR_OF_DAY)
                    npMin.value = current.get(Calendar.MINUTE)
                    suppressLinkedUpdate = false
                }
                oldVal == 0 && newVal == 59 -> {
                    val current = buildDateWithValues(minute = oldVal)
                    current.add(Calendar.MINUTE, -1)
                    applyDateToPickers(current)
                    suppressLinkedUpdate = true
                    npHour.value = current.get(Calendar.HOUR_OF_DAY)
                    npMin.value = current.get(Calendar.MINUTE)
                    suppressLinkedUpdate = false
                }
            }
        }

        view.findViewById<View>(R.id.btn_confirm_time).setOnClickListener {
            onConfirm(String.format(Locale.getDefault(), "%d-%02d-%02d %02d:%02d:00", npYear.value, npMonth.value, npDay.value, npHour.value, npMin.value))
            dialog.dismiss()
        }
        view.findViewById<View>(R.id.btn_cancel_time)?.setOnClickListener { dialog.dismiss() }

        val panelGroup = view as? ViewGroup
        OverlayDialogs.applyBottomPickerEnterAnimation(
            dialog = dialog,
            panelView = view,
            panelGroup?.getChildAt(1),
            panelGroup?.getChildAt(3)
        )
        OverlayDialogs.showStyledDialog(
            dialog = dialog,
            ctx = ctx,
            widthRatio = 0.9f,
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
            y = (56 * ctx.resources.displayMetrics.density).toInt(),
            clearDecorPadding = true
        )
    }

    fun showShizukuPrompt(ctx: Context) {
        val themeContext = ContextThemeWrapper(ctx, R.style.Theme_TapAccounting)
        val dialog = AlertDialog.Builder(themeContext).setTitle(ctx.getString(R.string.shizuku_auth_required)).setMessage(ctx.getString(R.string.shizuku_auth_message)) .setPositiveButton(ctx.getString(R.string.go_authorize)) { d, _ ->
            d.dismiss()
            try { ctx.startActivity(ctx.packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (e: Exception) { Toast.makeText(ctx, ctx.getString(R.string.cannot_launch_shizuku), Toast.LENGTH_SHORT).show() }
        }.setNegativeButton(ctx.getString(R.string.cancel), null).create()
        OverlayDialogs.showStyledDialog(dialog = dialog, ctx = ctx, widthRatio = 0.84f)
    }

    fun showExchangeRateDialog(
        ctx: Context,
        sourceAmount: Double,
        sourceCurrency: String,
        targetCurrency: String,
        initialRate: Double?,
        onConfirm: (Double, Double, Double) -> Unit,
        onDismissed: (() -> Unit)? = null,
        isTransfer: Boolean = true
    ) {
        fun createDialog(baseCtx: Context): AlertDialog {
            val themeContext = ContextThemeWrapper(baseCtx, R.style.Theme_TapAccounting)
            val view = LayoutInflater.from(themeContext).inflate(R.layout.dialog_exchange_rate, null)
            val dialog = AlertDialog.Builder(themeContext).setView(view).setCancelable(false).create()

            val tvSourceAmountLabel = view.findViewById<TextView>(R.id.tv_source_amount_label)
            val tvTargetAmountLabel = view.findViewById<TextView>(R.id.tv_target_amount_label)
            val tvTargetCurrencyHint = view.findViewById<TextView>(R.id.tv_target_currency_hint)
            if (!isTransfer) {
                tvSourceAmountLabel?.text = ctx.getString(R.string.original_currency_amount)
                tvTargetAmountLabel?.text = ctx.getString(R.string.converted_entry_amount)
                tvTargetCurrencyHint?.text = ctx.getString(R.string.converted_to_account_currency)
            }

            val etSource = view.findViewById<EditText>(R.id.et_source_amount)
            val tvSourceCurrency = view.findViewById<TextView>(R.id.tv_source_currency)
            val etRate = view.findViewById<EditText>(R.id.et_exchange_rate)
            val btnRefresh = view.findViewById<View>(R.id.btn_refresh_rate)
            val etTarget = view.findViewById<EditText>(R.id.et_target_amount)
            val tvTargetCurrency = view.findViewById<TextView>(R.id.tv_target_currency)
            val tvFormula = view.findViewById<TextView>(R.id.tv_formula)
            val btnCancel = view.findViewById<View>(R.id.btn_cancel)
            val btnConfirm = view.findViewById<View>(R.id.btn_confirm)

            tvSourceCurrency.text = "(${sourceCurrency})"
            tvTargetCurrency.text = "(${targetCurrency})"
            etSource.setText(String.format("%.2f", sourceAmount))

            var currentRate = initialRate ?: 1.0
            if (initialRate == null) {
                val rateSource = com.taostudio.tapaccounting.logic.CurrencyManager.getRate(sourceCurrency) ?: 1.0
                val rateTarget = com.taostudio.tapaccounting.logic.CurrencyManager.getRate(targetCurrency) ?: 1.0
                if (rateSource != 0.0) currentRate = rateTarget / rateSource
            }
            etRate.setText(String.format(Locale.US, "%.4f", currentRate))
            etTarget.setText(String.format("%.2f", sourceAmount * currentRate))

            fun updateFormula() {
                val sVal = etSource.text.toString().toDoubleOrNull() ?: 0.0
                val rVal = etRate.text.toString().toDoubleOrNull() ?: 0.0
                val tVal = etTarget.text.toString().toDoubleOrNull() ?: 0.0
                tvFormula.text = ctx.getString(R.string.currency_conversion, "${String.format("%.2f", sVal)} $sourceCurrency × ${String.format(Locale.US, "%.4f", rVal)} = ${String.format("%.2f", tVal)} $targetCurrency")
            }
            updateFormula()

            val textWatcher = object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: android.text.Editable?) {
                    if (etSource.hasFocus() || etRate.hasFocus()) {
                        val sVal = etSource.text.toString().toDoubleOrNull() ?: 0.0
                        val rVal = etRate.text.toString().toDoubleOrNull() ?: 1.0
                        if (!etTarget.hasFocus()) {
                            etTarget.setText(String.format("%.2f", sVal * rVal))
                        }
                        updateFormula()
                    }
                }
            }
            val targetWatcher = object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: android.text.Editable?) {
                    if (etTarget.hasFocus()) {
                        val sVal = etSource.text.toString().toDoubleOrNull() ?: 0.0
                        val tVal = etTarget.text.toString().toDoubleOrNull() ?: 0.0
                        if (sVal != 0.0 && !etRate.hasFocus()) {
                            etRate.setText(String.format(Locale.US, "%.4f", tVal / sVal))
                        }
                        updateFormula()
                    }
                }
            }
            etSource.addTextChangedListener(textWatcher)
            etRate.addTextChangedListener(textWatcher)
            etTarget.addTextChangedListener(targetWatcher)

            btnRefresh.setOnClickListener {
                val rateSource = com.taostudio.tapaccounting.logic.CurrencyManager.getRate(sourceCurrency) ?: 1.0
                val rateTarget = com.taostudio.tapaccounting.logic.CurrencyManager.getRate(targetCurrency) ?: 1.0
                if (rateSource != 0.0) {
                    val newRate = rateTarget / rateSource
                    etRate.setText(String.format(Locale.US, "%.4f", newRate))
                    val sVal = etSource.text.toString().toDoubleOrNull() ?: 0.0
                    etTarget.setText(String.format("%.2f", sVal * newRate))
                    updateFormula()
                }
            }

            btnCancel.setOnClickListener { dialog.dismiss() }
            btnConfirm.setOnClickListener {
                val sVal = etSource.text.toString().toDoubleOrNull() ?: 0.0
                val tVal = etTarget.text.toString().toDoubleOrNull() ?: 0.0
                val rVal = etRate.text.toString().toDoubleOrNull() ?: 1.0
                onConfirm(sVal, tVal, rVal)
                dialog.dismiss()
            }
            // P0-5：确认/取消都会 dismiss；调用方用于释放 isSaving 等锁
            dialog.setOnDismissListener { onDismissed?.invoke() }
            return dialog
        }

        val preferredCtx = OverlayDialogs.unwrapContext(ctx)
        val useOverlayWindow = OverlayDialogs.shouldUseOverlayWindow(preferredCtx)
        try {
            val dialog = createDialog(preferredCtx)
            if (useOverlayWindow) {
                OverlayDialogs.showOverlayBottomDialog(
                    dialog = dialog,
                    ctx = preferredCtx,
                    widthRatio = 0.9f,
                    y = (56 * ctx.resources.displayMetrics.density).toInt(),
                    cancelOnTouchOutside = true,
                    useSolidPanelBackground = true
                )
            } else {
                OverlayDialogs.showPageBottomDialog(
                    dialog = dialog,
                    ctx = preferredCtx,
                    widthRatio = 0.9f,
                    y = (56 * ctx.resources.displayMetrics.density).toInt(),
                    cancelOnTouchOutside = true,
                    useSolidPanelBackground = true
                )
            }
        } catch (e: BadTokenException) {
            try {
                val appCtx = preferredCtx.applicationContext
                val recoveryDialog = createDialog(appCtx)
                OverlayDialogs.showOverlayBottomDialog(
                    dialog = recoveryDialog,
                    ctx = appCtx,
                    widthRatio = 0.9f,
                    y = (56 * ctx.resources.displayMetrics.density).toInt(),
                    cancelOnTouchOutside = true,
                    useSolidPanelBackground = true
                )
            } catch (ex: Exception) {
                android.util.Log.e("OverlayDialogs", "Failed to show exchange rate dialog even after recovery attempt", ex)
                onConfirm(sourceAmount, sourceAmount, 1.0)
            }
        } catch (e: Exception) {
            android.util.Log.e("OverlayDialogs", "Failed to initialize exchange rate dialog", e)
            onConfirm(sourceAmount, sourceAmount, 1.0)
        }
    }
}

/**
 * 指定年月的最大天数（纯函数，便于单测）。
 *
 * 先把日期钉在 1 号再取 `getActualMaximum`，避免 `Calendar` 从当前日期（如 31 号）
 * 向后滚动到次月导致 2 月被算成 31 天。
 */
internal fun customTimePickerMaxDayOf(year: Int, month: Int): Int {
    val temp = Calendar.getInstance()
    temp.set(Calendar.YEAR, year)
    temp.set(Calendar.MONTH, month - 1)
    temp.set(Calendar.DAY_OF_MONTH, 1)
    return temp.getActualMaximum(Calendar.DAY_OF_MONTH)
}

/** 时间选择器的日期构造（纯函数，便于单测）：日期超出当月最大天数时收敛到月末。 */
internal fun buildCustomTimePickerCalendar(
    year: Int,
    month: Int,
    day: Int,
    hour: Int,
    minute: Int
): Calendar {
    return Calendar.getInstance().apply {
        set(Calendar.YEAR, year)
        set(Calendar.MONTH, month - 1)
        set(Calendar.DAY_OF_MONTH, day.coerceAtMost(customTimePickerMaxDayOf(year, month)))
        set(Calendar.HOUR_OF_DAY, hour)
        set(Calendar.MINUTE, minute)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }
}
