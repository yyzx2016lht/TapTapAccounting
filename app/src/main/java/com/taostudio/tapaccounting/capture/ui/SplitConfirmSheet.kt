package com.taostudio.tapaccounting.capture.ui

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.taostudio.tapaccounting.R
import com.taostudio.tapaccounting.capture.bridge.CaptureBridgeClient
import com.taostudio.tapaccounting.capture.data.PaymentCapture
import com.taostudio.tapaccounting.logic.SplitAmounts
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 拆单来源徽标纯函数（便于单测；金额 inferred 标记不受影响）。 */
internal object SplitConfirmSource {
    /** 旧数据 source=null 按手动兜底（用户手加/差额补齐的常见来源）。 */
    fun effectiveSource(source: String?): String =
        source?.takeIf { CaptureBridgeClient.SplitItemSource.normalize(it) != null }
            ?.let { CaptureBridgeClient.SplitItemSource.normalize(it)!! }
            ?: CaptureBridgeClient.SplitItemSource.MANUAL

    /** 来源徽标文案；与 [CaptureBridgeClient.SplitItemSource.label] 对齐。 */
    fun sourceLabel(source: String?): String =
        CaptureBridgeClient.SplitItemSource.label(source) ?: "手动"
}

/**
 * 插件里的拆分确认页（activity 用底部 Dialog，气泡用同内容的 overlay 卡片）。
 *
 * 只做展示与“补差额调整”，不写账；用户点“确认入账”后才回调 [onConfirm]。
 * 取消/关闭只关闭页面，待记仍是 PENDING。
 */
internal object SplitConfirmSheet {

    fun show(
        activity: Activity,
        capture: PaymentCapture,
        preview: CaptureBridgeClient.SplitPreviewResult,
        onEdit: () -> Unit,
        onConfirm: (List<CaptureBridgeClient.SplitItem>) -> Unit,
    ) {
        var dialog: Dialog? = null
        val content = Content(
            context = activity,
            capture = capture,
            preview = preview,
            onCancel = { dialog?.dismiss() },
            onEdit = {
                dialog?.dismiss()
                onEdit()
            },
            onConfirm = { items ->
                dialog?.dismiss()
                onConfirm(items)
            },
        )
        val sheet = Dialog(activity, R.style.Theme_TapAccounting_Transparent).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            val container = FrameLayout(activity).apply {
                setBackgroundColor(Color.TRANSPARENT)
                setOnClickListener { dialog?.dismiss() }
            }
            container.addView(
                content.view,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM,
                ),
            )
            content.view.setOnClickListener { }
            setContentView(container)
            setCanceledOnTouchOutside(true)
        }
        dialog = sheet
        sheet.setOnDismissListener { }
        sheet.show()
        sheet.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            setGravity(Gravity.BOTTOM)
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(0.42f)
        }
    }

    /** 供气泡 overlay 复用；调用方负责把 view 放进自己的 WindowManager。 */
    fun buildOverlayContent(
        context: Context,
        capture: PaymentCapture,
        preview: CaptureBridgeClient.SplitPreviewResult,
        onCancel: () -> Unit,
        onEdit: () -> Unit,
        onConfirm: (List<CaptureBridgeClient.SplitItem>) -> Unit,
        onDraftChanged: ((List<CaptureBridgeClient.SplitItem>) -> Unit)? = null,
    ): View = Content(
        context = context,
        capture = capture,
        preview = preview,
        onCancel = onCancel,
        onEdit = onEdit,
        onConfirm = onConfirm,
        onDraftChanged = onDraftChanged,
    ).view

    private class Content(
        private val context: Context,
        private val capture: PaymentCapture,
        preview: CaptureBridgeClient.SplitPreviewResult,
        private val onCancel: () -> Unit,
        private val onEdit: () -> Unit,
        private val onConfirm: (List<CaptureBridgeClient.SplitItem>) -> Unit,
        private val onDraftChanged: ((List<CaptureBridgeClient.SplitItem>) -> Unit)? = null,
    ) {
        private val items = preview.items.toMutableList()
        private val totalCents = preview.totalCents
        private val fallbackCategory = preview.fallbackCategoryName
        private var diffCents = preview.diffCents

        private val listContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        private val summaryText = TextView(context)
        private val hintText = TextView(context)
        private val adjustButton = sheetButton("补差额调整", CaptureUi.brand(context), CaptureUi.brandSoft(context), CaptureUi.brandBorder(context))
        private val confirmButton = sheetButton("确认入账", CaptureUi.onBrand(context), CaptureUi.brand(context), Color.TRANSPARENT)

        val view: LinearLayout = build()

        private fun build(): LinearLayout {
            val root = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(18), dp(10), dp(18), dp(16))
                background = CaptureUi.roundedBg(CaptureUi.bgSurface(context), dp(22), dp(1), CaptureUi.border(context))
            }
            root.addView(View(context).apply {
                setBackgroundColor(CaptureUi.border(context))
                layoutParams = LinearLayout.LayoutParams(dp(38), dp(4)).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    topMargin = dp(2)
                    bottomMargin = dp(12)
                }
            })

            val header = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            header.addView(TextView(context).apply {
                text = "拆分记账 · ${formatCents(capture.amountCents)}"
                textSize = 17f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(CaptureUi.textPrimary(context))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            header.addView(CaptureUi.iconButton(
                context = context,
                res = R.drawable.ic_close,
                tint = CaptureUi.textMuted(context),
                sizeDp = 36,
                iconDp = 18,
                contentDescription = "关闭",
            ) { onCancel() })
            root.addView(header)

            root.addView(TextView(context).apply {
                text = buildSubtitle()
                textSize = 11.5f
                setTextColor(CaptureUi.textMuted(context))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(3), 0, dp(10))
            })

            val listScroll = ScrollView(context).apply {
                isFillViewport = false
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    if (items.size > 5) dp(250) else ViewGroup.LayoutParams.WRAP_CONTENT,
                )
                addView(listContainer)
            }
            root.addView(listScroll)

            summaryText.textSize = 12.5f
            summaryText.setPadding(0, dp(10), 0, 0)
            root.addView(summaryText)

            hintText.textSize = 12f
            hintText.setTextColor(CaptureUi.warning(context))
            hintText.setPadding(0, dp(6), 0, 0)
            root.addView(hintText)

            val adjustRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(10), 0, 0)
            }
            adjustRow.addView(
                adjustButton,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(8)
                },
            )
            adjustRow.addView(
                sheetButton("去 App 细调", CaptureUi.textSecondary(context), CaptureUi.bgSubtle(context)) { onEdit() },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.7f),
            )
            root.addView(adjustRow)

            val footer = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(12), 0, 0)
            }
            footer.addView(
                sheetButton("取消", CaptureUi.textSecondary(context), CaptureUi.bgSubtle(context)) { onCancel() },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.8f).apply {
                    marginEnd = dp(8)
                },
            )
            footer.addView(
                confirmButton,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.4f),
            )
            root.addView(footer)

            adjustButton.setOnClickListener {
                if (diffCents > 0L) {
                    addDifferenceAdjustment()
                } else if (diffCents < 0L) {
                    applyProportionalDiscount()
                }
            }
            confirmButton.setOnClickListener {
                val blockReason = commitBlockReason()
                if (blockReason != null) {
                    Toast.makeText(context, blockReason, Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                onConfirm(activeItems())
            }
            render()
            return root
        }

        private fun activeItems(): List<CaptureBridgeClient.SplitItem> =
            items.filter { it.amountCents > 0L }

        private fun buildSubtitle(): String = buildString {
            capture.merchant?.takeIf { it.isNotBlank() }?.let { append(it) }
            if (isNotEmpty()) append(" · ")
            append(SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(capture.paidAt)))
            capture.assetName?.takeIf { it.isNotBlank() }?.let { append(" · ").append(it) }
        }

        private fun render() {
            listContainer.removeAllViews()
            items.forEach { item ->
                listContainer.addView(buildItemRow(item))
            }
            val active = activeItems()
            val zeroCount = items.size - active.size
            val sum = active.sumOf { it.amountCents }
            val diff = totalCents - sum
            diffCents = diff
            val missingCount = active.count { it.categoryName.isNullOrBlank() }

            summaryText.text = buildString {
                append("合计 ").append(formatCents(sum))
                append(" / 付款 ").append(formatCents(totalCents))
                append(" · ")
                if (zeroCount > 0) {
                    append(active.size).append(" 笔有效（").append(zeroCount).append(" 项 ¥0.00 入账忽略）")
                } else {
                    append(items.size).append(" 项")
                }
            }
            summaryText.setTextColor(CaptureUi.textSecondary(context))

            val adjustCategoryLabel = fallbackCategory ?: "其他"
            when {
                active.isEmpty() -> {
                    hintText.text = "没有金额大于 ¥0.00 的明细，请点“去 App 细调”补填金额"
                    hintText.setTextColor(CaptureUi.danger(context))
                    hintText.visibility = View.VISIBLE
                }

                diff > 0L && missingCount > 0 -> {
                    hintText.text = "还差 ${formatCents(diff)}，可补一笔“$adjustCategoryLabel”；另有 $missingCount 项未归类"
                    hintText.setTextColor(CaptureUi.warning(context))
                    hintText.visibility = View.VISIBLE
                }

                diff > 0L -> {
                    hintText.text = "还差 ${formatCents(diff)}：可补一笔“$adjustCategoryLabel”，或点“去 App 细调”"
                    hintText.setTextColor(CaptureUi.warning(context))
                    hintText.visibility = View.VISIBLE
                }

                diff < 0L -> {
                    hintText.text = "明细合计超出实付 ${formatCents(-diff)}，可按比例分摊优惠，或点“去 App 细调”手动改价"
                    hintText.setTextColor(CaptureUi.danger(context))
                    hintText.visibility = View.VISIBLE
                }

                missingCount > 0 -> {
                    hintText.text = "有 $missingCount 项未归类，请点“去 App 细调”或先配置 AI/规则"
                    hintText.setTextColor(CaptureUi.warning(context))
                    hintText.visibility = View.VISIBLE
                }

                zeroCount > 0 -> {
                    hintText.text = "有 $zeroCount 项为 ¥0.00（未自动分类），直接入账将忽略；如需改价请点“去 App 细调”"
                    hintText.setTextColor(CaptureUi.textSecondary(context))
                    hintText.visibility = View.VISIBLE
                }

                else -> {
                    hintText.visibility = View.GONE
                }
            }

            when {
                diff > 0L -> {
                    adjustButton.visibility = View.VISIBLE
                    adjustButton.text = if (fallbackCategory != null) {
                        "补差额调整（$fallbackCategory）"
                    } else {
                        "补差额调整"
                    }
                    adjustButton.setTextColor(CaptureUi.brand(context))
                    adjustButton.background = CaptureUi.rippleBg(
                        CaptureUi.brandSoft(context),
                        dp(11),
                        dp(1),
                        CaptureUi.brandBorder(context),
                    )
                }

                diff < 0L && active.isNotEmpty() -> {
                    adjustButton.visibility = View.VISIBLE
                    adjustButton.text = "按比例分摊优惠 (-${formatCents(-diff)})"
                    adjustButton.setTextColor(CaptureUi.warning(context))
                    adjustButton.background = CaptureUi.rippleBg(
                        CaptureUi.warningSoft(context),
                        dp(11),
                        dp(1),
                        CaptureUi.warningBorder(context),
                    )
                }

                else -> {
                    adjustButton.visibility = View.GONE
                }
            }

            confirmButton.text = "确认入账 ${active.size} 笔"
            val ready = commitBlockReason() == null
            confirmButton.isEnabled = true
            confirmButton.alpha = if (ready) 1f else 0.65f
        }

        private fun sourceBadge(source: String?): View {
            val label = SplitConfirmSource.sourceLabel(source)
            val normalized = SplitConfirmSource.effectiveSource(source)
            val (textColor, bgColor, strokeColor) = when (normalized) {
                CaptureBridgeClient.SplitItemSource.AI ->
                    Triple(CaptureUi.brand(context), CaptureUi.brandSoft(context), CaptureUi.brandBorder(context))
                CaptureBridgeClient.SplitItemSource.RULE ->
                    Triple(CaptureUi.warning(context), CaptureUi.warningSoft(context), CaptureUi.warningBorder(context))
                else ->
                    Triple(CaptureUi.textSecondary(context), CaptureUi.bgSubtle(context), CaptureUi.border(context))
            }
            return TextView(context).apply {
                text = label
                textSize = 10.5f
                setTypeface(typeface, Typeface.BOLD)
                gravity = Gravity.CENTER
                setTextColor(textColor)
                setPadding(dp(6), dp(2), dp(6), dp(2))
                background = CaptureUi.roundedBg(bgColor, dp(8), dp(1), strokeColor)
            }
        }

        private fun buildItemRow(item: CaptureBridgeClient.SplitItem): View {
            val isZero = item.amountCents <= 0L
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(7), 0, dp(7))
            }
            val left = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            left.addView(TextView(context).apply {
                text = item.name
                textSize = 14f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(if (isZero) CaptureUi.textMuted(context) else CaptureUi.textPrimary(context))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            val categoryRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(1), 0, 0)
            }
            categoryRow.addView(TextView(context).apply {
                text = when {
                    isZero -> "0元 · 入账忽略"
                    !item.categoryName.isNullOrBlank() -> item.categoryName
                    else -> "待分类"
                }
                textSize = 11.5f
                setTextColor(
                    when {
                        isZero -> CaptureUi.textMuted(context)
                        item.categoryName.isNullOrBlank() -> CaptureUi.warning(context)
                        else -> CaptureUi.textMuted(context)
                    }
                )
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { marginEnd = dp(6) }
            })
            if (!isZero) {
                categoryRow.addView(sourceBadge(item.source))
            }
            left.addView(categoryRow)
            row.addView(left)

            row.addView(TextView(context).apply {
                text = buildString {
                    append(formatCents(item.amountCents))
                    if (item.inferred) append(" · 按差额")
                }
                textSize = 14.5f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(
                    when {
                        isZero -> CaptureUi.textMuted(context)
                        item.inferred -> CaptureUi.warning(context)
                        else -> CaptureUi.textPrimary(context)
                    }
                )
                gravity = Gravity.END
            })
            return row
        }

        private fun addDifferenceAdjustment() {
            if (diffCents <= 0L) return
            val category = fallbackCategory
            if (category.isNullOrBlank()) {
                Toast.makeText(context, "敲敲记账没有“其他”分类，请点“改”或先建分类", Toast.LENGTH_SHORT).show()
                return
            }
            items.add(
                CaptureBridgeClient.SplitItem(
                    name = "补差额调整",
                    amountCents = diffCents,
                    categoryName = category,
                    inferred = false,
                    source = CaptureBridgeClient.SplitItemSource.MANUAL,
                )
            )
            render()
            notifyDraftChanged()
        }

        private fun applyProportionalDiscount() {
            if (diffCents >= 0L) return
            val adjusted = SplitAmounts.applyDiscountProportionallyIgnoringZero(
                items = items.map {
                    SplitAmounts.Item(name = it.name, amountCents = it.amountCents, inferred = it.inferred)
                },
                targetTotalCents = totalCents,
            )
            if (adjusted == null) {
                Toast.makeText(context, "当前明细无法按比例分摊，请点“去 App 细调”", Toast.LENGTH_SHORT).show()
                return
            }
            for (i in items.indices) {
                items[i] = items[i].copy(amountCents = adjusted[i].amountCents)
            }
            render()
            notifyDraftChanged()
        }

        /** 用户在确认页改动明细后，把最新列表交给调用方落盘（气泡→草稿保护）。 */
        private fun notifyDraftChanged() {
            onDraftChanged?.invoke(items.toList())
        }

        private fun commitBlockReason(): String? {
            val active = activeItems()
            if (active.isEmpty()) return "没有金额大于 ¥0.00 的明细，请点“去 App 细调”补填金额"
            val sum = active.sumOf { it.amountCents }
            val diff = totalCents - sum
            if (diff < 0L) {
                return "明细合计超出实付 ${formatCents(-diff)}，请按比例分摊优惠或点“去 App 细调”手动改价"
            }
            if (diff > 0L) {
                return "明细合计还差 ${formatCents(diff)}，请补差额调整或点“去 App 细调”"
            }
            val missingCount = active.count { it.categoryName.isNullOrBlank() }
            if (missingCount > 0) {
                return "有 $missingCount 项未归类，请点“去 App 细调”选择分类"
            }
            return null
        }

        private fun sheetButton(
            text: String,
            textColor: Int,
            bgColor: Int,
            strokeColor: Int = CaptureUi.border(context),
            onClick: (() -> Unit)? = null,
        ): TextView = TextView(context).apply {
            this.text = text
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(textColor)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = CaptureUi.rippleBg(bgColor, dp(11), dp(1), strokeColor)
            setOnClickListener { onClick?.invoke() }
        }

        private fun formatCents(cents: Long?): String =
            if (cents == null) "¥0.00" else "¥" + String.format(Locale.CHINA, "%.2f", cents / 100.0)

        private fun dp(value: Int): Int =
            (value * context.resources.displayMetrics.density + 0.5f).toInt()
    }
}
