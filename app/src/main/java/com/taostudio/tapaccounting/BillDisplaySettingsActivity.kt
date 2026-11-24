package com.taostudio.tapaccounting

import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.CompoundButton
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.bumptech.glide.Glide
import com.bumptech.glide.load.engine.DiskCacheStrategy
import com.taostudio.tapaccounting.data.local.entity.Bill
import com.taostudio.tapaccounting.logic.BillDisplayFormatter
import com.taostudio.tapaccounting.logic.CategoryIconPalette
import com.taostudio.tapaccounting.ui.common.EdgeToEdgeInsets
import com.taostudio.tapaccounting.ui.widget.SecondaryPageHeaderView

class BillDisplaySettingsActivity : AppCompatActivity() {

    private lateinit var switchShowIcon: CompoundButton
    private lateinit var switchShowFullCategory: CompoundButton
    private lateinit var switchRemarkPriority: CompoundButton
    private lateinit var switchIndependentDetail: CompoundButton

    private lateinit var rowColorMode: View
    private lateinit var tvColorModeDesc: TextView
    private lateinit var btnIconColorSemantic: TextView
    private lateinit var btnIconColorCategory: TextView

    private lateinit var iconContainer: View
    private lateinit var iconView: ImageView
    private lateinit var textContainer: View
    private lateinit var titleView: TextView
    private lateinit var subtitleView: TextView

    private lateinit var iconContainer2: View
    private lateinit var iconView2: ImageView
    private lateinit var textContainer2: View
    private lateinit var titleView2: TextView
    private lateinit var subtitleView2: TextView

    private val sampleIconUrl = "http://res3.qianjiapp.com/ic_cate2_wancan.png"
    private val sampleCategory = "三餐-晚餐"
    private val sampleRemark = "陪爸妈一起聚餐"

    private val sampleIconUrl2 = "http://res3.qianjiapp.com/ic_cate2_dache.png"
    private val sampleCategory2 = "交通-打车"
    private val sampleRemark2 = "加班打车回家"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_bill_display_settings)

        findViewById<SecondaryPageHeaderView>(R.id.secondary_header).applyEdgeToEdge(window)
        EdgeToEdgeInsets.applyBottomNavPadding(findViewById(R.id.scroll_bill_display))
        findViewById<View>(R.id.btn_back).setOnClickListener { finish() }

        iconContainer = findViewById(R.id.layout_preview_icon_container)
        iconView = findViewById(R.id.iv_preview_icon)
        textContainer = findViewById(R.id.layout_preview_text_container)
        titleView = findViewById(R.id.tv_preview_title)
        subtitleView = findViewById(R.id.tv_preview_subtitle)

        iconContainer2 = findViewById(R.id.layout_preview_icon_container_2)
        iconView2 = findViewById(R.id.iv_preview_icon_2)
        textContainer2 = findViewById(R.id.layout_preview_text_container_2)
        titleView2 = findViewById(R.id.tv_preview_title_2)
        subtitleView2 = findViewById(R.id.tv_preview_subtitle_2)

        switchShowIcon = findViewById(R.id.switch_bill_show_icon)
        switchShowFullCategory = findViewById(R.id.switch_bill_show_full_category)
        switchRemarkPriority = findViewById(R.id.switch_bill_remark_priority)
        switchIndependentDetail = findViewById(R.id.switch_independent_detail)

        rowColorMode = findViewById(R.id.row_category_icon_color_mode)
        tvColorModeDesc = findViewById(R.id.tv_category_icon_color_mode_desc)
        btnIconColorSemantic = findViewById(R.id.btn_icon_color_semantic)
        btnIconColorCategory = findViewById(R.id.btn_icon_color_category)

        switchShowIcon.isChecked = Prefs.isShowBillCategoryIcon(this)
        switchShowFullCategory.isChecked = Prefs.isShowBillFullCategory(this)
        switchRemarkPriority.isChecked = Prefs.isBillRemarkPriority(this)
        switchIndependentDetail.isChecked = Prefs.isIndependentDetailEnabled(this)

        switchShowIcon.setOnCheckedChangeListener { _, checked ->
            Prefs.setShowBillCategoryIcon(this, checked)
            updateColorModeSegmentUi()
            renderPreview()
        }
        switchShowFullCategory.setOnCheckedChangeListener { _, checked ->
            Prefs.setShowBillFullCategory(this, checked)
            renderPreview()
        }
        switchRemarkPriority.setOnCheckedChangeListener { _, checked ->
            Prefs.setBillRemarkPriority(this, checked)
            renderPreview()
        }
        switchIndependentDetail.setOnCheckedChangeListener { _, checked ->
            Prefs.setIndependentDetailEnabled(this, checked)
        }

        btnIconColorSemantic.setOnClickListener {
            if (Prefs.getCategoryIconColorMode(this) != Prefs.CATEGORY_ICON_COLOR_MODE_SEMANTIC) {
                Prefs.setCategoryIconColorMode(this, Prefs.CATEGORY_ICON_COLOR_MODE_SEMANTIC)
                updateColorModeSegmentUi()
                renderPreview()
            }
        }
        btnIconColorCategory.setOnClickListener {
            if (Prefs.getCategoryIconColorMode(this) != Prefs.CATEGORY_ICON_COLOR_MODE_CATEGORY) {
                Prefs.setCategoryIconColorMode(this, Prefs.CATEGORY_ICON_COLOR_MODE_CATEGORY)
                updateColorModeSegmentUi()
                renderPreview()
            }
        }

        listOf(
            R.id.row_switch_bill_icon to switchShowIcon,
            R.id.row_switch_bill_full_category to switchShowFullCategory,
            R.id.row_switch_bill_remark_priority to switchRemarkPriority,
            R.id.row_switch_independent_detail to switchIndependentDetail
        ).forEach { (rowId, switchView) ->
            findViewById<View>(rowId).setOnClickListener { switchView.performClick() }
        }

        updateColorModeSegmentUi()
        renderPreview()
    }

    override fun onResume() {
        super.onResume()
        EdgeToEdgeInsets.applyDefaultSurfaceStatusBar(window, this)
    }

    private fun updateColorModeSegmentUi() {
        val showIcon = switchShowIcon.isChecked
        val isPastel = Prefs.isCategoryPastelColorMode(this)

        rowColorMode.alpha = if (showIcon) 1f else 0.5f
        btnIconColorSemantic.isEnabled = showIcon
        btnIconColorCategory.isEnabled = showIcon

        tvColorModeDesc.text = if (isPastel) {
            "首页与统计支出图标按餐饮、交通等大类柔和分色，收入保持绿色"
        } else {
            "首页与统计图标统一支出红色、收入绿色（收支语义色）"
        }

        applySegmentStyle(btnIconColorSemantic, selected = !isPastel)
        applySegmentStyle(btnIconColorCategory, selected = isPastel)
    }

    private fun applySegmentStyle(button: TextView, selected: Boolean) {
        button.setBackgroundResource(
            if (selected) R.drawable.bg_stats_segmented_selected else R.drawable.bg_stats_segmented_unselected
        )
        button.setTextColor(
            ContextCompat.getColor(
                this,
                if (selected) R.color.stats_segmented_text_active else R.color.stats_segmented_text_inactive
            )
        )
        button.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
        button.elevation = if (selected) dp(1).toFloat() else 0f
    }

    private fun renderPreview() {
        val showIcon = switchShowIcon.isChecked
        val showFullCategory = switchShowFullCategory.isChecked
        val remarkPriority = switchRemarkPriority.isChecked
        val usePastel = Prefs.isCategoryPastelColorMode(this)

        renderSampleRow(
            category = sampleCategory,
            remark = sampleRemark,
            iconUrl = sampleIconUrl,
            showIcon = showIcon,
            showFullCategory = showFullCategory,
            remarkPriority = remarkPriority,
            usePastel = usePastel,
            container = iconContainer,
            icon = iconView,
            textBox = textContainer,
            title = titleView,
            subtitle = subtitleView
        )
        renderSampleRow(
            category = sampleCategory2,
            remark = sampleRemark2,
            iconUrl = sampleIconUrl2,
            showIcon = showIcon,
            showFullCategory = showFullCategory,
            remarkPriority = remarkPriority,
            usePastel = usePastel,
            container = iconContainer2,
            icon = iconView2,
            textBox = textContainer2,
            title = titleView2,
            subtitle = subtitleView2
        )
    }

    private fun renderSampleRow(
        category: String,
        remark: String,
        iconUrl: String,
        showIcon: Boolean,
        showFullCategory: Boolean,
        remarkPriority: Boolean,
        usePastel: Boolean,
        container: View,
        icon: ImageView,
        textBox: View,
        title: TextView,
        subtitle: TextView
    ) {
        val categoryText = BillDisplayFormatter.formatCategoryByPreference(
            categoryName = category,
            showFullCategory = showFullCategory
        )
        val (primaryText, secondaryText) = BillDisplayFormatter.resolvePrimarySecondaryText(
            categoryText = categoryText,
            remarkText = remark,
            suffixText = "",
            remarkPriority = remarkPriority
        )
        title.text = primaryText
        subtitle.text = secondaryText
        subtitle.visibility = if (secondaryText.isBlank()) View.GONE else View.VISIBLE

        if (showIcon) {
            val colors = CategoryIconPalette.resolveForMode(
                ctx = this,
                categoryName = category,
                billType = Bill.TYPE_EXPENSE,
                useCategoryPastel = usePastel
            )
            CategoryIconPalette.applyBadgeAndIconTint(container, icon, colors)
            Glide.with(this)
                .load(iconUrl)
                .placeholder(R.drawable.ic_profile_category)
                .error(R.drawable.ic_profile_category)
                .diskCacheStrategy(DiskCacheStrategy.ALL)
                .into(icon)
            container.layoutParams = container.layoutParams.apply {
                width = dp(44)
                height = dp(44)
            }
            (textBox.layoutParams as? ViewGroup.MarginLayoutParams)?.let {
                it.marginStart = dp(13)
                textBox.layoutParams = it
            }
            icon.layoutParams = icon.layoutParams.apply {
                width = dp(24)
                height = dp(24)
            }
        } else {
            container.backgroundTintList = null
            container.setBackgroundColor(Color.TRANSPARENT)
            icon.clearColorFilter()
            icon.imageTintList = null
            container.layoutParams = container.layoutParams.apply {
                width = dp(10)
                height = dp(44)
            }
            (textBox.layoutParams as? ViewGroup.MarginLayoutParams)?.let {
                it.marginStart = dp(8)
                textBox.layoutParams = it
            }
            icon.setImageResource(R.drawable.bg_bill_dot_expense)
            icon.layoutParams = icon.layoutParams.apply {
                width = dp(6)
                height = dp(6)
            }
        }
    }

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()
    }
}
