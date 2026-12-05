package com.taostudio.tapaccounting.capture.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.taostudio.tapaccounting.ImagePickerActivity
import com.taostudio.tapaccounting.ui.common.BillUndoController
import com.taostudio.tapaccounting.capture.CaptureApp
import com.taostudio.tapaccounting.capture.CaptureInboxEvents
import com.taostudio.tapaccounting.capture.bridge.CaptureBridgeClient
import com.taostudio.tapaccounting.capture.bridge.CaptureNoteClassifier
import com.taostudio.tapaccounting.capture.bridge.CaptureReconciler
import com.taostudio.tapaccounting.capture.bridge.RuleLearningManager
import com.taostudio.tapaccounting.capture.contract.AccountingContext
import com.taostudio.tapaccounting.capture.contract.CaptureContract
import com.taostudio.tapaccounting.capture.contract.CapturePayload
import com.taostudio.tapaccounting.capture.contract.CaptureSource
import com.taostudio.tapaccounting.capture.contract.CaptureSources
import com.taostudio.tapaccounting.capture.contract.CaptureStatus
import com.taostudio.tapaccounting.capture.contract.ImportBill
import com.taostudio.tapaccounting.capture.contract.ImportItemStatus
import com.taostudio.tapaccounting.capture.contract.LocalBillType
import com.taostudio.tapaccounting.capture.data.AssetMappingRule
import com.taostudio.tapaccounting.capture.data.CaptureMerchant
import com.taostudio.tapaccounting.capture.data.CapturePrefs
import com.taostudio.tapaccounting.capture.data.CaptureRepository
import com.taostudio.tapaccounting.capture.data.CaptureTypeRules
import com.taostudio.tapaccounting.capture.data.CategorySource
import com.taostudio.tapaccounting.capture.data.PaymentCapture
import com.taostudio.tapaccounting.capture.data.RuleBundleCodec
import com.taostudio.tapaccounting.data.local.AppDatabase
import com.taostudio.tapaccounting.data.local.entity.AccountingRule
import com.taostudio.tapaccounting.data.local.entity.Bill
import com.taostudio.tapaccounting.Prefs
import com.taostudio.tapaccounting.R
import com.taostudio.tapaccounting.Utils
import com.taostudio.tapaccounting.ui.dialog.OverlayDialogs
import com.taostudio.tapaccounting.capture.data.RuleBundleStore
import com.taostudio.tapaccounting.capture.notify.CaptureBubbleManager
import com.taostudio.tapaccounting.capture.notify.CaptureNotifier
import com.taostudio.tapaccounting.capture.parse.AutoAccountingRuleEngine
import com.taostudio.tapaccounting.capture.parse.CaptureRuleMatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import com.taostudio.tapaccounting.logic.SplitAmounts
import kotlin.math.roundToLong

/**
 * 拆分编辑/拆分入账控制模块（自 [PendingListActivity] 原样抽出）：
 * - 拆分草稿 prefs 入口（复用 [SplitDraftStore]）；
 * - 拆分错误提示与文案；
 * - 分组入账（performGroupImport）与拆分成功提示。
 *
 * 手动明细编辑/识图拆单 UI 由列表卡片内的拆分工作区驱动，
 * 所有状态仍由 Activity 作用域持有，销毁时随 Activity 一起释放。
 */

// ── P0-7 拆分草稿持久化（进程重建可按 captureId 恢复）──
// 复用已有的 capture_plugin_prefs（与 CapturePrefs 同文件），只加 split_drafts_v1 键；
// 不新增 DB 字段/迁移（见报告风险），至少覆盖 Activity 重建与进程被杀场景。
// 两级存储实现见 SplitDraftStore；键格式 split_draft_<captureId> 与既有落盘兼容。
internal fun PendingListActivity.splitPrefs() =
    applicationContext.getSharedPreferences(SplitDraftStore.PREFS_NAME, Context.MODE_PRIVATE)

internal fun PendingListActivity.showSplitError(error: String?, message: String?) {
    CaptureUi.showConfirmDialog(
        activity = this,
        title = "拆分未完成",
        message = humanizeSplitError(error, message),
        positiveText = "知道了",
        negativeText = null,
    )
}

internal suspend fun PendingListActivity.performGroupImport(
    item: PaymentCapture,
    items: List<CaptureBridgeClient.SplitItem>,
) {
    val self = this
    val effectiveBookName = resolveCaptureBook(item)
    val captureWithBook = item.copy(bookName = effectiveBookName)
    val result = bridge.importBillGroup(captureWithBook, items, UUID.randomUUID().toString())
    if (result == null) {
        toast("暂时无法写入账单，拆分结果已保留在待记")
        return
    }
    if (result.ok || result.duplicate) {
        splitDraftStore.remove(item.id)
        withContext(Dispatchers.IO) {
            CaptureApp.from(self).repository
                .updateStatus(item.id, CaptureStatus.RECORDED)
        }
        if (result.duplicate) {
            toast("这笔已入账，未重复建单")
        } else {
            val billType = item.billType ?: LocalBillType.TYPE_EXPENSE
            com.taostudio.tapaccounting.logic.RuleAskCoordinator.showIfNeeded(
                self,
                items.map {
                    RuleLearningManager.RuleLearnEntry(
                        note = it.name,
                        categoryName = it.categoryName.orEmpty(),
                        billType = billType,
                    )
                },
            )
            toast(splitSuccessToast(items.size, item.amountCents ?: 0L))
        }
        load()
    } else {
        toast("拆分入账失败：${humanizeSplitError(result.error, result.message)}")
    }
}

internal fun PendingListActivity.splitSuccessToast(count: Int, totalCents: Long): String =
    "已拆成 $count 笔；账单页显示明细，资产详情按 ${formatAmount(totalCents)} 合并显示"

internal fun PendingListActivity.humanizeSplitError(error: String?, message: String?): String {
    val code = error?.trim().orEmpty()
    val fallback = message?.trim().orEmpty()
    return when {
        code == "split_empty" -> fallback.ifEmpty {
            "没从备注里拆出条目，请补充明细和金额"
        }
        code == "split_total_exceeds" -> fallback.ifEmpty { "明细合计超过付款，请改备注" }
        code == "split_amount_missing" -> fallback.ifEmpty { "有多项缺金额，请补金额或改备注" }
        code == "split_amount_invalid" -> fallback.ifEmpty { "有条目金额无效，请改备注" }
        code == "split_total_mismatch" -> fallback.ifEmpty { "拆分合计与付款不一致，请重新确认" }
        code == "split_unsupported_type" -> fallback.ifEmpty { "转账/还款/退款不支持文字拆分" }
        code == "ai_not_configured" -> fallback.ifEmpty { "请先在敲敲记账中配置 AI API Key" }
        code == "ai_timeout" -> fallback.ifEmpty { "AI 拆分超时，请重试或改备注" }
        code == "split_ai_failed" -> fallback.ifEmpty { "AI 拆分失败，请检查 AI 设置或改备注" }
        code == "bridge_unavailable" -> "暂时无法写入账单，已保留在待记"
        code == "missing_category" -> fallback.ifEmpty { "有条目缺少分类，请改备注或配置 AI/规则" }
        code == "category_not_found" || code.startsWith("category_not_found:") -> {
            val name = code.removePrefix("category_not_found:")
                .ifBlank { fallback.removePrefix("category_not_found:") }
            if (name.isNotBlank()) {
                "敲敲记账中不存在分类「$name」，请改备注或先建分类"
            } else {
                "敲敲记账中没有对应分类，请改备注或先建分类"
            }
        }
        code == "asset_not_found" || code.startsWith("asset_not_found:") -> {
            val name = code.removePrefix("asset_not_found:")
                .ifBlank { fallback.removePrefix("asset_not_found:") }
            if (name.isNotBlank()) {
                "敲敲记账中不存在账户「$name」，请先绑定资产"
            } else {
                "敲敲记账中没有对应账户，请先绑定资产"
            }
        }
        code == "missing_asset" -> "缺少账户，请先绑定资产"
        code.startsWith("currency_mismatch") -> "账单币种和账户币种不一致，请用悬浮窗确认汇率后再入账"
        fallback.isNotEmpty() -> fallback
        code.isNotEmpty() -> code
        else -> "请检查分类、账户与备注"
    }
}

/**
 * 单张待记卡内嵌的拆分工作区（复选框展开后的明细编辑）。
 *
 * 状态与视图都挂在调用方卡片上，随 Activity/卡片一起释放；不启动独立协程、不持有静态引用。
 * 行为逐字保留拆分前 `buildCaptureCard` 内的工作区逻辑：手动增删改、按备注/识图拆单、
 * 配平校验与拆分入账入口均不变。
 */
internal class PendingSplitWorkArea(
    private val host: PendingListActivity,
    private val item: PaymentCapture,
    private val ctx: AccountingContext?,
    private val noteInput: EditText,
    private val categoryChip: TextView,
    private val splitCheckBox: CheckBox?,
    private val isRefund: Boolean,
    private val isTransfer: Boolean,
    private val quickRecordButton: () -> View?,
    private val primaryButton: () -> TextView?,
    initialRequested: Boolean,
    val items: MutableList<CaptureBridgeClient.SplitItem>,
) {

    var requested: Boolean = initialRequested
        private set

    private val splitSummaryText: TextView
    private val subItemsContainer: LinearLayout
    private val splitActionsRow: LinearLayout
    private var btnAddAdjustment: View? = null
    private var btnApplyDiscount: TextView? = null
    private lateinit var btnAiSplit: TextView
    private lateinit var btnImageSplit: TextView

    val view: LinearLayout = LinearLayout(host).apply {
        orientation = LinearLayout.VERTICAL
        visibility = if (initialRequested) View.VISIBLE else View.GONE
        setPadding(0, host.dp(6), 0, host.dp(4))
    }

    init {
        splitActionsRow = LinearLayout(host).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, host.dp(2), 0, host.dp(6))
        }
        view.addView(splitActionsRow)

        subItemsContainer = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
        }
        view.addView(subItemsContainer)

        splitSummaryText = TextView(host).apply {
            textSize = 12f
            setTextColor(CaptureUi.textSecondary(host.uiCtx))
            setPadding(0, host.dp(4), 0, host.dp(4))
        }
        view.addView(splitSummaryText)

        btnAddAdjustment = CaptureUi.button(
            activity = host,
            text = "+ 补差额调整项",
            textColor = CaptureUi.brand(host.uiCtx),
            bgColor = CaptureUi.brandSoft(host.uiCtx),
            strokeColor = CaptureUi.brandBorder(host.uiCtx),
            paddingV = 6,
            textSizeSp = 12f,
        ) {
            addAdjustment()
        }.apply { visibility = View.GONE }
        view.addView(btnAddAdjustment)

        btnApplyDiscount = CaptureUi.button(
            activity = host,
            text = "按比例分摊优惠",
            textColor = CaptureUi.warning(host.uiCtx),
            bgColor = CaptureUi.warningSoft(host.uiCtx),
            strokeColor = CaptureUi.warningBorder(host.uiCtx),
            paddingV = 6,
            textSizeSp = 12f,
        ) {
            applyDiscountProportionally()
        }.apply { visibility = View.GONE }
        view.addView(btnApplyDiscount)

        btnAiSplit = CaptureUi.chip(
            activity = host,
            text = "按备注拆单",
            textColor = CaptureUi.brand(host.uiCtx),
            bgColor = CaptureUi.brandSoft(host.uiCtx),
            strokeColor = CaptureUi.brandBorder(host.uiCtx),
        ) { runAiSplit() }
        splitActionsRow.addView(
            btnAiSplit,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = host.dp(6) },
        )

        btnImageSplit = CaptureUi.chip(
            activity = host,
            text = "拍小票拆单",
            textColor = CaptureUi.brand(host.uiCtx),
            bgColor = CaptureUi.brandSoft(host.uiCtx),
            strokeColor = CaptureUi.brandBorder(host.uiCtx),
        ) { runImageSplit() }
        splitActionsRow.addView(
            btnImageSplit,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = host.dp(6) },
        )

        splitActionsRow.addView(
            CaptureUi.chip(
                activity = host,
                text = "+ 加一行",
                textColor = CaptureUi.textSecondary(host.uiCtx),
                bgColor = CaptureUi.bgSubtle(host.uiCtx),
                strokeColor = CaptureUi.border(host.uiCtx),
            ) { addEmptySplitRow() },
        )
    }

    fun render() {
        host.splitDraftStore.persist(item.id)
        subItemsContainer.removeAllViews()
        val total = item.amountCents ?: 0L
        val currentSum = items.sumOf { it.amountCents }
        val diff = total - currentSum

        items.forEachIndexed { index, subItem ->
            val row = LinearLayout(host).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, host.dp(3), 0, host.dp(3))
            }
            val etName = EditText(host).apply {
                setText(subItem.name)
                hint = "明细名称"
                textSize = 12.5f
                setTextColor(CaptureUi.textPrimary(host.uiCtx))
                setHintTextColor(CaptureUi.textMuted(host.uiCtx))
                isSingleLine = true
                setPadding(host.dp(8), host.dp(6), host.dp(8), host.dp(6))
                background = CaptureUi.roundedBg(
                    CaptureUi.bgSubtle(host.uiCtx),
                    host.dp(6),
                    host.dp(1),
                    CaptureUi.border(host.uiCtx),
                )
                addTextChangedListener(object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                    override fun afterTextChanged(s: Editable?) {
                        val newName = s?.toString()?.trim().orEmpty()
                        if (index < items.size) {
                            items[index] = items[index].copy(name = newName)
                            host.splitDraftStore.persist(item.id)
                        }
                    }
                })
            }
            row.addView(
                etName,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.3f)
                    .apply { marginEnd = host.dp(6) },
            )

            val subCatOk = !subItem.categoryName.isNullOrBlank()
            val isZeroAmount = subItem.amountCents <= 0L
            val subCatChip = CaptureUi.chip(
                activity = host,
                text = when {
                    subCatOk -> subItem.categoryName!!
                    isZeroAmount -> "0元忽略"
                    else -> "选分类"
                },
                textColor = when {
                    subCatOk -> CaptureUi.success(host.uiCtx)
                    isZeroAmount -> CaptureUi.textMuted(host.uiCtx)
                    else -> CaptureUi.warning(host.uiCtx)
                },
                bgColor = when {
                    subCatOk -> CaptureUi.successSoft(host.uiCtx)
                    isZeroAmount -> CaptureUi.bgSubtle(host.uiCtx)
                    else -> CaptureUi.warningSoft(host.uiCtx)
                },
                trailingIconRes = R.drawable.ic_chevron_down,
                trailingIconTint = when {
                    subCatOk -> CaptureUi.success(host.uiCtx)
                    isZeroAmount -> CaptureUi.textMuted(host.uiCtx)
                    else -> CaptureUi.warning(host.uiCtx)
                },
            ) {
                host.showCategoryPicker(
                    item = item.copy(categoryName = subItem.categoryName),
                    ctx = ctx,
                    title = "选择「${subItem.name}」的分类",
                ) { chosenCat ->
                    if (!chosenCat.isNullOrBlank() && index < items.size) {
                        items[index] = items[index].copy(categoryName = chosenCat)
                        render()
                    }
                }
            }
            val etAmount = EditText(host).apply {
                setText(String.format(Locale.CHINA, "%.2f", subItem.amountCents / 100.0))
                hint = "金额"
                inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
                textSize = 12.5f
                setTextColor(CaptureUi.textPrimary(host.uiCtx))
                setHintTextColor(CaptureUi.textMuted(host.uiCtx))
                isSingleLine = true
                setPadding(host.dp(8), host.dp(6), host.dp(8), host.dp(6))
                background = CaptureUi.roundedBg(
                    CaptureUi.bgSubtle(host.uiCtx),
                    host.dp(6),
                    host.dp(1),
                    CaptureUi.border(host.uiCtx),
                )
                addTextChangedListener(object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                    override fun afterTextChanged(s: Editable?) {
                        val cents = (s?.toString()?.toDoubleOrNull()?.times(100.0))?.roundToLong() ?: 0L
                        if (index < items.size) {
                            val current = items[index]
                            items[index] = current.copy(amountCents = cents)
                            host.splitDraftStore.persist(item.id)
                            if (current.categoryName.isNullOrBlank()) {
                                val nowZero = cents <= 0L
                                subCatChip.text = if (nowZero) "0元忽略" else "选分类"
                                subCatChip.setTextColor(
                                    if (nowZero) CaptureUi.textMuted(host.uiCtx) else CaptureUi.warning(host.uiCtx)
                                )
                                subCatChip.background = CaptureUi.roundedBg(
                                    if (nowZero) CaptureUi.bgSubtle(host.uiCtx) else CaptureUi.warningSoft(host.uiCtx),
                                    host.dp(10),
                                )
                            }
                            updateSummaryUi()
                        }
                    }
                })
            }
            row.addView(
                etAmount,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    .apply { marginEnd = host.dp(6) },
            )
            row.addView(
                subCatChip,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { marginEnd = host.dp(4) },
            )

            val btnDel = CaptureUi.iconButton(
                context = host,
                res = R.drawable.ic_close,
                tint = CaptureUi.textMuted(host.uiCtx),
                sizeDp = 30,
                iconDp = 14,
                contentDescription = "删除这条明细",
            ) {
                if (index < items.size) {
                    items.removeAt(index)
                    render()
                }
            }
            row.addView(btnDel)
            subItemsContainer.addView(row)
        }

        updateSummaryUi()
        primaryButton()?.let { btn ->
            if (requested) {
                val activeCount = items.count { it.amountCents > 0L }
                if (items.isEmpty()) {
                    btn.text = "拆分入账 (0)"
                    btn.isEnabled = false
                    btn.setTextColor(CaptureUi.textMuted(host.uiCtx))
                    btn.background = CaptureUi.rippleBg(
                        fillColor = CaptureUi.bgSubtle(host.uiCtx),
                        radiusPx = host.dp(10),
                        strokeWidthPx = host.dp(1),
                        strokeColor = CaptureUi.border(host.uiCtx),
                    )
                } else {
                    btn.isEnabled = true
                    btn.text = "确认拆分入账 (${activeCount}笔)"
                    btn.setTextColor(CaptureUi.onBrand(host.uiCtx))
                    btn.background = CaptureUi.rippleBg(
                        fillColor = CaptureUi.brand(host.uiCtx),
                        radiusPx = host.dp(10),
                        strokeWidthPx = 0,
                    )
                }
            } else {
                btn.isEnabled = true
                btn.text = "直接入账"
                btn.setTextColor(CaptureUi.onBrand(host.uiCtx))
                btn.background = CaptureUi.rippleBg(
                    fillColor = CaptureUi.brand(host.uiCtx),
                    radiusPx = host.dp(10),
                    strokeWidthPx = 0,
                )
            }
        }
    }

    /** 拆分开关统一入口：复选框、AI 拆单、识图拆单都走这里（只换入口，不改拆单逻辑）。 */
    fun applyRequested(active: Boolean) {
        requested = active
        if (!active) {
            host.splitDraftStore.remove(item.id)
            items.clear()
        }
        splitCheckBox?.let { if (it.isChecked != active) it.isChecked = active }
        if (!isRefund && !isTransfer) {
            categoryChip.visibility = if (active) View.GONE else View.VISIBLE
        }
        quickRecordButton()?.visibility = if (active) View.GONE else View.VISIBLE
        view.visibility = if (active) View.VISIBLE else View.GONE
        render()
        host.scope.launch {
            withContext(Dispatchers.IO) {
                runCatching {
                    CaptureApp.from(host).repository
                        .updateSplitRequested(item.id, active)
                }
            }
        }
    }

    private fun updateSummaryUi() {
        if (items.isEmpty()) {
            splitSummaryText.text = "还没有明细：按备注自动拆，或手动加一行"
            splitSummaryText.setTextColor(CaptureUi.textSecondary(host.uiCtx))
            btnAddAdjustment?.visibility = View.GONE
            btnApplyDiscount?.visibility = View.GONE
            return
        }
        val activeItems = items.filter { it.amountCents > 0L }
        val zeroCount = items.size - activeItems.size
        val zeroSuffix = if (zeroCount > 0) " · 含 ${zeroCount} 项 ¥0.00（入账忽略）" else ""
        if (requested) {
            primaryButton()?.text = "确认拆分入账 (${activeItems.size}笔)"
        }
        val total = item.amountCents ?: 0L
        val currentSum = activeItems.sumOf { it.amountCents }
        val diff = total - currentSum
        val sumStr = String.format(Locale.CHINA, "%.2f", currentSum / 100.0)
        val totalStr = String.format(Locale.CHINA, "%.2f", total / 100.0)
        when {
            diff == 0L -> {
                splitSummaryText.text = "已拆合计 ¥$sumStr / 实付 ¥$totalStr（已配平）$zeroSuffix"
                splitSummaryText.setTextColor(CaptureUi.success(host.uiCtx))
                btnAddAdjustment?.visibility = View.GONE
                btnApplyDiscount?.visibility = View.GONE
            }
            diff > 0L -> {
                val diffStr = String.format(Locale.CHINA, "%.2f", diff / 100.0)
                splitSummaryText.text = "已拆合计 ¥$sumStr / 实付 ¥$totalStr（还差 ¥$diffStr）$zeroSuffix"
                splitSummaryText.setTextColor(CaptureUi.warning(host.uiCtx))
                btnAddAdjustment?.visibility = View.VISIBLE
                btnApplyDiscount?.visibility = View.GONE
            }
            else -> {
                val excessStr = String.format(Locale.CHINA, "%.2f", -diff / 100.0)
                splitSummaryText.text = "已拆合计 ¥$sumStr / 实付 ¥$totalStr（超出 ¥$excessStr，可手动改价或分摊优惠）$zeroSuffix"
                splitSummaryText.setTextColor(CaptureUi.danger(host.uiCtx))
                btnAddAdjustment?.visibility = View.GONE
                btnApplyDiscount?.text = "按比例分摊优惠 (-¥$excessStr)"
                btnApplyDiscount?.visibility = if (activeItems.isNotEmpty()) View.VISIBLE else View.GONE
            }
        }
    }

    private fun applyDiscountProportionally() {
        val total = item.amountCents ?: 0L
        val currentSum = items.filter { it.amountCents > 0L }.sumOf { it.amountCents }
        val excess = currentSum - total
        val adjusted = SplitAmounts.applyDiscountProportionallyIgnoringZero(
            items = items.map {
                SplitAmounts.Item(name = it.name, amountCents = it.amountCents, inferred = it.inferred)
            },
            targetTotalCents = total,
        )
        if (adjusted == null) {
            host.toast("请先补齐或删减明细金额后再分摊")
            return
        }
        for (i in items.indices) {
            items[i] = items[i].copy(amountCents = adjusted[i].amountCents)
        }
        render()
        host.toast("已按比例分摊优惠 ¥${String.format(Locale.CHINA, "%.2f", excess / 100.0)}")
    }

    private fun addAdjustment() {
        val total = item.amountCents ?: 0L
        val currentSum = items.sumOf { it.amountCents }
        val diff = total - currentSum
        if (diff > 0L) {
            items.add(
                CaptureBridgeClient.SplitItem(
                    name = "差额调整",
                    amountCents = diff,
                    categoryName = "其他",
                    inferred = true,
                )
            )
            render()
        }
    }

    private fun runAiSplit() {
        val draftNote = noteInput.text?.toString()?.trim().orEmpty()
        if (draftNote.isBlank()) {
            host.toast("请先在备注框输入如「苹果30 雪梨40」")
            noteInput.requestFocus()
            return
        }
        if (!requested) {
            applyRequested(true)
        } else {
            requested = true
            categoryChip.visibility = View.GONE
            quickRecordButton()?.visibility = View.GONE
            view.visibility = View.VISIBLE
        }

        host.scope.launch {
            btnAiSplit.isEnabled = false
            btnAiSplit.text = "⏳ 拆分中…"
            splitSummaryText.text = "正在按备注拆分…"
            try {
                val preview = host.bridge.previewSplit(
                    captureId = item.id,
                    note = draftNote,
                    totalCents = item.amountCents ?: 0L,
                    billType = item.billType ?: LocalBillType.TYPE_EXPENSE,
                )
                if (!requested) return@launch
                if (preview.ok) {
                    items.clear()
                    val newItems = preview.items
                    if (newItems.isEmpty()) {
                        host.toast("未能从备注中识别出明细条目")
                        render()
                    } else {
                        for (sub in newItems) {
                            items.add(sub)
                            render()
                            delay(120L)
                        }
                        if (preview.diffCents < 0L) {
                            val excessYuan = String.format(Locale.CHINA, "%.2f", -preview.diffCents / 100.0)
                            host.toast("已拆出 ${newItems.size} 笔明细，合计超出实付 ¥$excessYuan，可手动调价或一键分摊优惠")
                        } else {
                            host.toast("已拆分为 ${newItems.size} 笔明细")
                        }
                    }
                } else {
                    host.showSplitError(preview.error, preview.message)
                    render()
                }
            } finally {
                btnAiSplit.isEnabled = true
                btnAiSplit.text = "按备注拆单"
            }
        }
    }

    private fun runImageSplit() {
        val amountCents = item.amountCents ?: 0L
        val billType = item.billType ?: LocalBillType.TYPE_EXPENSE
        if (amountCents <= 0L) {
            host.toast("金额缺失，无法拆单")
            return
        }
        if (billType != LocalBillType.TYPE_EXPENSE && billType != LocalBillType.TYPE_INCOME) {
            host.toast("图片拆单只支持普通支出/收入")
            return
        }

        if (!requested) {
            applyRequested(true)
        } else {
            requested = true
            categoryChip.visibility = View.GONE
            quickRecordButton()?.visibility = View.GONE
            view.visibility = View.VISIBLE
        }

        host.skipNextResumeLoad = true
        ImagePickerActivity.launch(
            context = host,
            maxItems = 5,
            onPicked = { uris ->
                host.scope.launch {
                    btnImageSplit.isEnabled = false
                    btnImageSplit.text = "⏳ 识图中…"
                    splitSummaryText.text = "AI 正在识别小票并拆分条目，请稍候…"
                    try {
                        val preview = host.bridge.previewImageSplitMulti(
                            captureId = item.id,
                            totalCents = amountCents,
                            billType = billType,
                            imageUris = uris,
                        )
                        if (preview.ok) {
                            items.clear()
                            val newItems = preview.items
                            if (newItems.isEmpty()) {
                                host.toast("未能从图片识别出明细条目")
                                render()
                            } else {
                                for (sub in newItems) {
                                    items.add(sub)
                                    render()
                                    delay(120L)
                                }
                                if (preview.diffCents < 0L) {
                                    val excessYuan = String.format(Locale.CHINA, "%.2f", -preview.diffCents / 100.0)
                                    host.toast("已拆出 ${newItems.size} 笔明细，合计超出实付 ¥$excessYuan，可手动调价或一键分摊优惠")
                                } else {
                                    host.toast("已拆分为 ${newItems.size} 笔明细")
                                }
                            }
                        } else {
                            host.showSplitError(preview.error, preview.message)
                            render()
                        }
                    } finally {
                        btnImageSplit.isEnabled = true
                        btnImageSplit.text = "拍小票拆单"
                    }
                }
            },
            onCancelled = {
                host.toast("已取消选图，待记仍保留")
            },
        )
    }

    private fun addEmptySplitRow() {
        val currentSum = items.sumOf { it.amountCents }
        val total = item.amountCents ?: 0L
        val rem = (total - currentSum).coerceAtLeast(0L)
        items.add(
            CaptureBridgeClient.SplitItem(
                name = "明细 ${items.size + 1}",
                amountCents = if (rem > 0L) rem else 100L,
                categoryName = item.categoryName,
            )
        )
        render()
    }
}

