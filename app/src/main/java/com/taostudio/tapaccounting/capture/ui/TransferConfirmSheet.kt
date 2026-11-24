package com.taostudio.tapaccounting.capture.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.taostudio.tapaccounting.R
import com.taostudio.tapaccounting.capture.data.CaptureTypeRules
import com.taostudio.tapaccounting.capture.data.PaymentCapture
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 转账二次确认底部弹层。
 *
 * 转账是资产间调拨，入错一侧会同时污染两个账户；待记页「直接入账」和气泡
 * 「直接计入」都必须先经过这里确认。缺转入账户时主按钮是「选择转入账户」，
 * 「到」行本身也可点击进入选账户；选完后回到本面板核对（按钮变「确认入账」），
 * 用户再点一次才真正入账，不会选完直接入账，也不会跳悬浮窗。
 */
object TransferConfirmSheet {

    fun show(
        context: Context,
        item: PaymentCapture,
        onConfirm: () -> Unit,
        onPickToAsset: () -> Unit,
        bookName: String? = null,
        onPickBook: (() -> Unit)? = null,
    ) {
        val ctx = context
        val density = ctx.resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density + 0.5f).toInt()

        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(16))
            background = androidx.core.content.ContextCompat.getDrawable(ctx, R.drawable.shape_dialog_bg)
        }

        val isRepayment = CaptureTypeRules.isRepayment(item.billType, item.subType)
        container.addView(TextView(ctx).apply {
            text = if (isRepayment) "确认还款" else "确认转账"
            textSize = 17f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(CaptureUi.textPrimary(ctx))
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(14))
        })

        val hasToAsset = !item.toAssetName.isNullOrBlank()
        val missingToAsset = !hasToAsset
        val amount = String.format(Locale.CHINA, "¥%.2f", (item.amountCents ?: 0L) / 100.0)
        val time = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
            .format(Date(item.paidAt))
        val toLabel = if (isRepayment) "还款到" else "到"
        val dialogRef0 = arrayOfNulls<AlertDialog>(1)
        // 先建「到」行占位变量，后面单独处理可点击，避免其它行可点误触。
        var toRow: LinearLayout? = null
        var toValueView: TextView? = null
        fun addRow(
            label: String,
            value: String,
            isToRow: Boolean = false,
            onClick: (() -> Unit)? = null,
        ) {
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(8), dp(6), dp(8), dp(6))
                if (isToRow || onClick != null) {
                    isClickable = true
                    isFocusable = true
                    background = CaptureUi.rippleBg(
                        fillColor = if (isToRow && missingToAsset) CaptureUi.warningSoft(ctx) else CaptureUi.bgSubtle(ctx),
                        radiusPx = dp(8),
                        strokeWidthPx = dp(1),
                        strokeColor = if (isToRow && missingToAsset) CaptureUi.warningBorder(ctx) else CaptureUi.border(ctx),
                    )
                }
            }
            row.addView(TextView(ctx).apply {
                text = label
                textSize = 13f
                setTextColor(CaptureUi.textMuted(ctx))
                width = dp(48)
            })
            val valueView = TextView(ctx).apply {
                text = if (isToRow && missingToAsset) "$value（点选）" else value
                textSize = 14f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(
                    if (isToRow && missingToAsset) CaptureUi.warning(ctx) else CaptureUi.textPrimary(ctx)
                )
                maxLines = 2
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            row.addView(valueView)
            if (isToRow) {
                toRow = row
                toValueView = valueView
            }
            if (onClick != null) {
                row.setOnClickListener { onClick() }
            }
            container.addView(row)
        }
        addRow("从", item.assetName ?: item.paymentMethodRaw ?: "未指定")
        addRow(toLabel, item.toAssetName ?: "未选择", isToRow = true)
        addRow("金额", amount)
        addRow("时间", time)
        addRow(
            "账本",
            bookName ?: item.bookName?.takeIf { it.isNotBlank() } ?: "日常账本",
            onClick = onPickBook?.let { pick ->
                {
                    dialogRef0[0]?.dismiss()
                    pick()
                }
            },
        )
        addRow("备注", item.note?.takeIf { it.isNotBlank() } ?: "—")
        // 「到」行可点击：复用现有资产网格选择器（调用方打开），选完回到本面板核对。
        toRow?.setOnClickListener {
            dialogRef0[0]?.dismiss()
            onPickToAsset()
        }
        toValueView?.setOnClickListener {
            dialogRef0[0]?.dismiss()
            onPickToAsset()
        }

        if (missingToAsset) {
            container.addView(TextView(ctx).apply {
                text = if (isRepayment) "转入信用卡缺失，点「还款到」一行选择，选完回到本面板确认。" else "转入账户缺失，点「到」一行选择，选完回到本面板确认。"
                textSize = 12f
                setTextColor(CaptureUi.warning(ctx))
                setPadding(0, dp(6), 0, dp(2))
            })
        }

        val buttonRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(16), 0, 0)
        }
        val dialogRef = dialogRef0
        val btnCancel = dialogButton(
            ctx = ctx,
            text = "取消",
            textColor = CaptureUi.textSecondary(ctx),
            bgColor = CaptureUi.bgSubtle(ctx),
            strokeColor = CaptureUi.border(ctx),
        ) { dialogRef[0]?.dismiss() }
        val btnPrimary = dialogButton(
            ctx = ctx,
            text = if (missingToAsset) "选择转入账户" else "确认入账",
            textColor = CaptureUi.onBrand(ctx),
            bgColor = if (missingToAsset) CaptureUi.aiTeal(ctx) else CaptureUi.brand(ctx),
        ) {
            if (missingToAsset) {
                dialogRef[0]?.dismiss()
                onPickToAsset()
            } else {
                dialogRef[0]?.dismiss()
                onConfirm()
            }
        }
        buttonRow.addView(
            btnCancel,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            },
        )
        buttonRow.addView(
            btnPrimary,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.25f),
        )
        container.addView(buttonRow)

        val dialog = AlertDialog.Builder(
            android.view.ContextThemeWrapper(ctx, R.style.Theme_TapAccounting)
        )
            .setView(container)
            .create()
        dialogRef[0] = dialog
        dialog.window?.let { window ->
            window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            window.setGravity(Gravity.BOTTOM)
            window.setDimAmount(0.34f)
            window.setWindowAnimations(R.style.Animation_TapAccounting_BottomDialogSoft)
            window.attributes = window.attributes.apply {
                width = (ctx.resources.displayMetrics.widthPixels * 0.92f).toInt()
                height = WindowManager.LayoutParams.WRAP_CONTENT
            }
            if (unwrap(ctx) !is Activity) {
                window.setType(
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                    } else {
                        @Suppress("DEPRECATION")
                        WindowManager.LayoutParams.TYPE_PHONE
                    }
                )
            }
        }
        runCatching { dialog.show() }
    }

    private fun unwrap(context: Context): Context {
        var current: Context = context
        while (current is ContextWrapper) {
            val base = current.baseContext
            if (base === current) break
            current = base
        }
        return current
    }

    /**
     * 与 [CaptureUi.button] 相同，但接受任意 Context（气泡来自 Service，没有 Activity）。
     */
    private fun dialogButton(
        ctx: Context,
        text: String,
        textColor: Int,
        bgColor: Int,
        strokeColor: Int = Color.TRANSPARENT,
        onClick: () -> Unit,
    ): TextView = TextView(ctx).apply {
        this.text = text
        textSize = 14f
        setTypeface(typeface, Typeface.BOLD)
        gravity = Gravity.CENTER
        setTextColor(textColor)
        val d = ctx.resources.displayMetrics.density
        fun px(v: Int) = (v * d + 0.5f).toInt()
        setPadding(px(14), px(10), px(14), px(10))
        background = CaptureUi.roundedBg(
            fillColor = bgColor,
            radiusPx = px(12),
            strokeWidthPx = if (strokeColor != Color.TRANSPARENT) px(1) else 0,
            strokeColor = strokeColor,
        )
        setOnClickListener { onClick() }
    }
}
