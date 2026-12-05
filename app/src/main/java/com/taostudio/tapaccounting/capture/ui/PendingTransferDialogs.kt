package com.taostudio.tapaccounting.capture.ui

import android.app.Dialog
import android.graphics.Typeface
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.taostudio.tapaccounting.capture.CaptureApp
import com.taostudio.tapaccounting.capture.contract.LocalBillType
import com.taostudio.tapaccounting.capture.data.CaptureMerchant
import com.taostudio.tapaccounting.capture.data.CaptureTypeRules
import com.taostudio.tapaccounting.capture.data.PaymentCapture
import com.taostudio.tapaccounting.capture.data.PendingTransferPairer
import com.taostudio.tapaccounting.capture.notify.CaptureNotifier
import com.taostudio.tapaccounting.data.local.AppDatabase
import com.taostudio.tapaccounting.data.local.entity.Asset
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Date
import kotlin.math.abs

/**
 * 待记收件箱「手动合为转账」与「转账拆开/转收支」弹窗与状态同步。
 */
internal fun PendingListActivity.refreshMergeTransferChips() {
    val allPending = latestSnapshot?.pendingItems.orEmpty()
    val byId = allPending.associateBy { it.id }
    pendingMergeTransferChips.forEach { (id, chip) ->
        val item = byId[id]
        val hasCandidates = item != null &&
            PendingTransferPairer.findTransferCandidates(item, allPending).isNotEmpty()
        chip.visibility = if (hasCandidates) View.VISIBLE else View.GONE
    }
}

internal fun PendingListActivity.showMergeTransferDialog(anchor: PaymentCapture) {
    val self = this
    val allPending = latestSnapshot?.pendingItems.orEmpty()
    val currentAnchor = allPending.firstOrNull { it.id == anchor.id } ?: anchor
    val candidates = PendingTransferPairer.findTransferCandidates(currentAnchor, allPending)
    if (candidates.isEmpty()) {
        toast("暂无可合并的配对记录")
        refreshMergeTransferChips()
        return
    }

    scope.launch {
        try {
            val creditCardNames = resolveCreditCardNames()
            val anchorIsExpense = PendingTransferPairer.isPlainExpense(currentAnchor)
            val anchorAccount = currentAnchor.assetName?.takeIf { it.isNotBlank() }
                ?: currentAnchor.paymentMethodRaw?.takeIf { it.isNotBlank() }
                ?: "未指定账户"
            val anchorMerchant = CaptureMerchant.preferred(currentAnchor)?.takeIf { it.isNotBlank() }
                ?: "未知商户"

            val body = LinearLayout(self).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(18), dp(4), dp(18), dp(12))
            }

            val anchorCard = LinearLayout(self).apply {
                orientation = LinearLayout.VERTICAL
                background = CaptureUi.roundedBg(
                    fillColor = CaptureUi.bgSubtle(uiCtx),
                    radiusPx = dp(11),
                    strokeWidthPx = dp(1),
                    strokeColor = CaptureUi.border(uiCtx),
                )
                setPadding(dp(12), dp(10), dp(12), dp(10))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(12) }
            }
            anchorCard.addView(TextView(self).apply {
                text = "当前${if (anchorIsExpense) "支出" else "收入"} · ${formatAmount(currentAnchor.amountCents)}"
                textSize = 13.5f
                setTypeface(typeface, Typeface.BOLD)
                fontFeatureSettings = "tnum"
                setTextColor(CaptureUi.textPrimary(uiCtx))
            })
            anchorCard.addView(TextView(self).apply {
                text = "$anchorAccount · $anchorMerchant · ${rowTimeFormat.format(Date(currentAnchor.paidAt))}"
                textSize = 12f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setTextColor(CaptureUi.textSecondary(uiCtx))
                setPadding(0, dp(3), 0, 0)
            })
            body.addView(anchorCard)

            body.addView(TextView(self).apply {
                text = "选择另一侧记录（按时间最接近排序）"
                textSize = 12f
                setTextColor(CaptureUi.textMuted(uiCtx))
                setPadding(0, 0, 0, dp(8))
            })

            var sheetDialog: Dialog? = null
            for (candidate in candidates) {
                val (expenseItem, incomeItem) = if (anchorIsExpense) {
                    currentAnchor to candidate
                } else {
                    candidate to currentAnchor
                }
                val fromLabel = expenseItem.assetName?.takeIf { it.isNotBlank() }
                    ?: expenseItem.paymentMethodRaw?.takeIf { it.isNotBlank() }
                    ?: "未指定账户"
                val toLabel = incomeItem.assetName?.takeIf { it.isNotBlank() }
                    ?: incomeItem.paymentMethodRaw?.takeIf { it.isNotBlank() }
                    ?: "未指定账户"
                val isRepayment = CaptureTypeRules.isCreditCardTarget(toLabel, creditCardNames)
                val candidateIsIncome = PendingTransferPairer.isPlainIncome(candidate)
                val candidateAccount = candidate.assetName?.takeIf { it.isNotBlank() }
                    ?: candidate.paymentMethodRaw?.takeIf { it.isNotBlank() }
                    ?: candidate.channel?.takeIf { it.isNotBlank() }
                    ?: CaptureUi.friendlySourceLabel(candidate.source)
                val candidateMerchant = CaptureMerchant.preferred(candidate)?.takeIf { it.isNotBlank() }
                    ?: "未知商户"
                val diffText = formatTransferTimeDiff(abs(candidate.paidAt - currentAnchor.paidAt))
                val timeText = rowTimeFormat.format(Date(candidate.paidAt))

                val rowCard = LinearLayout(self).apply {
                    orientation = LinearLayout.VERTICAL
                    isClickable = true
                    isFocusable = true
                    background = CaptureUi.rippleBg(
                        fillColor = CaptureUi.bgSurface(uiCtx),
                        radiusPx = dp(12),
                        strokeWidthPx = dp(1),
                        strokeColor = CaptureUi.border(uiCtx),
                    )
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { bottomMargin = dp(8) }
                    setOnClickListener {
                        sheetDialog?.dismiss()
                        performManualTransferMerge(expenseItem, incomeItem, creditCardNames, isRepayment)
                    }
                }

                val headRow = LinearLayout(self).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                headRow.addView(TextView(self).apply {
                    text = if (candidateIsIncome) "收入" else "支出"
                    textSize = 11f
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(if (candidateIsIncome) CaptureUi.success(uiCtx) else CaptureUi.danger(uiCtx))
                    setPadding(dp(6), dp(2), dp(6), dp(2))
                    background = CaptureUi.roundedBg(
                        fillColor = if (candidateIsIncome) CaptureUi.successSoft(uiCtx) else CaptureUi.dangerSoft(uiCtx),
                        radiusPx = dp(6),
                        strokeWidthPx = dp(1),
                        strokeColor = if (candidateIsIncome) CaptureUi.successBorder(uiCtx) else CaptureUi.dangerBorder(uiCtx),
                    )
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { marginEnd = dp(8) }
                })
                headRow.addView(TextView(self).apply {
                    text = formatAmount(candidate.amountCents)
                    textSize = 14.5f
                    setTypeface(typeface, Typeface.BOLD)
                    fontFeatureSettings = "tnum"
                    setTextColor(CaptureUi.textPrimary(uiCtx))
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                })
                headRow.addView(TextView(self).apply {
                    text = diffText
                    textSize = 11.5f
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(CaptureUi.brand(uiCtx))
                })
                rowCard.addView(headRow)

                rowCard.addView(TextView(self).apply {
                    text = "$candidateAccount · $candidateMerchant · $timeText"
                    textSize = 12f
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setTextColor(CaptureUi.textSecondary(uiCtx))
                    setPadding(0, dp(4), 0, 0)
                })

                rowCard.addView(TextView(self).apply {
                    text = "${if (isRepayment) "合并为还款" else "合并为转账"}：$fromLabel → $toLabel"
                    textSize = 12f
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(CaptureUi.brand(uiCtx))
                    setPadding(0, dp(4), 0, 0)
                })

                body.addView(rowCard)
            }

            val root = LinearLayout(self).apply { orientation = LinearLayout.VERTICAL }
            val headerBox = LinearLayout(self).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(18), dp(4), dp(18), dp(10))
            }
            headerBox.addView(CaptureUi.sheetHandle(self))
            headerBox.addView(
                CaptureUi.sheetHeader(
                    activity = self,
                    title = "合为转账",
                    subtitle = "选择同金额反向记录，合并为一笔转账或还款",
                ) { sheetDialog?.dismiss() },
            )
            root.addView(headerBox)
            root.addView(
                ScrollView(self).apply {
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
                    addView(body)
                },
            )
            root.addView(View(self).apply {
                setBackgroundColor(CaptureUi.divider(uiCtx))
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
            })
            val footer = LinearLayout(self).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(dp(18), dp(10), dp(18), dp(14))
            }
            footer.addView(
                CaptureUi.button(
                    activity = self,
                    text = "取消",
                    textColor = CaptureUi.textSecondary(uiCtx),
                    bgColor = CaptureUi.bgSubtle(uiCtx),
                    strokeColor = CaptureUi.border(uiCtx),
                    radiusDp = 11,
                    paddingV = 10,
                    textSizeSp = 13f,
                    bold = false,
                ) { sheetDialog?.dismiss() },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
            )
            root.addView(footer)

            sheetDialog = CaptureUi.showBottomSheet(self, root, cancelable = true)
        } catch (t: Throwable) {
            if (t is CancellationException) return@launch
            toast("读取配对记录失败：${t.message ?: t.javaClass.simpleName}")
        }
    }
}

private fun PendingListActivity.performManualTransferMerge(
    expenseItem: PaymentCapture,
    incomeItem: PaymentCapture,
    creditCardNames: Collection<String>,
    isRepayment: Boolean,
) {
    val self = this
    scope.launch {
        try {
            noteSaveJobs[expenseItem.id]?.join()
            noteSaveJobs[incomeItem.id]?.join()
            splitDraftStore.remove(expenseItem.id)
            splitDraftStore.remove(incomeItem.id)
            val merged = withContext(Dispatchers.IO) {
                CaptureApp.from(self).repository.mergeExpenseAndIncomeAsTransfer(
                    firstId = expenseItem.id,
                    secondId = incomeItem.id,
                    creditCardNames = creditCardNames,
                )
            }
            if (merged == null) {
                toast("合并失败，记录状态可能已变化")
                load()
                return@launch
            }
            val mergedIsRepayment = isRepayment ||
                CaptureTypeRules.isRepayment(merged.billType, merged.subType)
            toast(if (mergedIsRepayment) "已合并为还款" else "已合并为转账")
            load()
            CaptureNotifier.refreshAll(self)
        } catch (t: Throwable) {
            if (t is CancellationException) return@launch
            toast("合并失败：${t.message ?: t.javaClass.simpleName}")
        }
    }
}

internal fun PendingListActivity.showSplitTransferDialog(item: PaymentCapture) {
    val self = this
    scope.launch {
        try {
            val children = withContext(Dispatchers.IO) {
                CaptureApp.from(self).repository.listMergedChildren(item.id)
            }
            val isRepayment = CaptureTypeRules.isRepayment(item.billType, item.subType)
            val typeTitle = if (isRepayment) "还款" else "转账"

            if (children.isNotEmpty()) {
                showSplitMergedTransferDialog(item, children, typeTitle)
            } else {
                showSplitSingleTransferDialog(item, typeTitle)
            }
        } catch (t: Throwable) {
            if (t is CancellationException) return@launch
            toast("读取明细失败：${t.message ?: t.javaClass.simpleName}")
        }
    }
}

private fun PendingListActivity.showSplitMergedTransferDialog(
    item: PaymentCapture,
    children: List<PaymentCapture>,
    typeTitle: String,
) {
    val self = this
    var sheetDialog: Dialog? = null
    val isManual = PendingTransferPairer.isManualTransferMerge(item)
    val splitKind = if (isManual) null else PendingTransferPairer.classifyAutoMergedSplit(item, children)

    val body = LinearLayout(self).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(18), dp(4), dp(18), dp(12))
    }

    body.addView(TextView(self).apply {
        text = if (isManual) {
            "此$typeTitle 由两条待记记录手动合并。确认拆开后将删除此合成记录，恢复原记录为待记："
        } else {
            "此$typeTitle 包含系统自动合并的关联记录。确认拆开后将恢复为以下待记记录："
        }
        textSize = 13f
        setTextColor(CaptureUi.textSecondary(uiCtx))
        setLineSpacing(0f, 1.25f)
        setPadding(0, 0, 0, dp(10))
    })

    fun addPreviewLine(label: String) {
        body.addView(TextView(self).apply {
            text = label
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
            fontFeatureSettings = "tnum"
            setTextColor(CaptureUi.textPrimary(uiCtx))
            background = CaptureUi.roundedBg(
                fillColor = CaptureUi.bgSubtle(uiCtx),
                radiusPx = dp(10),
                strokeWidthPx = dp(1),
                strokeColor = CaptureUi.border(uiCtx),
            )
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(6) }
        })
    }

    if (splitKind != null) {
        val fromLabel = item.assetName?.takeIf { it.isNotBlank() }
            ?: item.paymentMethodRaw?.takeIf { it.isNotBlank() }
            ?: "未指定账户"
        val toLabel = item.toAssetName?.takeIf { it.isNotBlank() } ?: "未指定账户"
        val parentSummary = when (splitKind) {
            PendingTransferPairer.AutoMergedSplitKind.RESTORED_TO_INCOME ->
                "收入 ${formatAmount(item.amountCents)}（$toLabel）"
            PendingTransferPairer.AutoMergedSplitKind.RESTORED_TO_EXPENSE ->
                "支出 ${formatAmount(item.amountCents)}（$fromLabel）"
            PendingTransferPairer.AutoMergedSplitKind.KEPT_TRANSFER ->
                "$typeTitle ${formatAmount(item.amountCents)}（$fromLabel → $toLabel）"
        }
        addPreviewLine(parentSummary)
    }

    for (child in children) {
        val childType = when {
            CaptureTypeRules.isRepayment(child.billType, child.subType) -> "还款"
            CaptureTypeRules.isTransferLike(child.billType, child.subType) -> "转账"
            CaptureTypeRules.isRefundLike(child.subType, child.needsRefundLink) -> "退款"
            child.billType == LocalBillType.TYPE_INCOME -> "收入"
            else -> "支出"
        }
        val childAccount = child.assetName?.takeIf { it.isNotBlank() }
            ?: child.paymentMethodRaw?.takeIf { it.isNotBlank() }
            ?: child.channel?.takeIf { it.isNotBlank() }
            ?: CaptureUi.friendlySourceLabel(child.source)
        addPreviewLine("$childType ${formatAmount(child.amountCents)}（$childAccount）")
    }

    val root = LinearLayout(self).apply { orientation = LinearLayout.VERTICAL }
    val headerBox = LinearLayout(self).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(18), dp(4), dp(18), dp(10))
    }
    headerBox.addView(CaptureUi.sheetHandle(self))
    headerBox.addView(
        CaptureUi.sheetHeader(
            activity = self,
            title = "拆开$typeTitle",
            subtitle = "恢复为合并前的独立待记记录",
        ) { sheetDialog?.dismiss() },
    )
    root.addView(headerBox)
    root.addView(
        ScrollView(self).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            addView(body)
        },
    )
    root.addView(View(self).apply {
        setBackgroundColor(CaptureUi.divider(uiCtx))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
    })
    val footer = LinearLayout(self).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(dp(18), dp(10), dp(18), dp(14))
    }
    footer.addView(
        CaptureUi.button(
            activity = self,
            text = "取消",
            textColor = CaptureUi.textSecondary(uiCtx),
            bgColor = CaptureUi.bgSubtle(uiCtx),
            strokeColor = CaptureUi.border(uiCtx),
            radiusDp = 11,
            paddingV = 10,
            textSizeSp = 13f,
            bold = false,
        ) { sheetDialog?.dismiss() },
        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) },
    )
    footer.addView(
        CaptureUi.button(
            activity = self,
            text = "确认拆开",
            textColor = CaptureUi.onBrand(uiCtx),
            bgColor = CaptureUi.brand(uiCtx),
            radiusDp = 11,
            paddingV = 10,
            textSizeSp = 13.5f,
        ) {
            sheetDialog?.dismiss()
            scope.launch {
                try {
                    val outcome = withContext(Dispatchers.IO) {
                        CaptureApp.from(self).repository.splitMergedTransfer(item.id)
                    }
                    if (outcome == null) {
                        toast("拆开失败，记录可能已被处理")
                        load()
                        return@launch
                    }
                    val message = when {
                        outcome.wasManualMerge -> "已拆开为原支出与原收入"
                        outcome.updatedParent?.billType == LocalBillType.TYPE_TRANSFER -> {
                            val hasIncomeChild = outcome.restoredChildren.any {
                                it.billType == LocalBillType.TYPE_INCOME
                            }
                            if (hasIncomeChild) "已拆开为原转账 + 原收入" else "已拆开为原转账 + 原记录"
                        }
                        else -> "已拆开并恢复为原待记记录"
                    }
                    toast(message)
                    load()
                    CaptureNotifier.refreshAll(self)
                } catch (t: Throwable) {
                    if (t is CancellationException) return@launch
                    toast("拆开失败：${t.message ?: t.javaClass.simpleName}")
                }
            }
        },
        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.4f),
    )
    root.addView(footer)

    sheetDialog = CaptureUi.showBottomSheet(self, root, cancelable = true)
}

private fun PendingListActivity.showSplitSingleTransferDialog(
    item: PaymentCapture,
    typeTitle: String,
) {
    val self = this
    var sheetDialog: Dialog? = null
    val fromLabel = item.assetName?.takeIf { it.isNotBlank() }
        ?: item.paymentMethodRaw?.takeIf { it.isNotBlank() }
        ?: "未指定账户"
    val toLabel = item.toAssetName?.takeIf { it.isNotBlank() } ?: "未指定账户"
    val incomeAccountLabel = item.toAssetName?.takeIf { it.isNotBlank() } ?: fromLabel

    val body = LinearLayout(self).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(18), dp(4), dp(18), dp(12))
    }
    body.addView(TextView(self).apply {
        text = "当前为单条$typeTitle（${formatAmount(item.amountCents)}），请选择处理方式："
        textSize = 13f
        fontFeatureSettings = "tnum"
        setTextColor(CaptureUi.textSecondary(uiCtx))
        setPadding(0, 0, 0, dp(10))
    })

    fun addOptionCard(title: String, subtitle: String, highlight: Boolean = false, onClick: () -> Unit) {
        val option = LinearLayout(self).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            isFocusable = true
            background = CaptureUi.rippleBg(
                fillColor = if (highlight) CaptureUi.brandSoft(uiCtx) else CaptureUi.bgSubtle(uiCtx),
                radiusPx = dp(12),
                strokeWidthPx = dp(1),
                strokeColor = if (highlight) CaptureUi.brandBorder(uiCtx) else CaptureUi.border(uiCtx),
            )
            setPadding(dp(13), dp(11), dp(13), dp(11))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(8) }
            setOnClickListener {
                sheetDialog?.dismiss()
                onClick()
            }
        }
        option.addView(TextView(self).apply {
            text = title
            textSize = 14f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(if (highlight) CaptureUi.brand(uiCtx) else CaptureUi.textPrimary(uiCtx))
        })
        option.addView(TextView(self).apply {
            text = subtitle
            textSize = 12f
            setTextColor(CaptureUi.textSecondary(uiCtx))
            setPadding(0, dp(3), 0, 0)
        })
        body.addView(option)
    }

    addOptionCard(
        title = "拆成 1 笔支出 + 1 笔收入",
        subtitle = "支出：$fromLabel / 收入：$toLabel",
        highlight = true,
    ) {
        executeSingleTransferAction("已拆成 1 笔支出 + 1 笔收入") {
            CaptureApp.from(self).repository.splitSingleTransferToExpenseAndIncome(item.id) != null
        }
    }
    addOptionCard(
        title = "改为支出",
        subtitle = "账户：$fromLabel",
    ) {
        executeSingleTransferAction("已改为支出") {
            CaptureApp.from(self).repository.convertTransferToExpense(item.id) != null
        }
    }
    addOptionCard(
        title = "改为收入",
        subtitle = "账户：$incomeAccountLabel",
    ) {
        executeSingleTransferAction("已改为收入") {
            CaptureApp.from(self).repository.convertTransferToIncome(item.id) != null
        }
    }

    val root = LinearLayout(self).apply { orientation = LinearLayout.VERTICAL }
    val headerBox = LinearLayout(self).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(18), dp(4), dp(18), dp(10))
    }
    headerBox.addView(CaptureUi.sheetHandle(self))
    headerBox.addView(
        CaptureUi.sheetHeader(
            activity = self,
            title = "拆开 / 转换$typeTitle",
            subtitle = "金额 ${formatAmount(item.amountCents)}",
        ) { sheetDialog?.dismiss() },
    )
    root.addView(headerBox)
    root.addView(
        ScrollView(self).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            addView(body)
        },
    )
    root.addView(View(self).apply {
        setBackgroundColor(CaptureUi.divider(uiCtx))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
    })
    val footer = LinearLayout(self).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(dp(18), dp(10), dp(18), dp(14))
    }
    footer.addView(
        CaptureUi.button(
            activity = self,
            text = "取消",
            textColor = CaptureUi.textSecondary(uiCtx),
            bgColor = CaptureUi.bgSubtle(uiCtx),
            strokeColor = CaptureUi.border(uiCtx),
            radiusDp = 11,
            paddingV = 10,
            textSizeSp = 13f,
            bold = false,
        ) { sheetDialog?.dismiss() },
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
    )
    root.addView(footer)

    sheetDialog = CaptureUi.showBottomSheet(self, root, cancelable = true)
}

private fun PendingListActivity.executeSingleTransferAction(
    successMessage: String,
    action: suspend () -> Boolean,
) {
    val self = this
    scope.launch {
        try {
            val ok = withContext(Dispatchers.IO) { action() }
            if (!ok) {
                toast("操作失败，记录状态可能已变化")
                load()
                return@launch
            }
            toast(successMessage)
            load()
            CaptureNotifier.refreshAll(self)
        } catch (t: Throwable) {
            if (t is CancellationException) return@launch
            toast("操作失败：${t.message ?: t.javaClass.simpleName}")
        }
    }
}

private suspend fun PendingListActivity.resolveCreditCardNames(): List<String> {
    val ctxAssets = latestSnapshot?.accountingContext?.assets
    if (ctxAssets != null) {
        return ctxAssets
            .filter { it.assetCategory == Asset.CATEGORY_CREDIT_CARD }
            .map { it.name }
    }
    return withContext(Dispatchers.IO) {
        runCatching {
            AppDatabase.getDatabase(this@resolveCreditCardNames)
                .assetDao()
                .getAllAssetsList()
                .filter { it.assetCategory == Asset.CATEGORY_CREDIT_CARD }
                .map { it.name }
        }.getOrDefault(emptyList())
    }
}

private fun formatTransferTimeDiff(diffMillis: Long): String = when {
    diffMillis < 1_000L -> "同一时间"
    diffMillis < 60_000L -> "相差 ${diffMillis / 1_000L} 秒"
    diffMillis < 3_600_000L -> "相差 ${diffMillis / 60_000L} 分钟"
    diffMillis < 86_400_000L -> "相差 ${diffMillis / 3_600_000L} 小时"
    else -> "相差 ${diffMillis / 86_400_000L} 天"
}
