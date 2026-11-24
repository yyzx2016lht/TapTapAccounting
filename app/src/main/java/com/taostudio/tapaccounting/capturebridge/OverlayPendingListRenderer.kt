package com.taostudio.tapaccounting.capturebridge

import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.taostudio.tapaccounting.R
import com.taostudio.tapaccounting.capture.contract.CaptureSource
import com.taostudio.tapaccounting.capture.contract.LocalBillType
import com.taostudio.tapaccounting.capture.ui.CaptureUi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * 待记列表渲染：细上下文条、单笔/批量模式头、批量卡片行与内联备注绑定。
 *
 * 只做 UI 构造和把用户操作转回 [OverlayPendingCaptureController]，不持有额外状态；
 * 行内备注的防抖同步与失焦归类也在这里收口，避免控制器继续膨胀。
 */
internal class OverlayPendingListRenderer(private val host: OverlayPendingCaptureController) {

    private val ctx get() = host.ctx
    private fun dp(value: Int): Int = host.dp(value)

    private fun smallChipButton(
        text: String,
        textColor: Int,
        bgColor: Int,
        onClick: () -> Unit,
    ): TextView = overlaySmallChipButton(ctx, ::dp, text, textColor, bgColor, onClick)

    // ════════════════════════════════════════════════════════
    //  细上下文条 + 待记/新账模式切换
    // ════════════════════════════════════════════════════════

    fun renderContextBar() {
        val container = host.contextContainer ?: return
        if (host.pendingItems.isEmpty()) {
            container.visibility = View.GONE
            host.hideBatchPanel()
            return
        }
        container.visibility = View.VISIBLE
        val item = host.currentItem()
        host.tvCaptureCount?.text = "待记 ${host.pendingItems.size} 笔"
        val dotColor = when (item?.source) {
            CaptureSource.ALIPAY -> ctx.getColor(R.color.alipay_brand)
            CaptureSource.WECHAT -> ctx.getColor(R.color.wechat_brand)
            else -> ctx.getColor(R.color.brand_primary)
        }
        host.sourceDot?.backgroundTintList = ColorStateList.valueOf(dotColor)
        host.tvCaptureSummary?.text = if (host.mode == OverlayPendingMode.PENDING && item != null) {
            buildString {
                append(item.formattedTime())
                append(" · ")
                append(item.formattedAmount())
                item.merchant?.takeIf { it.isNotBlank() }?.let {
                    append(" · ")
                    append(it.take(10))
                }
            }
        } else {
            "普通记账中"
        }
        updateModeSwitchUi()
    }

    private fun updateModeSwitchUi() {
        styleModeSegment(host.btnModePending, host.mode == OverlayPendingMode.PENDING)
        styleModeSegment(host.btnModeNew, host.mode == OverlayPendingMode.NEW_BILL)
    }

    private fun styleModeSegment(tv: TextView?, selected: Boolean) {
        tv ?: return
        tv.setTextColor(
            if (selected) ctx.getColor(R.color.brand_primary) else ctx.getColor(R.color.text_secondary)
        )
        tv.setBackgroundResource(if (selected) R.drawable.bg_capture_mode_segment else 0)
    }

    fun showContextBarAnimated() {
        val container = host.contextContainer ?: return
        val wasVisible = container.visibility == View.VISIBLE
        renderContextBar()
        if (wasVisible) {
            container.alpha = 1f
            container.translationY = 0f
            return
        }
        container.alpha = 0f
        container.translationY = dp(4).toFloat()
        container.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(180L)
            .setInterpolator(DecelerateInterpolator())
            .start()
    }

    fun animateFormSwap() {
        val views = listOfNotNull(host.amountRow, host.formBody)
        views.forEach { view ->
            view.animate().cancel()
            view.alpha = 0.35f
            view.translationY = dp(5).toFloat()
            view.animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(180L)
                .setInterpolator(DecelerateInterpolator())
                .start()
        }
        host.tvCaptureSummary?.animate()?.cancel()
        host.tvCaptureSummary?.alpha = 0.35f
        host.tvCaptureSummary?.animate()
            ?.alpha(1f)
            ?.setDuration(160L)
            ?.start()
    }

    // ════════════════════════════════════════════════════════
    //  多笔待记速清列表
    // ════════════════════════════════════════════════════════

    fun renderBatchDrawer() {
        host.capturePanel?.removeAllViews()
        host.batchRowViews.clear()
        host.batchCategoryChips.clear()
        if (host.pendingItems.isEmpty()) {
            host.clearPendingContext()
            return
        }

        val totalYuan = host.pendingItems.sumOf { it.amountCents } / 100.0
        val panel = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(2), dp(2), dp(2), dp(2))
        }

        // 顶部标题栏
        val header = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(6))
        }
        val tvTitle = TextView(ctx).apply {
            text = String.format(Locale.CHINA, "待记速清 · %d 笔 (¥%.2f)", host.pendingItems.size, totalYuan)
            textSize = 15.5f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(ctx.getColor(R.color.text_primary))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        header.addView(tvTitle)

        header.addView(
            smallChipButton(
                text = "返回单笔",
                textColor = ctx.getColor(R.color.text_secondary),
                bgColor = ctx.getColor(R.color.surface_card),
            ) {
                host.returnToSinglePendingForm()
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(6)
            }
        )
        header.addView(
            smallChipButton(
                text = "记新账",
                textColor = ctx.getColor(R.color.text_secondary),
                bgColor = ctx.getColor(R.color.surface_card),
            ) {
                host.switchToNewBillMode()
            }
        )
        panel.addView(header)

        val tvSubHint = TextView(ctx).apply {
            text = "写备注会实时匹配本地分类规则；离开输入框会自动归类。没备注的账单保持待归类。"
            textSize = 11.5f
            setTextColor(ctx.getColor(R.color.text_secondary))
            setPadding(0, 0, 0, dp(8))
        }
        host.batchSubHint = tvSubHint
        panel.addView(tvSubHint)

        // 列表滚动区（限高避免撑满全屏）
        val maxScrollHeight = (ctx.resources.displayMetrics.heightPixels * 0.42f).toInt()
        val scroll = object : ScrollView(ctx) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val cappedSpec = MeasureSpec.makeMeasureSpec(maxScrollHeight, MeasureSpec.AT_MOST)
                super.onMeasure(widthMeasureSpec, cappedSpec)
            }
        }.apply {
            isVerticalScrollBarEnabled = true
        }

        val listLayout = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
        }

        val editTexts = mutableListOf<EditText>()
        host.pendingItems.forEachIndexed { idx, item ->
            val itemCard = buildBatchItemRow(idx, item, editTexts)
            host.batchRowViews[item.id] = itemCard
            listLayout.addView(itemCard)
        }

        // 绑定键盘“下一项”连跳
        for (i in editTexts.indices) {
            val currentEt = editTexts[i]
            val nextEt = editTexts.getOrNull(i + 1)
            currentEt.imeOptions = if (nextEt != null) EditorInfo.IME_ACTION_NEXT else EditorInfo.IME_ACTION_DONE
            currentEt.setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_NEXT && nextEt != null) {
                    nextEt.requestFocus()
                    nextEt.setSelection(nextEt.text?.length ?: 0)
                    true
                } else {
                    false
                }
            }
        }

        scroll.addView(listLayout)
        panel.addView(scroll)

        // 底部主操作区：只保留一键入账；缺分类在入账流程里自动兜底。
        val footer = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, 0)
        }

        val categorizedCount = host.pendingItems.count { host.isBatchReadyItem(it) }
        val btnCommitAll = TextView(ctx).apply {
            text = if (host.isBusy) "自动归类中…" else "✓ 全部入账 · ${categorizedCount} 笔"
            textSize = 13.5f
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setPadding(dp(14), dp(11), dp(14), dp(11))
            background = CaptureUi.rippleBg(ctx.getColor(R.color.brand_primary), dp(11))
            isEnabled = !host.isBusy
            setOnClickListener {
                host.commitAllPendingBills()
            }
        }
        host.batchCommitButton = btnCommitAll

        footer.addView(
            btnCommitAll,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        panel.addView(footer)

        host.capturePanel?.addView(panel)
        host.capturePanel?.visibility = View.VISIBLE
        renderContextBar()
    }

    private fun buildBatchItemRow(
        index: Int,
        item: CapturePluginClient.PendingCaptureItem,
        editTexts: MutableList<EditText>,
    ): View {
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = CaptureUi.roundedBg(ctx.getColor(R.color.surface_card), dp(12), dp(1), ctx.getColor(R.color.card_stroke))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                bottomMargin = dp(8)
            }
        }

        val topLine = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val isAlipay = item.source == CaptureSource.ALIPAY
        topLine.addView(TextView(ctx).apply {
            text = item.sourceLabel()
            textSize = 10.5f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(if (isAlipay) ctx.getColor(R.color.alipay_brand) else ctx.getColor(R.color.wechat_brand))
            setPadding(dp(6), dp(2), dp(6), dp(2))
            background = CaptureUi.roundedBg(
                fillColor = if (isAlipay) ctx.getColor(R.color.capture_alipay_soft) else ctx.getColor(R.color.capture_wechat_soft),
                radiusPx = dp(6),
            )
        })

        val assetLabel = item.displayAsset() ?: "账户待选"
        topLine.addView(TextView(ctx).apply {
            text = "  ${item.formattedTime()} · $assetLabel"
            textSize = 12f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(ctx.getColor(R.color.text_secondary))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })

        val isRefund = host.isRefundItem(item)
        val isIncome = item.billType == LocalBillType.TYPE_INCOME
        val amtPrefix = when {
            isIncome || isRefund -> "+"
            host.isTransferItem(item) -> ""
            else -> "-"
        }
        topLine.addView(TextView(ctx).apply {
            text = "$amtPrefix${item.formattedAmount()}"
            textSize = 15f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(if (isIncome || isRefund) ctx.getColor(R.color.income_color) else ctx.getColor(R.color.text_primary))
        })
        card.addView(topLine)

        // 第二行：商户 + 实时可刷新分类胶囊 + 单记/不计
        val midLine = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, dp(6))
        }

        midLine.addView(TextView(ctx).apply {
            text = item.merchant?.takeIf { it.isNotBlank() } ?: "未知商户"
            textSize = 12f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(ctx.getColor(R.color.text_secondary))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })

        fun styleCatBadge(tv: TextView, cat: String?, source: String? = null) {
            stylePendingCategoryChip(
                ctx = ctx,
                dp = ::dp,
                tv = tv,
                categoryName = cat,
                categorySource = source,
                isSplit = item.id in host.splitItemIds,
            )
        }

        val catChip = smallChipButton(
            text = "",
            textColor = ctx.getColor(R.color.income_color),
            bgColor = ctx.getColor(R.color.capture_wechat_soft),
        ) {
            host.editItemFromBatch(index)
        }
        styleCatBadge(catChip, item.categoryName, item.categorySource)
        host.batchCategoryChips[item.id] = catChip
        midLine.addView(
            catChip,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(6)
            }
        )

        midLine.addView(
            smallChipButton(
                text = "详细修改",
                textColor = ctx.getColor(R.color.brand_primary_dark),
                bgColor = ctx.getColor(R.color.brand_primary_soft),
            ) {
                host.editItemFromBatch(index)
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(4)
            }
        )

        if (item.billType == LocalBillType.TYPE_EXPENSE || item.billType == LocalBillType.TYPE_INCOME) {
            midLine.addView(
                smallChipButton(
                    text = "拆分",
                    textColor = ctx.getColor(R.color.brand_primary_dark),
                    bgColor = ctx.getColor(R.color.brand_primary_soft),
                ) {
                    host.editItemFromBatch(index)
                    host.switchSplitBill?.isChecked = true
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = dp(4)
                }
            )
        }

        midLine.addView(
            smallChipButton(
                text = "跳过",
                textColor = ctx.getColor(R.color.danger_color),
                bgColor = ctx.getColor(R.color.expense_soft),
            ) {
                host.ignoreItem(index)
            }
        )
        card.addView(midLine)

        // 第三行：内联备注输入框（输入停止 280ms 后同步插件并实时回刷分类标签）
        val etNote = EditText(ctx).apply {
            setText(item.note.orEmpty())
            hint = "补一句备注，自动归类"
            textSize = 13f
            setTextColor(ctx.getColor(R.color.text_primary))
            setHintTextColor(ctx.getColor(R.color.text_tertiary))
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT
            setPadding(dp(10), dp(7), dp(10), dp(7))
            background = CaptureUi.roundedBg(Color.WHITE, dp(8), dp(1), ctx.getColor(R.color.card_stroke))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    val newNote = s?.toString()?.trim().orEmpty()
                    item.note = newNote.takeIf { it.isNotEmpty() }
                    if (host.pendingDraft != null && host.pendingDraftItemId == item.id) {
                        host.pendingDraft = host.pendingDraft?.copy(remark = newNote)
                    }
                    scheduleNoteSync(item, newNote) { newCat ->
                        styleCatBadge(catChip, newCat)
                    }
                }
            })
            setOnFocusChangeListener { _, hasFocus ->
                if (!hasFocus) autoClassifyPendingItem(item)
            }
        }
        editTexts.add(etNote)
        card.addView(etNote)

        host.batchRowViews[item.id] = card
        return card
    }

    /** 悬浮窗批量行失去焦点/收起键盘后，只在仍缺分类时补一次 AI。 */
    private fun autoClassifyPendingItem(item: CapturePluginClient.PendingCaptureItem) {
        if (host.isBusy || item.id in host.splitItemIds) return
        if (!item.note.isNullOrBlank() && item.categoryName.isNullOrBlank() && !host.isTransferItem(item)) {
            host.scope.launch {
                host.classifyPendingItems(listOf(item), showToast = false)
            }
        }
    }

    private fun scheduleNoteSync(
        item: CapturePluginClient.PendingCaptureItem,
        note: String,
        onCategoryUpdated: (String?) -> Unit,
    ) {
        host.noteSyncJobs[item.id]?.cancel()
        host.noteSyncJobs[item.id] = host.scope.launch {
            delay(280L)
            val cleanNote = note.trim()
            val res = CapturePluginClient.updateCaptureDraft(ctx, item.id, note = cleanNote)
            if (!res.ok) return@launch
            item.note = cleanNote.takeIf { it.isNotEmpty() }
            val previousCategory = item.categoryName.orEmpty()
            if (res.categoryName != item.categoryName) {
                item.categoryName = res.categoryName
                onCategoryUpdated(res.categoryName)
            }
            if (host.pendingDraft != null && host.pendingDraftItemId == item.id) {
                val draftCategory = host.pendingDraft?.categoryName.orEmpty()
                host.pendingDraft = host.pendingDraft?.copy(
                    remark = cleanNote,
                    categoryName = if (draftCategory == previousCategory) {
                        res.categoryName.orEmpty()
                    } else {
                        draftCategory
                    },
                )
            }
        }
    }

    fun styleBatchCategoryChip(tv: TextView, cat: String?, source: String?) {
        stylePendingCategoryChip(ctx, ::dp, tv, cat, source)
    }
}
