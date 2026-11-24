package com.taostudio.tapaccounting.capture.ui

import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.WindowInsetsController
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.ColorRes
import androidx.annotation.DrawableRes
import androidx.core.content.ContextCompat
import com.taostudio.tapaccounting.R

/**
 * 待记 UI 统一设计 Token 与组件工厂（清爽金融卡片风，克制色彩、清晰层级、按压涟漪）。
 *
 * 所有颜色都按 Context 读取主应用语义色（`@color/page_background` 等），
 * values-night 里同名 token 会自动切换，因此待记收件箱 / 规则页 / 原始报文页无需再写两套。
 */
internal object CaptureUi {

    fun isNight(context: Context): Boolean =
        (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

    private fun color(context: Context, @ColorRes res: Int): Int =
        ContextCompat.getColor(context, res)

    // 背景与容器
    fun bgPage(context: Context): Int = color(context, R.color.page_background)
    fun bgSurface(context: Context): Int = color(context, R.color.surface_card)
    fun bgSubtle(context: Context): Int = color(context, R.color.surface_elevated)
    fun bgSegment(context: Context): Int = color(context, R.color.surface_slot)
    fun border(context: Context): Int = color(context, R.color.card_stroke)
    fun borderFocus(context: Context): Int = color(context, R.color.text_primary)
    fun divider(context: Context): Int = color(context, R.color.divider_soft)

    // 文字
    fun textPrimary(context: Context): Int = color(context, R.color.text_primary)
    fun textSecondary(context: Context): Int = color(context, R.color.text_secondary)
    fun textMuted(context: Context): Int = color(context, R.color.text_tertiary)

    // 主色与语义色
    fun brand(context: Context): Int = color(context, R.color.brand_primary)
    fun onBrand(context: Context): Int = color(context, R.color.on_brand_primary)
    fun brandSoft(context: Context): Int = color(context, R.color.brand_primary_soft)
    fun brandBorder(context: Context): Int = color(context, R.color.brand_primary_border)

    fun aiTeal(context: Context): Int = color(context, R.color.ai_accent)
    fun aiTealSoft(context: Context): Int = color(context, R.color.ai_accent_soft)
    fun aiTealBorder(context: Context): Int = color(context, R.color.ai_accent_border)

    fun success(context: Context): Int = color(context, R.color.success_color)
    fun successSoft(context: Context): Int = color(context, R.color.income_soft)
    fun successBorder(context: Context): Int = color(context, R.color.capture_success_border)

    fun warning(context: Context): Int = color(context, R.color.warning_color)
    fun warningSoft(context: Context): Int = color(context, R.color.warning_soft)
    fun warningBorder(context: Context): Int = color(context, R.color.warning_border)

    fun danger(context: Context): Int = color(context, R.color.danger_color)
    fun dangerSoft(context: Context): Int = color(context, R.color.expense_soft)
    fun dangerBorder(context: Context): Int = color(context, R.color.capture_danger_border)

    // 支付渠道品牌色
    fun wechat(context: Context): Int = color(context, R.color.wechat_brand)
    fun wechatSoft(context: Context): Int = color(context, R.color.capture_wechat_soft)
    fun alipay(context: Context): Int = color(context, R.color.alipay_brand)
    fun alipaySoft(context: Context): Int = color(context, R.color.capture_alipay_soft)

    /**
     * 状态栏 / 导航栏自适应：
     * 浅色用暖纸底 + 深色图标，深色用曜石卡底 + 浅色图标。
     * 彻底修掉夜间整页发白、白色图标隐身。
     */
    fun applySystemBars(activity: Activity) {
        runCatching {
            val window = activity.window ?: return
            val night = isNight(activity)
            window.statusBarColor = if (night) color(activity, R.color.surface_card) else Color.WHITE
            window.navigationBarColor = if (night) {
                color(activity, R.color.page_background)
            } else {
                color(activity, R.color.page_background)
            }
            // 必须先拿 decorView 触发 installDecor()，否则 PhoneWindow.getInsetsController() 内部 mDecor 为 null 会 NPE
            val decor = window.decorView ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                    WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
                val appearance = if (night) 0 else mask
                decor.windowInsetsController?.setSystemBarsAppearance(appearance, mask)
            } else {
                var flags = 0
                if (!night && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    @Suppress("DEPRECATION")
                    flags = flags or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                }
                if (!night && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    @Suppress("DEPRECATION")
                    flags = flags or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
                }
                @Suppress("DEPRECATION")
                decor.systemUiVisibility = if (night) {
                    decor.systemUiVisibility and flags.inv()
                } else {
                    decor.systemUiVisibility or flags
                }
            }
        }
    }

    fun dp(view: View, value: Int): Int =
        (value * view.resources.displayMetrics.density + 0.5f).toInt()

    fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density + 0.5f).toInt()

    fun icon(
        context: Context,
        @DrawableRes res: Int,
        sizeDp: Int = 18,
        tint: Int = textSecondary(context),
    ): ImageView = ImageView(context).apply {
        setImageDrawable(tintedDrawable(context, res, tint))
        layoutParams = LinearLayout.LayoutParams(dp(context, sizeDp), dp(context, sizeDp))
        scaleType = ImageView.ScaleType.FIT_CENTER
    }

    fun iconButton(
        context: Context,
        @DrawableRes res: Int,
        tint: Int = textSecondary(context),
        sizeDp: Int = 44,
        iconDp: Int = 20,
        contentDescription: String? = null,
        onClick: () -> Unit,
    ): FrameLayout {
        val size = dp(context, sizeDp)
        return FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(size, size)
            background = rippleBg(Color.TRANSPARENT, dp(context, 999))
            isClickable = true
            isFocusable = true
            this.contentDescription = contentDescription
            setOnClickListener { onClick() }
            addView(
                icon(context, res, iconDp, tint),
                FrameLayout.LayoutParams(dp(context, iconDp), dp(context, iconDp), Gravity.CENTER),
            )
        }
    }

    /** 给 TextView 右侧挂一枚小图标；文字与图标使用同一 tint，避免基线漂移。 */
    fun applyTrailingIcon(
        textView: TextView,
        context: Context,
        @DrawableRes res: Int,
        tint: Int,
        sizeDp: Int = 11,
    ) {
        val drawable = tintedDrawable(context, res, tint) ?: return
        val size = dp(context, sizeDp)
        drawable.setBounds(0, 0, size, size)
        textView.setCompoundDrawables(null, null, drawable, null)
        textView.compoundDrawablePadding = dp(context, 4)
    }

    fun tintedDrawable(context: Context, @DrawableRes res: Int, tint: Int): Drawable? =
        ContextCompat.getDrawable(context, res)?.mutate()?.apply { setTint(tint) }

    fun roundedBg(
        fillColor: Int,
        radiusPx: Int,
        strokeWidthPx: Int = 0,
        strokeColor: Int = Color.TRANSPARENT,
    ): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        setColor(fillColor)
        cornerRadius = radiusPx.toFloat()
        if (strokeWidthPx > 0) setStroke(strokeWidthPx, strokeColor)
    }

    fun rippleBg(
        fillColor: Int,
        radiusPx: Int,
        strokeWidthPx: Int = 0,
        strokeColor: Int = Color.TRANSPARENT,
        rippleColor: Int = Color.parseColor("#1A0F172A"),
    ): RippleDrawable {
        val content = roundedBg(fillColor, radiusPx, strokeWidthPx, strokeColor)
        val mask = roundedBg(Color.WHITE, radiusPx)
        return RippleDrawable(ColorStateList.valueOf(rippleColor), content, mask)
    }

    fun rippleBg(
        context: Context,
        fillColor: Int = bgSurface(context),
        radiusDp: Int = 8,
    ): RippleDrawable = rippleBg(fillColor, dp(context, radiusDp))

    fun card(
        activity: Activity,
        paddingH: Int = 16,
        paddingV: Int = 14,
        radiusDp: Int = 16,
        fillColor: Int = bgSurface(activity),
        strokeColor: Int = border(activity),
    ): LinearLayout {
        val d = activity.resources.displayMetrics.density
        fun px(v: Int) = (v * d + 0.5f).toInt()
        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(paddingH), px(paddingV), px(paddingH), px(paddingV))
            background = roundedBg(fillColor, px(radiusDp), px(1), strokeColor)
        }
    }

    fun button(
        activity: Activity,
        text: String,
        textColor: Int,
        bgColor: Int,
        strokeColor: Int = Color.TRANSPARENT,
        radiusDp: Int = 11,
        paddingH: Int = 14,
        paddingV: Int = 10,
        textSizeSp: Float = 13.5f,
        bold: Boolean = true,
        onClick: () -> Unit,
    ): TextView {
        val d = activity.resources.displayMetrics.density
        fun px(v: Int) = (v * d + 0.5f).toInt()
        return TextView(activity).apply {
            this.text = text
            textSize = textSizeSp
            if (bold) setTypeface(typeface, Typeface.BOLD)
            isSingleLine = true
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
            setTextColor(textColor)
            setPadding(px(paddingH), px(paddingV), px(paddingH), px(paddingV))
            background = rippleBg(
                fillColor = bgColor,
                radiusPx = px(radiusDp),
                strokeWidthPx = if (strokeColor != Color.TRANSPARENT) px(1) else 0,
                strokeColor = strokeColor,
            )
            setOnClickListener { onClick() }
        }
    }

    fun chip(
        activity: Activity,
        text: String,
        textColor: Int,
        bgColor: Int,
        strokeColor: Int = Color.TRANSPARENT,
        trailingIconRes: Int? = null,
        trailingIconTint: Int = textColor,
        trailingIconDp: Int = 10,
        onClick: (() -> Unit)? = null,
    ): TextView {
        val d = activity.resources.displayMetrics.density
        fun px(v: Int) = (v * d + 0.5f).toInt()
        return TextView(activity).apply {
            this.text = text
            textSize = 12f
            setTypeface(typeface, Typeface.BOLD)
            isSingleLine = true
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            gravity = Gravity.CENTER_VERTICAL
            setTextColor(textColor)
            setPadding(px(10), px(5), px(10), px(5))
            val strokeW = if (strokeColor != Color.TRANSPARENT) px(1) else 0
            background = if (onClick != null) {
                rippleBg(bgColor, px(8), strokeW, strokeColor)
            } else {
                roundedBg(bgColor, px(8), strokeW, strokeColor)
            }
            if (onClick != null) setOnClickListener { onClick() }
            if (trailingIconRes != null) {
                applyTrailingIcon(this, activity, trailingIconRes, trailingIconTint, trailingIconDp)
            }
        }
    }
}
