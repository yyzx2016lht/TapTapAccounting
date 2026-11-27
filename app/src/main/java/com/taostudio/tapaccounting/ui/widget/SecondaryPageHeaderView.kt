package com.taostudio.tapaccounting.ui.widget

import android.content.Context
import android.util.AttributeSet
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.view.Window
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ImageView
import android.widget.RelativeLayout
import android.widget.TextView
import androidx.annotation.DrawableRes
import androidx.core.content.res.use
import com.taostudio.tapaccounting.R
import com.taostudio.tapaccounting.ui.common.EdgeToEdgeInsets

class SecondaryPageHeaderView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {

    private val headerBar: RelativeLayout
    private val btnBack: View
    private val titleContainer: LinearLayout
    private val tvTitle: TextView
    private val tvSubtitle: TextView
    private val btnActionSecondary: ImageView
    private val btnAction: ImageView
    private val btnActionText: TextView
    private val layoutHeaderActions: LinearLayout
    private val layoutViewModeSwitch: LinearLayout
    private val btnViewModeMonth: TextView
    private val btnViewModeYear: TextView

    init {
        LayoutInflater.from(context).inflate(R.layout.view_secondary_page_header, this, true)
        headerBar = findViewById(R.id.layout_header_bar)
        btnBack = findViewById(R.id.btn_back)
        titleContainer = findViewById(R.id.layout_header_title_container)
        tvTitle = findViewById(R.id.tv_header_title)
        tvSubtitle = findViewById(R.id.tv_header_subtitle)
        btnActionSecondary = findViewById(R.id.btn_header_action_secondary)
        btnAction = findViewById(R.id.btn_header_action)
        btnActionText = findViewById(R.id.btn_header_action_text)
        layoutHeaderActions = findViewById(R.id.layout_header_actions)
        layoutViewModeSwitch = findViewById(R.id.layout_view_mode_switch)
        btnViewModeMonth = findViewById(R.id.btn_view_mode_month)
        btnViewModeYear = findViewById(R.id.btn_view_mode_year)

        context.obtainStyledAttributes(attrs, R.styleable.SecondaryPageHeaderView).use { ta ->
            setTitle(ta.getString(R.styleable.SecondaryPageHeaderView_headerTitle).orEmpty())
            setSubtitle(ta.getString(R.styleable.SecondaryPageHeaderView_headerSubtitle))

            val actionIcon = ta.getResourceId(
                R.styleable.SecondaryPageHeaderView_headerActionIcon,
                0
            )
            if (actionIcon != 0) {
                btnAction.setImageResource(actionIcon)
            }

            val secondaryActionIcon = ta.getResourceId(
                R.styleable.SecondaryPageHeaderView_headerSecondaryActionIcon,
                0
            )
            if (secondaryActionIcon != 0) {
                btnActionSecondary.setImageResource(secondaryActionIcon)
                androidx.core.widget.ImageViewCompat.setImageTintList(
                    btnActionSecondary,
                    android.content.res.ColorStateList.valueOf(
                        androidx.core.content.ContextCompat.getColor(context, R.color.text_primary)
                    )
                )
            }

            val actionVisible = ta.getBoolean(
                R.styleable.SecondaryPageHeaderView_headerActionVisible,
                actionIcon != 0
            )
            btnAction.visibility = if (actionVisible && actionIcon != 0) View.VISIBLE else View.GONE

            val secondaryActionVisible = ta.getBoolean(
                R.styleable.SecondaryPageHeaderView_headerSecondaryActionVisible,
                secondaryActionIcon != 0
            )
            btnActionSecondary.visibility =
                if (secondaryActionVisible && secondaryActionIcon != 0) View.VISIBLE else View.GONE

            setActionText(ta.getString(R.styleable.SecondaryPageHeaderView_headerActionText))
        }
    }

    fun setTitle(title: String) {
        tvTitle.isSingleLine = true
        tvTitle.ellipsize = android.text.TextUtils.TruncateAt.END
        tvTitle.text = title
    }

    fun setSubtitle(subtitle: String?) {
        val text = subtitle?.trim().orEmpty()
        tvSubtitle.text = text
        tvSubtitle.visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
    }

    fun setActionIcon(@DrawableRes iconRes: Int?) {
        if (iconRes == null || iconRes == 0) {
            btnAction.visibility = View.GONE
            return
        }
        btnAction.setImageResource(iconRes)
        btnAction.visibility = View.VISIBLE
    }

    fun setSecondaryActionIcon(@DrawableRes iconRes: Int?) {
        if (iconRes == null || iconRes == 0) {
            btnActionSecondary.visibility = View.GONE
            return
        }
        btnActionSecondary.setImageResource(iconRes)
        btnActionSecondary.visibility = View.VISIBLE
    }

    fun setActionText(text: String?) {
        val content = text?.trim().orEmpty()
        btnActionText.text = content
        btnActionText.visibility = if (content.isEmpty()) View.GONE else View.VISIBLE
    }

    val viewModeSwitch: LinearLayout get() = layoutViewModeSwitch
    val viewModeMonthBtn: TextView get() = btnViewModeMonth
    val viewModeYearBtn: TextView get() = btnViewModeYear

    fun setOnBackClickListener(listener: OnClickListener) {
        findViewById<View>(R.id.btn_back)?.setOnClickListener(listener)
    }

    fun applyEdgeToEdge(window: Window) {
        EdgeToEdgeInsets.applyDefaultSurfaceStatusBar(window, context)
        EdgeToEdgeInsets.applyTopStatusPadding(this)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        val totalWidth = headerBar.measuredWidth
        if (totalWidth <= 0) return
        val lp = titleContainer.layoutParams as? RelativeLayout.LayoutParams ?: return

        val gap = dp(8)
        val leftOccupied = headerBar.paddingStart +
            if (btnBack.visibility == View.GONE) 0 else btnBack.measuredWidth + gap
        val actionsVisible = layoutHeaderActions.visibility != View.GONE &&
            hasVisibleActionChild() &&
            layoutHeaderActions.measuredWidth > 0
        val rightOccupied = headerBar.paddingEnd +
            if (!actionsVisible) 0 else layoutHeaderActions.measuredWidth + gap

        val symmetricFromBarEdge = maxOf(leftOccupied, rightOccupied)
        val targetMarginStart = (symmetricFromBarEdge - headerBar.paddingStart).coerceAtLeast(0)
        val targetMarginEnd = (symmetricFromBarEdge - headerBar.paddingEnd).coerceAtLeast(0)
        val isRtl = layoutDirection == View.LAYOUT_DIRECTION_RTL
        val targetLeft = if (isRtl) targetMarginEnd else targetMarginStart
        val targetRight = if (isRtl) targetMarginStart else targetMarginEnd

        if (lp.marginStart != targetMarginStart ||
            lp.marginEnd != targetMarginEnd ||
            lp.leftMargin != targetLeft ||
            lp.rightMargin != targetRight
        ) {
            lp.marginStart = targetMarginStart
            lp.marginEnd = targetMarginEnd
            lp.leftMargin = targetLeft
            lp.rightMargin = targetRight
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        }
    }

    private fun hasVisibleActionChild(): Boolean {
        for (i in 0 until layoutHeaderActions.childCount) {
            if (layoutHeaderActions.getChildAt(i).visibility != View.GONE) return true
        }
        return false
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()
}

