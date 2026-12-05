package com.taostudio.tapaccounting.capturebridge

import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.taostudio.tapaccounting.ImagePickerActivity
import com.taostudio.tapaccounting.R
import com.taostudio.tapaccounting.Utils
import com.taostudio.tapaccounting.capture.bridge.CaptureBridgeClient
import com.taostudio.tapaccounting.capture.bridge.RuleLearningManager
import com.taostudio.tapaccounting.capture.contract.LocalBillType
import com.taostudio.tapaccounting.logic.SplitAmounts
import com.taostudio.tapaccounting.ui.dialog.OverlayDialogs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.UUID
import kotlin.math.roundToLong

internal typealias OverlayParsedSplitItem = OverlayPendingCaptureController.ParsedSplitItem

/** 拆分预览纯规则：降级判断、配平状态、确认前校验与错误文案（便于 JVM 单测）。 */
internal enum class OverlaySplitBalance { BALANCED, SHORT, OVER }

internal object OverlaySplitPreviewRules {

    /** 拆出只有 1 条且金额相等时平滑降级为单笔。 */
    fun isSingleItemDegrade(itemCount: Int, singleAmountCents: Long, totalCents: Long): Boolean =
        itemCount == 1 && singleAmountCents == totalCents

    fun balance(sumCents: Long, totalCents: Long): OverlaySplitBalance = when {
        sumCents == totalCents -> OverlaySplitBalance.BALANCED
        sumCents < totalCents -> OverlaySplitBalance.SHORT
        else -> OverlaySplitBalance.OVER
    }

    /** 返回 null 表示可以入账，否则返回与原来完全一致的 Toast 文案。 */
    fun validateForCommit(items: List<OverlayParsedSplitItem>, totalCents: Long): String? {
        val curSum = items.sumOf { it.amountCents }
        val diff = totalCents - curSum
        if (diff > 0L) {
            return "金额未配平，还差 ¥${String.format(Locale.CHINA, "%.2f", diff / 100.0)}，可点击「补差额调整项」"
        }
        if (diff < 0L) {
            return "金额超出付款 ¥${String.format(Locale.CHINA, "%.2f", -diff / 100.0)}，禁止保存"
        }
        if (items.any { it.amountCents <= 0L }) return "所有明细金额必须大于 0"
        if (items.any { it.name.isBlank() }) return "请补齐所有明细的名称"
        if (items.any { it.categoryName.isNullOrBlank() }) return "有条目缺少分类，请先选择分类"
        return null
    }

    fun humanizeError(error: String?, message: String?): String {
        val code = error?.trim().orEmpty()
        val fallback = message?.trim().orEmpty()
        return when {
            code == "split_empty" -> fallback.ifEmpty { "没从备注里拆出条目，请补充明细和金额" }
            code == "split_total_exceeds" -> fallback.ifEmpty { "明细合计超过付款，请改备注" }
            code == "split_total_mismatch" -> fallback.ifEmpty { "拆分合计与付款不一致，请重新确认" }
            code == "split_amount_missing" -> fallback.ifEmpty { "有多项缺金额，请补金额或改备注" }
            code == "split_amount_invalid" -> fallback.ifEmpty { "有条目金额无效，请改备注" }
            code == "split_unsupported_type" -> fallback.ifEmpty { "转账/还款/退款不支持文字拆分" }
            code == "ai_not_configured" -> fallback.ifEmpty { "请先在敲敲记账设置中配置 AI API Key" }
            code == "ai_timeout" -> fallback.ifEmpty { "AI 拆分超时，请重试或改备注" }
            code == "split_ai_failed" -> fallback.ifEmpty { "AI 拆分失败，请检查 AI 设置或改备注" }
            code == "missing_category" -> fallback.ifEmpty { "有条目缺少分类，请先选择分类" }
            code.startsWith("category_not_found") -> fallback.ifEmpty { "分类在敲敲记账中不存在" }
            else -> fallback.ifEmpty { code }
        }
    }
}

/**
 * 拆分记账 / 关联退款 / 图片拆单的编辑面。
 *
 * 负责开关联动、AI 拆单预览、分类/账户书架选择与拆分结果浮层；
 * 单一表单的状态仍由 [OverlayPendingCaptureController] 持有。
 */
internal class OverlayPendingEditSheetController(private val host: OverlayPendingCaptureController) {

    private val ctx get() = host.ctx
    private fun dp(value: Int): Int = host.dp(value)

    private fun smallChipButton(
        text: String,
        textColor: Int,
        bgColor: Int,
        onClick: () -> Unit,
    ): TextView = overlaySmallChipButton(ctx, ::dp, text, textColor, bgColor, onClick)

    fun onRefundToggleChanged(isChecked: Boolean) {
        val item = host.currentItem()
        if (!isChecked) {
            host.formController.clearRefundSource()
            host.btnSplitPreview?.visibility = View.GONE
            return
        }
        if (item == null) {
            host.switchSplitBill?.isChecked = false
            return
        }
        OverlayDialogs.showRefundBillPickerDialog(
            ctx = ctx,
            afterTimeMillis = System.currentTimeMillis() - 180L * 24 * 60 * 60 * 1000,
            onConfirm = { bill ->
                host.formController.applyRefundSource(bill)
                // 与待记页一致：待记项账本跟随原支出账单。
                val target = host.currentItem()
                if (target != null) {
                    val resolved = com.taostudio.tapaccounting.BookAccountManager
                        .resolveWritableBook(ctx, bill.bookName)
                    host.scope.launch {
                        withContext(Dispatchers.IO) {
                            runCatching {
                                com.taostudio.tapaccounting.capture.CaptureApp.from(ctx)
                                    .repository.updateBookName(target.id, resolved)
                            }
                        }
                    }
                }
            },
            onDismiss = {
                // 不关联就按普通收入走：开关回到未选，分类行保持可见。
                if (host.switchSplitBill?.isChecked == true) host.switchSplitBill?.isChecked = false
            },
        )
    }

    fun onSplitToggleChanged(isChecked: Boolean) {
        val item = host.currentItem()
        if (isChecked && item == null) {
            // 没有绑定待记项时无法拆分：不进入拆分模式，避免保存键被拆分拦截后无事可做。
            host.isSplitMode = false
            if (host.switchSplitBill?.isChecked == true) host.switchSplitBill?.isChecked = false
            return
        }
        host.isSplitMode = isChecked
        if (item == null) return
        if (isChecked) {
            host.splitItemIds.add(item.id)
        } else {
            host.splitItemIds.remove(item.id)
        }

        if (isChecked) {
            host.btnSplitPreview?.visibility = View.VISIBLE
            host.btnSave?.text = "拆分记账"
            host.previousCategoryText = host.tvCategory?.text?.toString()
            host.tvCategory?.text = "逐条分类"
            host.tvCategorySourceBadge?.visibility = View.GONE
            host.etRemark?.hint = "必填：输入明细，如「可乐 3 元，西瓜 15 元」"
            updateSplitSaveGuard()
        } else {
            host.btnSplitPreview?.visibility = View.GONE
            host.btnSave?.text = ctx.getString(R.string.save_and_record)
            val restoredCat = item.categoryName?.takeIf { it.isNotBlank() }
                ?: host.previousCategoryText?.takeIf { it.isNotBlank() && it != "逐条分类" }
                ?: ctx.getString(R.string.select_category)
            host.tvCategory?.text = restoredCat
            host.formController.applyCategoryName(
                categoryName = item.categoryName.orEmpty(),
                source = item.categorySource,
                ruleId = item.categoryRuleId,
            )
            host.etRemark?.hint = ctx.getString(R.string.hint_remark)
            host.formController.updateSaveButtonState()
        }
    }

    fun updateSplitSaveGuard() {
        if (!host.isSplitMode) return
        val note = host.etRemark?.text?.toString()?.trim().orEmpty()
        if (note.isEmpty()) {
            host.btnSave?.isEnabled = false
            host.btnSave?.alpha = 0.45f
            host.tvSaveDisabledHint?.visibility = View.VISIBLE
            host.tvSaveDisabledHint?.text = "开启拆分需填写明细备注"
        } else {
            host.btnSave?.isEnabled = true
            host.btnSave?.alpha = 1.0f
            host.tvSaveDisabledHint?.visibility = View.GONE
        }
    }

    /** 拆分模式下点分类行：提示将逐条设置；有备注直接进预览。 */
    fun onCategoryClickedWhileSplit() {
        Utils.toast(ctx, "已开启拆分记账，分类将在拆单预览中逐条设置")
        val note = host.etRemark?.text?.toString()?.trim().orEmpty()
        if (note.isNotBlank()) {
            triggerSplitPreview()
        } else {
            host.etRemark?.requestFocus()
        }
    }

    fun triggerSplitPreview() {
        if (host.isBusy) return
        val item = host.currentItem() ?: return
        val amountStr = host.etAmount?.text?.toString()?.trim().orEmpty()
        val money = amountStr.toDoubleOrNull() ?: (item.amountCents / 100.0)
        val totalCents = (money * 100.0).roundToLong()
        if (totalCents <= 0L) {
            Utils.toast(ctx, "付款金额无效，无法拆分")
            host.etAmount?.requestFocus()
            return
        }
        val note = host.etRemark?.text?.toString()?.trim().orEmpty()
        if (note.isEmpty()) {
            Utils.toast(ctx, "备注为必填，请输入待拆分的明细或账单内容")
            host.etRemark?.requestFocus()
            return
        }
        val billType = item.billType ?: LocalBillType.TYPE_EXPENSE
        if (billType != LocalBillType.TYPE_EXPENSE && billType != LocalBillType.TYPE_INCOME) {
            Utils.toast(ctx, "转账/还款/退款不支持文字拆分")
            return
        }
        host.btnSplitPreview?.text = "拆分中…"
        host.btnSplitPreview?.isEnabled = false
        host.isBusy = true
        host.scope.launch {
            try {
                val payload = JSONObject().apply {
                    put("captureId", item.id)
                    put("note", note)
                    put("totalCents", totalCents)
                    put("billType", billType)
                }
                val previewJson = withContext(Dispatchers.IO) {
                    CaptureImportService.previewSplit(ctx, payload)
                }
                if (!previewJson.optBoolean("ok", false)) {
                    val err = previewJson.optString("error", "split_failed")
                    val msg = previewJson.optString("message", "AI 拆分失败，请改备注")
                    Utils.toast(ctx, OverlaySplitPreviewRules.humanizeError(err, msg))
                    return@launch
                }

                val itemsArr = previewJson.optJSONArray("items") ?: JSONArray()
                val parsedItems = mutableListOf<OverlayParsedSplitItem>()
                for (i in 0 until itemsArr.length()) {
                    val obj = itemsArr.optJSONObject(i) ?: continue
                    val name = obj.optString("name", "").trim()
                    val cents = obj.optLong("amountCents", 0L)
                    val cat = obj.optString("categoryName", "").trim().takeIf { it.isNotEmpty() }
                    val inferred = obj.optBoolean("inferred", false)
                    if (name.isNotEmpty()) {
                        parsedItems.add(OverlayParsedSplitItem(name, cents, cat, inferred))
                    }
                }

                if (parsedItems.isEmpty()) {
                    Utils.toast(ctx, "未能从备注中识别出明细条目，请改备注")
                    return@launch
                }

                // 若拆出只有 1 条且金额相等则平滑降级为单笔
                if (OverlaySplitPreviewRules.isSingleItemDegrade(
                        parsedItems.size,
                        parsedItems[0].amountCents,
                        totalCents,
                    )
                ) {
                    host.switchSplitBill?.isChecked = false
                    val single = parsedItems[0]
                    host.etRemark?.setText(single.name)
                    if (!single.categoryName.isNullOrBlank()) {
                        host.formController.applyCategoryName(single.categoryName, "AI", null)
                        item.categoryName = single.categoryName
                    }
                    host.splitItemIds.remove(item.id)
                    Utils.toast(ctx, "识别为单笔消费，已自动转为普通记账")
                    return@launch
                }

                val fallbackCategory = previewJson.optString("fallbackCategoryName", "其他")
                    .takeUnless { it.isBlank() || it == "null" } ?: "其他"

                showSplitPreviewDialog(item, totalCents, parsedItems, fallbackCategory)
            } catch (e: Exception) {
                Utils.toast(ctx, "拆分异常：${e.message ?: e.javaClass.simpleName}")
            } finally {
                host.btnSplitPreview?.text = "拆单预览"
                host.btnSplitPreview?.isEnabled = true
                host.isBusy = false
            }
        }
    }

    /** 图片拆单：选择图片，把当前待记拆成多条明细。 */
    fun startImageSplitFromPicker() {
        if (host.mode != OverlayPendingMode.PENDING || host.isBusy) return
        if (host.switchSplitBill?.isChecked != true) host.switchSplitBill?.isChecked = true
        host.onPickerWindowVisibility(true)
        ImagePickerActivity.launch(
            context = ctx,
            maxItems = 5,
            onPicked = { uris ->
                host.onPickerWindowVisibility(false)
                splitCurrentItemWithImages(uris)
            },
            onCancelled = {
                host.onPickerWindowVisibility(false)
                Utils.toast(ctx, "已取消选图，待记仍保留")
            },
        )
    }

    /** 截图/选图统一入口：按图片识别明细，再走现有拆单确认面板。 */
    fun splitCurrentItemWithImages(uris: List<Uri>) {
        if (host.mode != OverlayPendingMode.PENDING || host.isBusy) return
        if (uris.isEmpty()) return
        val item = host.currentItem() ?: return
        val amountStr = host.etAmount?.text?.toString()?.trim().orEmpty()
        val money = amountStr.toDoubleOrNull() ?: (item.amountCents / 100.0)
        val totalCents = (money * 100.0).roundToLong()
        if (totalCents <= 0L) {
            Utils.toast(ctx, "付款金额无效，无法拆分")
            host.etAmount?.requestFocus()
            return
        }
        val billType = item.billType ?: LocalBillType.TYPE_EXPENSE
        if (billType != LocalBillType.TYPE_EXPENSE && billType != LocalBillType.TYPE_INCOME) {
            Utils.toast(ctx, "转账/还款/退款不支持图片拆分")
            return
        }
        if (host.switchSplitBill?.isChecked != true) host.switchSplitBill?.isChecked = true

        host.btnSplitPreview?.text = "识别中…"
        host.btnSplitPreview?.isEnabled = false
        host.isBusy = true
        host.scope.launch {
            try {
                val preview = withContext(Dispatchers.IO) {
                    CaptureBridgeClient(ctx).previewImageSplitMulti(
                        captureId = item.id,
                        totalCents = totalCents,
                        billType = billType,
                        imageUris = uris,
                    )
                }
                if (!preview.ok) {
                    Utils.toast(ctx, OverlaySplitPreviewRules.humanizeError(preview.error, preview.message))
                    return@launch
                }
                val parsedItems = preview.items.map {
                    OverlayParsedSplitItem(it.name, it.amountCents, it.categoryName, it.inferred)
                }.toMutableList()
                if (parsedItems.isEmpty()) {
                    Utils.toast(ctx, "未能从图片识别出明细条目，请换一张图")
                    return@launch
                }
                if (OverlaySplitPreviewRules.isSingleItemDegrade(
                        parsedItems.size,
                        parsedItems[0].amountCents,
                        totalCents,
                    )
                ) {
                    host.switchSplitBill?.isChecked = false
                    val single = parsedItems[0]
                    host.etRemark?.setText(single.name)
                    if (!single.categoryName.isNullOrBlank()) {
                        host.formController.applyCategoryName(single.categoryName, "AI", null)
                        item.categoryName = single.categoryName
                    }
                    host.splitItemIds.remove(item.id)
                    Utils.toast(ctx, "识别为单笔消费，已自动转为普通记账")
                    return@launch
                }
                val fallbackCategory = preview.fallbackCategoryName
                    ?.takeUnless { it.isBlank() || it == "null" } ?: "其他"
                showSplitPreviewDialog(item, totalCents, parsedItems, fallbackCategory)
            } catch (e: Exception) {
                Utils.toast(ctx, "图片拆分异常：${e.message ?: e.javaClass.simpleName}")
            } finally {
                host.btnSplitPreview?.text = "拆单预览"
                host.btnSplitPreview?.isEnabled = true
                host.isBusy = false
            }
        }
    }

    private fun showSplitPreviewDialog(
        item: CapturePluginClient.PendingCaptureItem,
        totalCents: Long,
        items: MutableList<OverlayParsedSplitItem>,
        fallbackCategory: String,
    ) {
        val dialogView = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = com.taostudio.tapaccounting.capture.ui.CaptureUi.roundedBg(
                Color.WHITE,
                dp(18),
                dp(1),
                ctx.getColor(R.color.card_stroke),
            )
        }

        val header = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(6))
        }
        val titleText = TextView(ctx).apply {
            text = "拆分记账预览"
            textSize = 16f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(ctx.getColor(R.color.text_primary))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        header.addView(titleText)
        dialogView.addView(header)

        val tvSub = TextView(ctx).apply {
            text = "${item.sourceLabel()} · 应付总额: ¥${String.format(Locale.CHINA, "%.2f", totalCents / 100.0)}"
            textSize = 12f
            setTextColor(ctx.getColor(R.color.text_secondary))
            setPadding(0, 0, 0, dp(8))
        }
        dialogView.addView(tvSub)

        val maxScrollHeight = (ctx.resources.displayMetrics.heightPixels * 0.40f).toInt()
        val scroll = object : ScrollView(ctx) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val capped = MeasureSpec.makeMeasureSpec(maxScrollHeight, MeasureSpec.AT_MOST)
                super.onMeasure(widthMeasureSpec, capped)
            }
        }
        val itemsContainer = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
        }
        scroll.addView(itemsContainer)
        dialogView.addView(scroll)

        val summaryText = TextView(ctx).apply {
            textSize = 12.5f
            setPadding(0, dp(8), 0, dp(4))
        }
        dialogView.addView(summaryText)

        val actionsRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, dp(6))
        }
        var btnAddAdjustment: View? = null
        var btnApplyDiscount: TextView? = null

        val footer = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, 0)
        }
        val btnCancelDialog = smallChipButton("改备注", ctx.getColor(R.color.text_secondary), ctx.getColor(R.color.surface_card)) {}
        btnCancelDialog.textSize = 13f
        btnCancelDialog.setPadding(dp(14), dp(10), dp(14), dp(10))

        val btnConfirm = TextView(ctx).apply {
            text = "确认入账"
            textSize = 13.5f
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            background = com.taostudio.tapaccounting.capture.ui.CaptureUi.rippleBg(
                ctx.getColor(R.color.brand_primary),
                dp(10),
            )
        }
        footer.addView(btnCancelDialog, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.8f).apply { marginEnd = dp(8) })
        footer.addView(btnConfirm, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.4f))
        dialogView.addView(footer)

        lateinit var updateSummary: () -> Unit
        lateinit var renderItems: () -> Unit

        updateSummary = {
            val activeItems = items.filter { it.amountCents > 0L }
            val zeroCount = items.size - activeItems.size
            val zeroSuffix = if (zeroCount > 0) " · 含 ${zeroCount} 项 ¥0.00（入账忽略）" else ""
            val curSum = activeItems.sumOf { it.amountCents }
            val diff = totalCents - curSum
            btnAddAdjustment?.visibility = if (diff > 0L) View.VISIBLE else View.GONE
            btnApplyDiscount?.visibility = if (diff < 0L && activeItems.isNotEmpty()) View.VISIBLE else View.GONE
            if (diff < 0L) {
                btnApplyDiscount?.text = String.format(Locale.CHINA, "按比例分摊优惠 (-¥%.2f)", -diff / 100.0)
            }
            val sumYuan = curSum / 100.0
            val totalYuan = totalCents / 100.0
            val diffYuan = Math.abs(diff) / 100.0

            when (OverlaySplitPreviewRules.balance(curSum, totalCents)) {
                OverlaySplitBalance.BALANCED -> {
                    summaryText.text = String.format(Locale.CHINA, "已拆合计 ¥%.2f / 付款 ¥%.2f (已配平)%s", sumYuan, totalYuan, zeroSuffix)
                    summaryText.setTextColor(ctx.getColor(R.color.income_color))
                    btnConfirm.alpha = if (activeItems.isNotEmpty()) 1.0f else 0.5f
                }
                OverlaySplitBalance.SHORT -> {
                    summaryText.text = String.format(Locale.CHINA, "已拆合计 ¥%.2f / 付款 ¥%.2f (还差 ¥%.2f)%s", sumYuan, totalYuan, diffYuan, zeroSuffix)
                    summaryText.setTextColor(ctx.getColor(R.color.warning_color))
                    btnConfirm.alpha = 0.5f
                }
                OverlaySplitBalance.OVER -> {
                    summaryText.text = String.format(Locale.CHINA, "已拆合计 ¥%.2f / 付款 ¥%.2f (超出 ¥%.2f)%s", sumYuan, totalYuan, diffYuan, zeroSuffix)
                    summaryText.setTextColor(ctx.getColor(R.color.danger_color))
                    btnConfirm.alpha = 0.5f
                }
            }
            btnConfirm.text = "确认入账 (${activeItems.size}笔)"
        }

        val btnAddRow = smallChipButton("+ 手动加一项", ctx.getColor(R.color.text_secondary), ctx.getColor(R.color.surface_card)) {
            items.add(OverlayParsedSplitItem("", 0L, fallbackCategory, false))
            renderItems()
        }
        actionsRow.addView(
            btnAddRow,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(8)
            }
        )
        btnAddAdjustment = smallChipButton("+ 补差额调整项", ctx.getColor(R.color.brand_primary_dark), ctx.getColor(R.color.brand_primary_soft)) {
            val curSum = items.sumOf { it.amountCents }
            val diff = totalCents - curSum
            if (diff > 0L) {
                items.add(OverlayParsedSplitItem("差额调整", diff, fallbackCategory, true))
                renderItems()
            }
        }
        actionsRow.addView(btnAddAdjustment)
        btnApplyDiscount = smallChipButton(
            "按比例分摊优惠",
            ctx.getColor(R.color.warning_color),
            ctx.getColor(R.color.warning_soft),
        ) {
            val adjusted = SplitAmounts.applyDiscountProportionallyIgnoringZero(
                items = items.map {
                    SplitAmounts.Item(name = it.name, amountCents = it.amountCents, inferred = it.inferred)
                },
                targetTotalCents = totalCents,
            )
            if (adjusted == null) {
                Utils.toast(ctx, "请先补齐或删减明细金额后再分摊")
                return@smallChipButton
            }
            for (i in items.indices) {
                items[i].amountCents = adjusted[i].amountCents
            }
            renderItems()
        }.apply { visibility = View.GONE }
        actionsRow.addView(btnApplyDiscount)
        dialogView.addView(actionsRow, dialogView.indexOfChild(summaryText) + 1)

        renderItems = {
            itemsContainer.removeAllViews()
            items.forEachIndexed { index, subItem ->
                val row = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(3), 0, dp(3))
                }

                val etName = EditText(ctx).apply {
                    setText(subItem.name)
                    hint = "名称"
                    textSize = 12.5f
                    setTextColor(ctx.getColor(R.color.text_primary))
                    setHintTextColor(ctx.getColor(R.color.text_tertiary))
                    isSingleLine = true
                    setPadding(dp(8), dp(6), dp(8), dp(6))
                    background = com.taostudio.tapaccounting.capture.ui.CaptureUi.roundedBg(
                        ctx.getColor(R.color.surface_card),
                        dp(6),
                        dp(1),
                        ctx.getColor(R.color.card_stroke),
                    )
                    addTextChangedListener(object : TextWatcher {
                        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                        override fun afterTextChanged(s: Editable?) {
                            if (index < items.size) {
                                items[index].name = s?.toString()?.trim().orEmpty()
                            }
                        }
                    })
                }
                row.addView(etName, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.2f).apply { marginEnd = dp(6) })

                val hasCat = !subItem.categoryName.isNullOrBlank()
                val isZero = subItem.amountCents <= 0L
                val catChip = smallChipButton(
                    text = when {
                        hasCat -> subItem.categoryName!!
                        isZero -> "0元忽略"
                        else -> "选分类"
                    },
                    textColor = when {
                        hasCat -> ctx.getColor(R.color.income_color)
                        isZero -> ctx.getColor(R.color.text_tertiary)
                        else -> ctx.getColor(R.color.warning_color)
                    },
                    bgColor = when {
                        hasCat -> ctx.getColor(R.color.capture_wechat_soft)
                        isZero -> ctx.getColor(R.color.surface_card)
                        else -> ctx.getColor(R.color.warning_soft)
                    },
                ) {
                    OverlayDialogs.showGridCategoryPicker(
                        ctx = ctx,
                        currentSelectionText = subItem.categoryName.orEmpty(),
                        type = item.billType ?: LocalBillType.TYPE_EXPENSE,
                        allowClear = false,
                        onCancel = {},
                    ) { chosenCat ->
                        if (chosenCat.isNotBlank() && index < items.size) {
                            items[index].categoryName = chosenCat
                            renderItems()
                        }
                    }
                }
                val etAmt = EditText(ctx).apply {
                    val amtYuan = subItem.amountCents / 100.0
                    if (amtYuan > 0) setText(String.format(Locale.CHINA, "%.2f", amtYuan))
                    hint = "金额"
                    inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
                    textSize = 12.5f
                    setTextColor(ctx.getColor(R.color.text_primary))
                    setHintTextColor(ctx.getColor(R.color.text_tertiary))
                    isSingleLine = true
                    setPadding(dp(8), dp(6), dp(8), dp(6))
                    background = com.taostudio.tapaccounting.capture.ui.CaptureUi.roundedBg(
                        ctx.getColor(R.color.surface_card),
                        dp(6),
                        dp(1),
                        ctx.getColor(R.color.card_stroke),
                    )
                    addTextChangedListener(object : TextWatcher {
                        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                        override fun afterTextChanged(s: Editable?) {
                            val cents = (s?.toString()?.toDoubleOrNull()?.times(100.0))?.roundToLong() ?: 0L
                            if (index < items.size) {
                                val current = items[index]
                                current.amountCents = cents
                                if (current.categoryName.isNullOrBlank()) {
                                    val nowZero = cents <= 0L
                                    catChip.text = if (nowZero) "0元忽略" else "选分类"
                                    catChip.setTextColor(
                                        if (nowZero) ctx.getColor(R.color.text_tertiary) else ctx.getColor(R.color.warning_color)
                                    )
                                    catChip.background = com.taostudio.tapaccounting.capture.ui.CaptureUi.roundedBg(
                                        if (nowZero) ctx.getColor(R.color.surface_card) else ctx.getColor(R.color.warning_soft),
                                        dp(8),
                                    )
                                }
                                updateSummary()
                            }
                        }
                    })
                }
                row.addView(etAmt, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.9f).apply { marginEnd = dp(6) })
                row.addView(catChip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(4) })

                val btnDel = TextView(ctx).apply {
                    text = "✕"
                    textSize = 12f
                    gravity = Gravity.CENTER
                    setTextColor(ctx.getColor(R.color.text_tertiary))
                    setPadding(dp(6), dp(6), dp(6), dp(6))
                    setOnClickListener {
                        if (items.size > 1 && index < items.size) {
                            items.removeAt(index)
                            renderItems()
                        } else {
                            Utils.toast(ctx, "至少保留一项明细")
                        }
                    }
                }
                row.addView(btnDel)
                itemsContainer.addView(row)
            }
            updateSummary()
        }

        val dialog = overlayDialog(ctx) {
            setView(dialogView)
        }

        header.addView(
            TextView(ctx).apply {
                text = "✕"
                textSize = 15f
                setTextColor(ctx.getColor(R.color.text_secondary))
                setPadding(dp(8), dp(4), dp(8), dp(4))
                setOnClickListener { dialog.dismiss() }
            }
        )

        btnCancelDialog.setOnClickListener {
            dialog.dismiss()
            host.etRemark?.requestFocus()
        }

        btnConfirm.setOnClickListener {
            val activeItems = items.filter { it.amountCents > 0L }
            val toValidate = activeItems.ifEmpty { items }
            val error = OverlaySplitPreviewRules.validateForCommit(toValidate, totalCents)
            if (error != null) {
                Utils.toast(ctx, error)
                return@setOnClickListener
            }

            btnConfirm.isEnabled = false
            btnConfirm.text = "入账中…"
            host.scope.launch {
                try {
                    val groupItems = JSONArray()
                    activeItems.forEach { sub ->
                        groupItems.put(
                            JSONObject().apply {
                                put("name", sub.name)
                                put("amountCents", sub.amountCents)
                                put("categoryName", sub.categoryName)
                            }
                        )
                    }
                    val payload = JSONObject().apply {
                        put("captureId", item.id)
                        put("type", item.billType ?: LocalBillType.TYPE_EXPENSE)
                        put("subType", item.subType ?: LocalBillType.SUBTYPE_NORMAL)
                        put("needsRefundLink", item.needsRefundLink)
                        put("totalCents", totalCents)
                        put("currency", item.currency.ifBlank { "CNY" })
                        put("paidAt", item.paidAt)
                        putOpt("assetName", item.displayAsset())
                        putOpt("bookName", item.bookName)
                        put("items", groupItems)
                    }
                    val requestId = UUID.randomUUID().toString()
                    val importRes = withContext(Dispatchers.IO) {
                        CaptureImportService.importBillGroup(ctx, payload, requestId)
                    }
                    if (!importRes.optBoolean("ok", false)) {
                        val err = importRes.optString("error", "import_failed")
                        val msg = importRes.optString("message", "入账失败")
                        Utils.toast(ctx, "拆分入账失败：${OverlaySplitPreviewRules.humanizeError(err, msg)}")
                        btnConfirm.isEnabled = true
                        btnConfirm.text = "确认入账 (${activeItems.size}笔)"
                        return@launch
                    }

                    val ruleEntries = activeItems.map {
                        RuleLearningManager.RuleLearnEntry(
                            note = it.name,
                            categoryName = it.categoryName.orEmpty(),
                            billType = item.billType ?: LocalBillType.TYPE_EXPENSE,
                        )
                    }
                    val asked = com.taostudio.tapaccounting.logic.RuleAskCoordinator
                        .showIfNeeded(ctx, ruleEntries)
                    if (!asked) {
                        RuleLearningManager.scheduleSplit(ctx, item.id, ruleEntries)
                        showSplitResultCard(activeItems)
                    }

                    CapturePluginClient.markCapturesRecorded(ctx, listOf(item.id))
                    Utils.toast(ctx, "✓ 已拆成 ${activeItems.size} 笔入账成功")
                    dialog.dismiss()

                    host.pendingItems.removeAll { it.id == item.id }
                    if (host.pendingItems.isEmpty()) {
                        host.pendingDraft = null
                        host.pendingDraftItemId = null
                        host.hasPendingDraft = false
                        host.clearPendingContext()
                        host.onCloseOverlay(true)
                    } else {
                        host.currentIndex = host.currentIndex.coerceIn(0, host.pendingItems.lastIndex)
                        host.applyItemToSingleForm(host.currentIndex)
                    }
                } catch (e: Exception) {
                    Utils.toast(ctx, "入账异常：${e.message ?: e.javaClass.simpleName}")
                    btnConfirm.isEnabled = true
                    btnConfirm.text = "确认入账 (${activeItems.size}笔)"
                }
            }
        }

        renderItems()
        dialog.show()
    }

    /** 拆分入账结果卡：逐条展示明细 + 分类；ASK 模式已经弹过规则询问时不再重复。 */
    private fun showSplitResultCard(items: List<OverlayParsedSplitItem>) {
        if (items.isEmpty()) return
        val message = items.take(10).joinToString("\n") { item ->
            val cat = item.categoryName?.takeIf { it.isNotBlank() } ?: "未分类"
            "· ${item.name.take(16)}  ${String.format(Locale.CHINA, "¥%.2f", item.amountCents / 100.0)}  $cat"
        } + if (items.size > 10) "\n… 还有 ${items.size - 10} 条" else ""
        overlayDialog(ctx) {
            setTitle("已拆成 ${items.size} 笔")
            setMessage(message)
            setPositiveButton("知道了", null)
        }.show()
    }
}
