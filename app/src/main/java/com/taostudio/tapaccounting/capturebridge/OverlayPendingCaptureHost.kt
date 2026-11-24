package com.taostudio.tapaccounting.capturebridge

import android.app.Activity
import android.content.Context
import android.graphics.Typeface
import android.os.Build
import android.view.WindowManager
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.view.ContextThemeWrapper
import androidx.core.content.ContextCompat
import com.taostudio.tapaccounting.R
import com.taostudio.tapaccounting.capture.ui.CaptureUi

/**
 * 悬浮窗待记控制器的共享 UI 原语与模式枚举。
 *
 * 拆分自 [OverlayPendingCaptureController]，只保留跨子控制器复用的纯 UI 构造，
 * 不持有任何 Activity / Window / View 的静态引用。
 */
internal enum class OverlayPendingMode { PENDING, NEW_BILL }

/** 悬浮窗内统一的小胶囊按钮；颜色全部走 `colors.xml` token，不硬编码色值。 */
internal fun overlaySmallChipButton(
    ctx: Context,
    dp: (Int) -> Int,
    text: String,
    textColor: Int,
    bgColor: Int,
    onClick: () -> Unit,
): TextView = TextView(ctx).apply {
    this.text = text
    textSize = 11.5f
    setTypeface(typeface, Typeface.BOLD)
    setTextColor(textColor)
    setPadding(dp(9), dp(5), dp(9), dp(5))
    background = CaptureUi.rippleBg(
        fillColor = bgColor,
        radiusPx = dp(8),
        rippleColor = ctx.getColor(R.color.ripple_soft),
    )
    setOnClickListener { onClick() }
}

/**
 * 分类胶囊的统一着色（列表行 / 批量 AI 回刷 / 补分类回刷共用）。
 * 拆分中的条目优先显示「逐条分类」，避免被后续回刷覆盖。
 */
internal fun stylePendingCategoryChip(
    ctx: Context,
    dp: (Int) -> Int,
    tv: TextView,
    categoryName: String?,
    categorySource: String?,
    isSplit: Boolean = false,
) {
    if (isSplit) {
        tv.text = "🔀 逐条分类"
        tv.setTextColor(ContextCompat.getColor(ctx, R.color.ai_accent))
        tv.background = CaptureUi.rippleBg(
            fillColor = ContextCompat.getColor(ctx, R.color.ai_accent_soft),
            radiusPx = dp(7),
            strokeWidthPx = dp(1),
            strokeColor = ContextCompat.getColor(ctx, R.color.ai_accent_border),
        )
        return
    }
    val hasCat = !categoryName.isNullOrBlank()
    val sourcePrefix = when (categorySource?.uppercase()) {
        "MANUAL" -> "手动 · "
        "RULE" -> "规则 · "
        "AI" -> "AI · "
        else -> ""
    }
    tv.text = if (hasCat) "🏷️ $sourcePrefix$categoryName" else "待归类"
    tv.setTextColor(if (hasCat) ctx.getColor(R.color.income_color) else ctx.getColor(R.color.warning_color))
    tv.background = CaptureUi.rippleBg(
        fillColor = if (hasCat) ctx.getColor(R.color.capture_wechat_soft) else ctx.getColor(R.color.warning_soft),
        radiusPx = dp(7),
        strokeWidthPx = dp(1),
        strokeColor = if (hasCat) ctx.getColor(R.color.capture_success_border) else ctx.getColor(R.color.warning_border),
    )
}

/**
 * 悬浮窗内的对话框构造：非 Activity Context 时挂到 overlay 窗口层，构造成功后再 show。
 * 窗口类型只在创建后设置一次，保持与原实现一致的时序。
 */
internal fun overlayDialog(ctx: Context, configure: AlertDialog.Builder.() -> Unit): AlertDialog {
    val dialog = AlertDialog.Builder(ContextThemeWrapper(ctx, R.style.Theme_TapAccounting))
        .apply(configure)
        .create()
    if (ctx !is Activity) {
        dialog.window?.setType(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                WindowManager.LayoutParams.TYPE_PHONE
            }
        )
    }
    return dialog
}
