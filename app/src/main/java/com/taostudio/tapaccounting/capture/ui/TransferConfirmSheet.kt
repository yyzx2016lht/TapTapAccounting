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
import com.taostudio.tapaccounting.capture.data.PaymentCapture
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 转账二次确认底部弹层。
 *
 * 转账是资产间调拨，入错一侧会同时污染两个账户；待记页「直接入账」和气泡
 * 「直接计入」都必须先经过这里确认。信息不完整（缺转入账户）时主按钮改成
 * 「选择转入账户」，选完再回来确认。
 */
object TransferConfirmSheet {

    fun show(
        context: Context,
        item: PaymentCapture,
        onConfirm: () -> Unit,
        onPickToAsset: () -> Unit,
    ) {
        val ctx = context
        val density = ctx.resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density + 0.5f).toInt()

        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(16))
            background = androidx.core.content.ContextCompat.getDrawable(ctx, R.drawable.shape_dialog_bg)
        }

        container.addView(TextView(ctx).apply {
            text = "确认转账"
            textSize = 17f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(CaptureUi.TEXT_PRIMARY)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(14))
        })

        val hasToAsset = !item.toAssetName.isNullOrBlank()
        val missingToAsset = !hasToAsset
        val amount = String.format(Locale.CHINA, "¥%.2f", (item.amountCents ?: 0L) / 100.0)
        val time = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
            .format(Date(item.paidAt))
        val rows = listOf(
            "从" to (item.assetName ?: item.paymentMethodRaw ?: "未指定"),
            "到" to (item.toAssetName ?: "未选择"),
            "金额" to amount,
            "时间" to time,
            "账本" to (item.bookName?.takeIf { it.isNotBlank() } ?: "日常账本"),
            "备注" to (item.note?.takeIf { it.isNotBlank() } ?: "—"),
        )
        rows.forEach { (label, value) ->
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(6), 0, dp(6))
            }
            row.addView(TextView(ctx).apply {
                text = label
                textSize = 13f
                setTextColor(CaptureUi.TEXT_MUTED)
                width = dp(48)
            })
            row.addView(TextView(ctx).apply {
                text = value
                textSize = 14f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(
                    if (label == "到" && missingToAsset) CaptureUi.WARNING else CaptureUi.TEXT_PRIMARY
                )
                maxLines = 2
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            container.addView(row)
        }

        if (missingToAsset) {
            container.addView(TextView(ctx).apply {
                text = "转入账户缺失，无法确定钱到了哪个资产。"
                textSize = 12f
                setTextColor(CaptureUi.WARNING)
                setPadding(0, dp(6), 0, dp(2))
            })
        }

        val buttonRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(16), 0, 0)
        }
        val dialogRef = arrayOfNulls<AlertDialog>(1)
        val btnCancel = dialogButton(
            ctx = ctx,
            text = "取消",
            textColor = CaptureUi.TEXT_SECONDARY,
            bgColor = CaptureUi.BG_SUBTLE,
            strokeColor = CaptureUi.BORDER,
        ) { dialogRef[0]?.dismiss() }
        val btnPrimary = dialogButton(
            ctx = ctx,
            text = if (missingToAsset) "选择转入账户" else "确认入账",
            textColor = Color.WHITE,
            bgColor = if (missingToAsset) CaptureUi.WARNING else CaptureUi.BRAND,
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
