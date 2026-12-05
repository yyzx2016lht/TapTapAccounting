package com.taostudio.tapaccounting.capture.ui

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.text.TextUtils
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.Window
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.ColorRes
import androidx.annotation.DrawableRes
import androidx.core.content.ContextCompat
import com.taostudio.tapaccounting.R
import kotlin.math.abs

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

    fun friendlySourceLabel(source: String?): String =
        CaptureDisplayFormatter.friendlySourceLabel(source)

    fun sourceTone(source: String?): CaptureDisplayFormatter.SourceTone =
        CaptureDisplayFormatter.sourceTone(source)

    /** 给来源徽章统一着色：仅用 CaptureUi 语义 token，不硬编码色值。 */
    fun styleSourceBadge(tv: TextView, context: Context, source: String?) {
        tv.text = friendlySourceLabel(source)
        val (fg, bg) = when (sourceTone(source)) {
            CaptureDisplayFormatter.SourceTone.WECHAT -> wechat(context) to wechatSoft(context)
            CaptureDisplayFormatter.SourceTone.ALIPAY -> alipay(context) to alipaySoft(context)
            CaptureDisplayFormatter.SourceTone.BANK -> brand(context) to brandSoft(context)
            CaptureDisplayFormatter.SourceTone.WALLET_SMS -> aiTeal(context) to aiTealSoft(context)
            CaptureDisplayFormatter.SourceTone.OTHER -> textSecondary(context) to bgSubtle(context)
        }
        tv.setTextColor(fg)
        tv.background = roundedBg(bg, dp(context, 6))
    }

    fun sheetHandle(activity: Activity): View = View(activity).apply {
        background = roundedBg(border(activity), dp(activity, 99))
        layoutParams = LinearLayout.LayoutParams(dp(activity, 38), dp(activity, 4)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            topMargin = dp(activity, 6)
            bottomMargin = dp(activity, 10)
        }
    }

    fun sheetHeader(
        activity: Activity,
        title: String,
        subtitle: String? = null,
        onClose: (() -> Unit)? = null,
    ): LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL

        val titleBlock = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleBlock.addView(TextView(activity).apply {
            text = title
            textSize = 17f
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(textPrimary(activity))
        })
        if (!subtitle.isNullOrBlank()) {
            titleBlock.addView(TextView(activity).apply {
                text = subtitle
                textSize = 11.5f
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setTextColor(textMuted(activity))
                setPadding(0, dp(activity, 2), 0, 0)
            })
        }
        addView(titleBlock)

        if (onClose != null) {
            addView(
                iconButton(
                    context = activity,
                    res = R.drawable.ic_close,
                    tint = textMuted(activity),
                    sizeDp = 36,
                    iconDp = 18,
                    contentDescription = "关闭",
                    onClick = onClose,
                ),
            )
        }
    }

    fun showBottomSheet(
        activity: Activity,
        content: View,
        cancelable: Boolean = true,
        maxHeightRatio: Float = 0.88f,
    ): Dialog = showStyledDialog(
        activity = activity,
        content = content,
        isBottom = true,
        cancelable = cancelable,
        maxHeightRatio = maxHeightRatio,
    )

    fun showSoftDialog(
        activity: Activity,
        content: View,
        cancelable: Boolean = true,
    ): Dialog = showStyledDialog(
        activity = activity,
        content = content,
        isBottom = false,
        cancelable = cancelable,
        maxHeightRatio = 0.84f,
    )

    fun showConfirmDialog(
        activity: Activity,
        title: String,
        message: String,
        positiveText: String = "确定",
        positiveDanger: Boolean = false,
        negativeText: String? = "取消",
        neutralText: String? = null,
        cancelable: Boolean = true,
        onNeutral: (() -> Unit)? = null,
        onPositive: (() -> Unit)? = null,
    ): Dialog {
        var dialogRef: Dialog? = null
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(activity, 20), dp(activity, 18), dp(activity, 20), dp(activity, 16))
        }
        root.addView(TextView(activity).apply {
            text = title
            textSize = 16.5f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(textPrimary(activity))
        })
        if (message.isNotBlank()) {
            root.addView(TextView(activity).apply {
                text = message
                textSize = 13.5f
                setTextColor(textSecondary(activity))
                setLineSpacing(0f, 1.3f)
                setPadding(0, dp(activity, 8), 0, dp(activity, 16))
            })
        }
        val btnRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        if (!neutralText.isNullOrBlank() && onNeutral != null) {
            btnRow.addView(
                button(
                    activity = activity,
                    text = neutralText,
                    textColor = aiTeal(activity),
                    bgColor = aiTealSoft(activity),
                    strokeColor = aiTealBorder(activity),
                    radiusDp = 10,
                    paddingH = 12,
                    paddingV = 9,
                    textSizeSp = 13f,
                ) {
                    dialogRef?.dismiss()
                    onNeutral()
                },
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { marginEnd = dp(activity, 8) },
            )
        }
        if (!negativeText.isNullOrBlank()) {
            btnRow.addView(
                button(
                    activity = activity,
                    text = negativeText,
                    textColor = textSecondary(activity),
                    bgColor = bgSubtle(activity),
                    strokeColor = border(activity),
                    radiusDp = 10,
                    paddingV = 9,
                    textSizeSp = 13f,
                    bold = false,
                ) { dialogRef?.dismiss() },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(activity, 8)
                },
            )
        }
        btnRow.addView(
            button(
                activity = activity,
                text = positiveText,
                textColor = onBrand(activity),
                bgColor = if (positiveDanger) danger(activity) else brand(activity),
                radiusDp = 10,
                paddingV = 9,
                textSizeSp = 13f,
            ) {
                dialogRef?.dismiss()
                onPositive?.invoke()
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        root.addView(btnRow)
        return showSoftDialog(activity, root, cancelable = cancelable).also { dialogRef = it }
    }

    private fun showStyledDialog(
        activity: Activity,
        content: View,
        isBottom: Boolean,
        cancelable: Boolean,
        maxHeightRatio: Float,
    ): Dialog {
        var dialogRef: Dialog? = null
        val panel = MaxHeightFrameLayout(
            context = activity,
            maxHeightRatio = maxHeightRatio,
            dragDismissEnabled = isBottom && cancelable,
            onDragDismiss = {
                dialogRef?.let { dlg ->
                    // 已由跟手动画滑出屏幕，清掉窗口退出动画避免二次跳动。
                    dlg.window?.setWindowAnimations(0)
                    dlg.dismiss()
                }
            },
        ).apply {
            background = roundedBg(bgSurface(activity), dp(activity, 20), dp(activity, 1), border(activity))
            clipToOutline = true
            isClickable = true
            (content.parent as? ViewGroup)?.removeView(content)
            addView(
                content,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }

        val backdrop = FrameLayout(activity).apply {
            setBackgroundColor(Color.TRANSPARENT)
            setOnClickListener {
                if (cancelable) dialogRef?.dismiss()
            }
        }
        val marginH = dp(activity, if (isBottom) 12 else 22)
        val marginV = dp(activity, if (isBottom) 12 else 24)
        val panelParams = FrameLayout.LayoutParams(
            if (isBottom) ViewGroup.LayoutParams.MATCH_PARENT else minOf(
                activity.resources.displayMetrics.widthPixels - marginH * 2,
                dp(activity, 420),
            ),
            ViewGroup.LayoutParams.WRAP_CONTENT,
            if (isBottom) Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL else Gravity.CENTER,
        ).apply {
            leftMargin = marginH
            rightMargin = marginH
            topMargin = marginV
            bottomMargin = marginV
        }
        backdrop.addView(panel, panelParams)

        val dialog = Dialog(ContextThemeWrapper(activity, R.style.Theme_TapAccounting)).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            setContentView(backdrop)
            setCancelable(cancelable)
            setCanceledOnTouchOutside(cancelable)
        }
        dialogRef = dialog
        // 窗口进场动画与透明底必须在 show() 之前设置，否则首次弹出无入场动效。
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setGravity(if (isBottom) Gravity.BOTTOM else Gravity.CENTER)
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(0.36f)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            setWindowAnimations(
                if (isBottom) {
                    R.style.Animation_TapAccounting_BottomDialogSoft
                } else {
                    R.style.Animation_TapAccounting_DialogSoft
                },
            )
        }
        if (!activity.isFinishing && !activity.isDestroyed) {
            dialog.show()
            dialog.window?.setLayout(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        return dialog
    }

    fun animateFadeSlideIn(view: View, durationMs: Long = 180L) {
        view.animate().cancel()
        view.alpha = 0f
        view.translationY = dp(view, 10).toFloat()
        view.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(durationMs)
            .setInterpolator(DecelerateInterpolator())
            .start()
    }

    fun animateCardExit(view: View, onEnd: () -> Unit) {
        view.animate().cancel()
        view.animate()
            .alpha(0f)
            .translationY(-dp(view, 8).toFloat())
            .scaleY(0.96f)
            .setDuration(150L)
            .setInterpolator(DecelerateInterpolator())
            .withEndAction { onEnd() }
            .start()
    }

    fun animateListChildren(container: ViewGroup, maxAnimated: Int = 6) {
        val count = minOf(container.childCount, maxAnimated)
        for (i in 0 until count) {
            val child = container.getChildAt(i) ?: continue
            child.animate().cancel()
            child.alpha = 0f
            child.translationY = dp(child, 8).toFloat()
            child.animate()
                .alpha(1f)
                .translationY(0f)
                .setStartDelay(i * 15L)
                .setDuration(160L)
                .setInterpolator(DecelerateInterpolator())
                .start()
        }
    }

    private class MaxHeightFrameLayout(
        context: Context,
        private val maxHeightRatio: Float,
        private val dragDismissEnabled: Boolean = false,
        private val onDragDismiss: (() -> Unit)? = null,
    ) : FrameLayout(context) {

        private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
        private var downRawX = 0f
        private var downRawY = 0f
        private var dragStartRawY = 0f
        private var isDragging = false
        private var isDismissing = false
        private var velocityTracker: VelocityTracker? = null

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val maxH = (resources.displayMetrics.heightPixels * maxHeightRatio).toInt().coerceAtLeast(1)
            val mode = MeasureSpec.getMode(heightMeasureSpec)
            val size = MeasureSpec.getSize(heightMeasureSpec)
            val bounded = when (mode) {
                MeasureSpec.UNSPECIFIED -> MeasureSpec.makeMeasureSpec(maxH, MeasureSpec.AT_MOST)
                else -> MeasureSpec.makeMeasureSpec(minOf(size, maxH), mode)
            }
            super.onMeasure(widthMeasureSpec, bounded)
        }

        override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
            if (!dragDismissEnabled || isDismissing) return super.onInterceptTouchEvent(ev)
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    animate().cancel()
                    downRawX = ev.rawX
                    downRawY = ev.rawY
                    dragStartRawY = ev.rawY
                    isDragging = false
                    resetVelocityTracker()
                    velocityTracker = VelocityTracker.obtain()
                    addRawMovement(ev)
                }

                MotionEvent.ACTION_MOVE -> {
                    addRawMovement(ev)
                    val dy = ev.rawY - downRawY
                    val dx = ev.rawX - downRawX
                    if (!isDragging &&
                        dy > touchSlop &&
                        dy > abs(dx) * 1.2f &&
                        !canDescendantScrollUp(this, ev.x, ev.y)
                    ) {
                        isDragging = true
                        dragStartRawY = ev.rawY
                        parent?.requestDisallowInterceptTouchEvent(true)
                        return true
                    }
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (!isDragging) resetVelocityTracker()
                }
            }
            return super.onInterceptTouchEvent(ev)
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (!dragDismissEnabled || isDismissing) return super.onTouchEvent(event)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    animate().cancel()
                    downRawX = event.rawX
                    downRawY = event.rawY
                    dragStartRawY = event.rawY
                    isDragging = false
                    resetVelocityTracker()
                    velocityTracker = VelocityTracker.obtain()
                    addRawMovement(event)
                    return true
                }

                MotionEvent.ACTION_MOVE -> {
                    addRawMovement(event)
                    val dy = event.rawY - downRawY
                    val dx = event.rawX - downRawX
                    if (!isDragging && dy > touchSlop && dy > abs(dx) * 1.2f) {
                        isDragging = true
                        dragStartRawY = event.rawY
                    }
                    if (isDragging) {
                        val offset = (event.rawY - dragStartRawY).coerceAtLeast(0f)
                        translationY = offset
                        val h = height.coerceAtLeast(1).toFloat()
                        alpha = 1f - (offset / h * 0.28f).coerceIn(0f, 0.28f)
                        return true
                    }
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val tracker = velocityTracker
                    var vy = 0f
                    if (tracker != null) {
                        addRawMovement(event)
                        tracker.computeCurrentVelocity(1000)
                        vy = tracker.yVelocity
                    }
                    resetVelocityTracker()
                    if (isDragging) {
                        isDragging = false
                        val h = height.coerceAtLeast(dp(context, 180))
                        val distanceThreshold = minOf(h * 0.25f, dp(context, 108).toFloat())
                        val velocityThreshold = dp(context, 850).toFloat()
                        val shouldDismiss = event.actionMasked == MotionEvent.ACTION_UP &&
                            (translationY >= distanceThreshold || (translationY > dp(context, 16) && vy >= velocityThreshold))
                        if (shouldDismiss) {
                            isDismissing = true
                            animate()
                                .translationY((h + dp(context, 24)).toFloat())
                                .alpha(0f)
                                .setDuration(150L)
                                .setInterpolator(DecelerateInterpolator())
                                .withEndAction { onDragDismiss?.invoke() }
                                .start()
                        } else {
                            animate()
                                .translationY(0f)
                                .alpha(1f)
                                .setDuration(180L)
                                .setInterpolator(DecelerateInterpolator())
                                .start()
                        }
                        return true
                    }
                }
            }
            return super.onTouchEvent(event)
        }

        override fun onDetachedFromWindow() {
            resetVelocityTracker()
            super.onDetachedFromWindow()
        }

        private fun addRawMovement(ev: MotionEvent) {
            val tracker = velocityTracker ?: return
            val copy = MotionEvent.obtain(ev)
            copy.setLocation(ev.rawX, ev.rawY)
            tracker.addMovement(copy)
            copy.recycle()
        }

        private fun resetVelocityTracker() {
            velocityTracker?.recycle()
            velocityTracker = null
        }

        private fun canDescendantScrollUp(parent: ViewGroup, x: Float, y: Float): Boolean {
            for (i in parent.childCount - 1 downTo 0) {
                val child = parent.getChildAt(i)
                if (child.visibility != View.VISIBLE) continue
                val childX = x + parent.scrollX - child.left
                val childY = y + parent.scrollY - child.top
                if (childX < 0f || childX >= child.width || childY < 0f || childY >= child.height) {
                    continue
                }
                if (child.canScrollVertically(-1)) return true
                if (child is ViewGroup && canDescendantScrollUp(child, childX, childY)) return true
            }
            return false
        }
    }
}
