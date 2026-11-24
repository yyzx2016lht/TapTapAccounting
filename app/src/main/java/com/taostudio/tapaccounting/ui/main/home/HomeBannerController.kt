package com.taostudio.tapaccounting.ui.main.home

import android.app.Dialog
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.widget.GridLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.view.ContextThemeWrapper
import androidx.core.widget.ImageViewCompat
import androidx.fragment.app.Fragment
import com.bumptech.glide.Glide
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.taostudio.tapaccounting.BookAccountManager
import com.taostudio.tapaccounting.R
import com.taostudio.tapaccounting.ui.common.UiMotion.applyFormRowPressFeedback
import com.taostudio.tapaccounting.ui.dialog.OverlayDialogs
import java.io.File

internal class HomeBannerController(
    private val fragment: Fragment,
    private val headerBannerLayout: View,
    private val ivHeaderBanner: ImageView,
    private val vBannerTopScrim: View,
    private val vBannerGradient: View,
    private val tvMonthSelector: TextView,
    private val tvMonthExpense: TextView,
    private val tvMonthExpenseLabel: TextView,
    private val tvMonthIncomeLabel: TextView,
    private val tvMonthIncome: TextView,
    private val tvMonthBalanceLabel: TextView,
    private val tvMonthBalance: TextView,
    private val tvMonthThirdLabel: TextView?,
    private val tvMonthThirdValue: TextView?,
    private val tvBudgetPercentBadge: TextView?,
    private val progressBudgetBar: LinearProgressIndicator,
    private val ivBookSwitcher: ImageView,
    private val vBookColorDot: View?,
    private val tvCurrentBookName: TextView?,
    private val btnBannerAppearance: View?,
    private val ivBannerAppearanceIcon: ImageView?,
    private val ivCalendarView: ImageView,
    private val ivSearchBill: ImageView,
    private val getSelectedBookName: () -> String,
    private val requestPickBannerImage: () -> Unit,
    private val dismissKeyboardForDialog: () -> Unit,
    private val configureDialogWindow: (Dialog, Int, Float) -> Unit,
) {
    fun setupBannerLongPress() {
        headerBannerLayout.setOnLongClickListener {
            openAppearanceMenu()
            true
        }
        btnBannerAppearance?.applyFormRowPressFeedback()
        btnBannerAppearance?.setOnClickListener {
            openAppearanceMenu()
        }
    }

    fun openAppearanceMenu() {
        if (!fragment.isAdded) return
        dismissKeyboardForDialog()
        val selectedBookName = getSelectedBookName()
        val hasBanner = BookAccountManager.getBookBannerPath(fragment.requireContext(), selectedBookName) != null
        val themeCtx = ContextThemeWrapper(fragment.requireContext(), R.style.Theme_TapAccounting)
        val panel = LayoutInflater.from(fragment.requireContext())
            .inflate(R.layout.dialog_delete_followup_picker, null, false)
        val dialog = AlertDialog.Builder(themeCtx)
            .setView(panel)
            .create()
        panel.findViewById<TextView>(R.id.tv_followup_picker_title).text = "「$selectedBookName」外观设置"
        val optionsContainer = panel.findViewById<LinearLayout>(R.id.layout_followup_picker_options)

        fun addOption(label: String, onClick: () -> Unit) {
            val item = LayoutInflater.from(fragment.requireContext())
                .inflate(R.layout.item_delete_followup_picker_option, optionsContainer, false)
            item.findViewById<TextView>(R.id.tv_followup_picker_option).text = label
            item.setOnClickListener {
                dialog.dismiss()
                onClick()
            }
            optionsContainer.addView(item)
        }

        addOption(if (hasBanner) "更换封面图" else "设置封面图") { requestPickBannerImage() }
        if (hasBanner) {
            addOption("移除封面图") { removeBanner() }
        }
        addOption("修改主题颜色") { showColorPickerDialog() }

        panel.findViewById<TextView>(R.id.btn_followup_picker_cancel).text = "取消"
        panel.findViewById<TextView>(R.id.btn_followup_picker_cancel).setOnClickListener { dialog.dismiss() }
        OverlayDialogs.showPageCenterDialog(
            dialog = dialog,
            ctx = fragment.requireContext(),
            widthRatio = 0.86f,
            cancelOnTouchOutside = true,
            useSolidPanelBackground = false
        )
    }

    fun updateHeaderBanner() {
        if (!fragment.isAdded) return
        val ctx = fragment.requireContext()
        val selectedBookName = getSelectedBookName()
        val bannerPath = BookAccountManager.getBookBannerPath(ctx, selectedBookName)
        val bookColor = BookAccountManager.getBookColor(ctx, selectedBookName)

        // 顶栏账本药丸：同步色点与当前账本名
        tvCurrentBookName?.text = selectedBookName
        vBookColorDot?.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(bookColor)
        }

        // 主卡片底色：优雅微渐变（保持 15 色辨识度且更具质感）
        headerBannerLayout.background = buildDashboardGradient(bookColor)

        if (!bannerPath.isNullOrEmpty()) {
            val file = File(bannerPath)
            if (file.exists()) {
                ivHeaderBanner.visibility = View.VISIBLE
                vBannerTopScrim.visibility = View.VISIBLE
                vBannerTopScrim.alpha = 0.72f
                vBannerGradient.visibility = View.VISIBLE
                vBannerGradient.alpha = 0.84f
                applyBannerTextColor(useLightText = true)
                applyBannerTextContrastEnhancement(enabled = true)
                Glide.with(fragment)
                    .load(file)
                    .centerCrop()
                    .diskCacheStrategy(com.bumptech.glide.load.engine.DiskCacheStrategy.DATA)
                    .signature(com.bumptech.glide.signature.ObjectKey(file.lastModified()))
                    .placeholder(ivHeaderBanner.drawable)
                    .error(ivHeaderBanner.drawable)
                    .into(ivHeaderBanner)
                return
            }
        }
        ivHeaderBanner.visibility = View.GONE
        vBannerTopScrim.visibility = View.GONE
        vBannerGradient.visibility = View.GONE
        Glide.with(fragment).clear(ivHeaderBanner)

        val r = Color.red(bookColor)
        val g = Color.green(bookColor)
        val b = Color.blue(bookColor)
        val luminance = 0.299 * r + 0.587 * g + 0.114 * b
        applyBannerTextColor(useLightText = luminance < 160)
        applyBannerTextContrastEnhancement(enabled = false)
    }

    private fun buildDashboardGradient(baseColor: Int): GradientDrawable {
        // 深色模式自动压暗：保留 15 色与封面图辨识度，只把主色与炭黑做 38% 混合，
        // 避免任何账本色在夜间变成刺眼荧光块。
        val isNight = isNightMode()
        val effectiveBase = if (isNight) {
            androidx.core.graphics.ColorUtils.blendARGB(baseColor, 0xFF1A1A18.toInt(), 0.38f)
        } else {
            baseColor
        }
        val hsv = FloatArray(3)
        Color.colorToHSV(effectiveBase, hsv)
        val endHsv = floatArrayOf(
            hsv[0],
            (hsv[1] * 1.06f).coerceIn(0f, 1f),
            (hsv[2] * 0.78f).coerceIn(0.08f, 1f)
        )
        val endColor = Color.HSVToColor(endHsv)
        return GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(effectiveBase, endColor)).apply {
            if (isNight) {
                val strokePx = fragment.resources.displayMetrics.density.coerceAtLeast(1f).toInt()
                setStroke(strokePx, 0x24FFFFFF)
            }
        }
    }

    private fun isNightMode(): Boolean {
        val mode = fragment.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        return mode == Configuration.UI_MODE_NIGHT_YES
    }

    private fun showColorPickerDialog() {
        dismissKeyboardForDialog()
        val ctx = fragment.requireContext()
        val selectedBookName = getSelectedBookName()
        val currentColor = BookAccountManager.getBookColor(ctx, selectedBookName)
        val density = fragment.resources.displayMetrics.density

        fun px(value: Int): Int = (value * density).toInt()

        // 与 BookAccountManager.BOOK_COLOR_PALETTE 15 色 100% 同步
        val colorOptions = listOf(
            "曜石黑" to BookAccountManager.BOOK_COLOR_PALETTE[0],
            "鼠尾草" to BookAccountManager.BOOK_COLOR_PALETTE[1],
            "钴蓝色" to BookAccountManager.BOOK_COLOR_PALETTE[2],
            "赤陶红" to BookAccountManager.BOOK_COLOR_PALETTE[3],
            "松针绿" to BookAccountManager.BOOK_COLOR_PALETTE[4],
            "暖赭橙" to BookAccountManager.BOOK_COLOR_PALETTE[5],
            "暮光紫" to BookAccountManager.BOOK_COLOR_PALETTE[6],
            "普鲁士" to BookAccountManager.BOOK_COLOR_PALETTE[7],
            "湖水青" to BookAccountManager.BOOK_COLOR_PALETTE[8],
            "勃艮第" to BookAccountManager.BOOK_COLOR_PALETTE[9],
            "烟熏粉" to BookAccountManager.BOOK_COLOR_PALETTE[10],
            "深紫罗" to BookAccountManager.BOOK_COLOR_PALETTE[11],
            "焦糖棕" to BookAccountManager.BOOK_COLOR_PALETTE[12],
            "苔藓绿" to BookAccountManager.BOOK_COLOR_PALETTE[13],
            "暖石板" to BookAccountManager.BOOK_COLOR_PALETTE[14],
        )

        val themeCtx = ContextThemeWrapper(ctx, R.style.Theme_TapAccounting)
        val panel = LayoutInflater.from(ctx).inflate(R.layout.dialog_delete_followup_picker, null, false)
        val dialog = AlertDialog.Builder(themeCtx)
            .setView(panel)
            .create()
        panel.findViewById<TextView>(R.id.tv_followup_picker_title).text = "选择主题颜色"
        val optionsContainer = panel.findViewById<LinearLayout>(R.id.layout_followup_picker_options)

        // 3×5 色块网格（每行 5 个，共 3 行）
        val grid = GridLayout(ctx).apply {
            columnCount = 5
            rowCount = 3
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = px(8) }
        }

        colorOptions.forEach { (name, color) ->
            val selected = color == currentColor
            val cell = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(px(4), px(8), px(4), px(8))
                layoutParams = GridLayout.LayoutParams().apply {
                    width = 0
                    columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                }
                isClickable = true
                isFocusable = true
            }

            val swatchFrame = android.widget.FrameLayout(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(px(40), px(40))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(color)
                    if (selected) {
                        // H-08: 当前主题色加清晰外环，任意深浅底色都能一眼定位。
                        setStroke(px(3), ctx.getColor(R.color.text_primary))
                    } else {
                        setStroke(px(1), 0x22000000)
                    }
                }
            }

            if (selected) {
                val luminance = 0.299 * Color.red(color) + 0.587 * Color.green(color) + 0.114 * Color.blue(color)
                val checkTint = if (luminance > 150f) 0xFF18181B.toInt() else Color.WHITE
                val checkIcon = ImageView(ctx).apply {
                    setImageResource(R.drawable.ic_check)
                    imageTintList = android.content.res.ColorStateList.valueOf(checkTint)
                    layoutParams = android.widget.FrameLayout.LayoutParams(px(18), px(18), Gravity.CENTER)
                }
                swatchFrame.addView(checkIcon)
            }

            val label = TextView(ctx).apply {
                text = name
                textSize = 11f
                maxLines = 1
                gravity = Gravity.CENTER
                setTextColor(
                    if (selected) ctx.getColor(R.color.text_primary)
                    else ctx.getColor(R.color.text_secondary)
                )
                if (selected) setTypeface(null, android.graphics.Typeface.BOLD)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = px(5) }
            }

            cell.addView(swatchFrame)
            cell.addView(label)
            cell.setOnClickListener {
                BookAccountManager.setBookColor(ctx, getSelectedBookName(), color)
                updateHeaderBanner()
                dialog.dismiss()
            }
            grid.addView(cell)
        }
        optionsContainer.addView(grid)

        panel.findViewById<TextView>(R.id.btn_followup_picker_cancel).text = "取消"
        panel.findViewById<TextView>(R.id.btn_followup_picker_cancel).setOnClickListener { dialog.dismiss() }
        OverlayDialogs.showPageCenterDialog(
            dialog = dialog,
            ctx = ctx,
            widthRatio = 0.88f,
            cancelOnTouchOutside = true,
            useSolidPanelBackground = false
        )
    }

    private fun removeBanner() {
        BookAccountManager.setBookBannerPath(fragment.requireContext(), getSelectedBookName(), null)
        updateHeaderBanner()
        Toast.makeText(fragment.requireContext(), "已移除封面图", Toast.LENGTH_SHORT).show()
    }

    private fun applyBannerTextContrastEnhancement(enabled: Boolean) {
        val shadowColor = 0x66000000.toInt()
        if (enabled) {
            tvMonthExpense.setShadowLayer(1f, 0f, 1f, shadowColor)
            tvMonthExpenseLabel.setShadowLayer(1.25f, 0f, 1f, shadowColor)
            tvMonthIncomeLabel.setShadowLayer(1f, 0f, 1f, shadowColor)
            tvMonthIncome.setShadowLayer(1.25f, 0f, 1f, shadowColor)
            tvMonthBalanceLabel.setShadowLayer(1f, 0f, 1f, shadowColor)
            tvMonthBalance.setShadowLayer(1.25f, 0f, 1f, shadowColor)
            tvMonthThirdLabel?.setShadowLayer(1f, 0f, 1f, shadowColor)
            tvMonthThirdValue?.setShadowLayer(1.25f, 0f, 1f, shadowColor)
        } else {
            tvMonthExpense.setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)
            tvMonthExpenseLabel.setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)
            tvMonthIncomeLabel.setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)
            tvMonthIncome.setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)
            tvMonthBalanceLabel.setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)
            tvMonthBalance.setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)
            tvMonthThirdLabel?.setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)
            tvMonthThirdValue?.setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)
        }
    }

    fun applyBannerTextColor(useLightText: Boolean) {
        val primary = if (useLightText) Color.WHITE else Color.parseColor("#18181B")
        val secondary = if (useLightText) 0xD9FFFFFF.toInt() else 0xB818181B.toInt()
        val valueAccent = if (useLightText) 0xF6FFFFFF.toInt() else Color.parseColor("#18181B")

        tvMonthExpense.setTextColor(primary)
        tvMonthExpenseLabel.setTextColor(secondary)
        tvMonthIncomeLabel.setTextColor(secondary)
        tvMonthIncome.setTextColor(valueAccent)
        tvMonthBalanceLabel.setTextColor(secondary)
        tvMonthBalance.setTextColor(valueAccent)
        tvMonthThirdLabel?.setTextColor(secondary)
        tvMonthThirdValue?.setTextColor(valueAccent)
        tvBudgetPercentBadge?.setTextColor(primary)

        progressBudgetBar.trackColor = if (useLightText) 0x33FFFFFF else 0x22000000
        progressBudgetBar.setIndicatorColor(valueAccent)
        ivBannerAppearanceIcon?.let {
            ImageViewCompat.setImageTintList(it, android.content.res.ColorStateList.valueOf(primary))
        }
    }
}
