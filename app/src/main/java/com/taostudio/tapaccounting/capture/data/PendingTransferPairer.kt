package com.taostudio.tapaccounting.capture.data

import com.taostudio.tapaccounting.capture.contract.CaptureStatus
import com.taostudio.tapaccounting.capture.contract.LocalBillType
import com.taostudio.tapaccounting.capture.dedup.DuplicateDetector
import org.json.JSONObject
import java.util.UUID
import kotlin.math.abs

/**
 * 待记收件箱手动配对「支出 + 收入 → 转账」与「转账拆开/回滚」的纯 Kotlin 逻辑（无 Android 依赖）。
 */
object PendingTransferPairer {

    const val MANUAL_TRANSFER_RULE_NAME: String = "手动合并转账"

    enum class AutoMergedSplitKind {
        RESTORED_TO_INCOME,
        RESTORED_TO_EXPENSE,
        KEPT_TRANSFER,
    }

    fun isPlainExpense(item: PaymentCapture): Boolean {
        if (CaptureTypeRules.isRefundLike(item.subType, item.needsRefundLink)) return false
        if (CaptureTypeRules.isTransferLike(item.billType, item.subType)) return false
        return item.billType == null || item.billType == LocalBillType.TYPE_EXPENSE
    }

    fun isPlainIncome(item: PaymentCapture): Boolean {
        if (CaptureTypeRules.isRefundLike(item.subType, item.needsRefundLink)) return false
        if (CaptureTypeRules.isTransferLike(item.billType, item.subType)) return false
        return item.billType == LocalBillType.TYPE_INCOME
    }

    fun normalizedCurrency(raw: String?): String =
        raw?.trim()?.ifBlank { "CNY" } ?: "CNY"

    fun accountKey(item: PaymentCapture): String =
        CaptureTypeRules.normalizeAssetKey(
            item.assetName?.takeIf { it.isNotBlank() } ?: item.paymentMethodRaw
        )

    fun canPairAsTransfer(a: PaymentCapture, b: PaymentCapture): Boolean {
        if (a.id == b.id) return false
        val amountA = a.amountCents ?: return false
        val amountB = b.amountCents ?: return false
        if (amountA <= 0L || amountA != amountB) return false
        if (!normalizedCurrency(a.currency).equals(normalizedCurrency(b.currency), ignoreCase = true)) {
            return false
        }
        val oppositePlain = (isPlainExpense(a) && isPlainIncome(b)) ||
            (isPlainIncome(a) && isPlainExpense(b))
        if (!oppositePlain) return false

        val keyA = accountKey(a)
        val keyB = accountKey(b)
        if (keyA.isNotEmpty() && keyB.isNotEmpty() && keyA == keyB) {
            return false
        }
        return true
    }

    fun findTransferCandidates(
        anchor: PaymentCapture,
        allPending: List<PaymentCapture>,
    ): List<PaymentCapture> {
        if (!isPlainExpense(anchor) && !isPlainIncome(anchor)) return emptyList()
        val amount = anchor.amountCents ?: return emptyList()
        if (amount <= 0L) return emptyList()

        return allPending
            .asSequence()
            .filter { it.status in CaptureStatus.PENDING_COUNT_STATUSES }
            .filter { canPairAsTransfer(anchor, it) }
            .sortedWith(
                compareBy<PaymentCapture> { abs(it.paidAt - anchor.paidAt) }
                    .thenByDescending { it.paidAt }
                    .thenByDescending { it.createdAt }
            )
            .toList()
    }

    fun buildSyntheticTransfer(
        expense: PaymentCapture,
        income: PaymentCapture,
        creditCardNames: Collection<String> = emptyList(),
        transferId: String = UUID.randomUUID().toString(),
        now: Long = System.currentTimeMillis(),
    ): PaymentCapture {
        val fromAsset = expense.assetName?.takeIf { it.isNotBlank() }
            ?: expense.paymentMethodRaw?.takeIf { it.isNotBlank() }
        val fromRaw = expense.paymentMethodRaw?.takeIf { it.isNotBlank() }
            ?: expense.assetName?.takeIf { it.isNotBlank() }
        val toAsset = income.assetName?.takeIf { it.isNotBlank() }
            ?: income.paymentMethodRaw?.takeIf { it.isNotBlank() }

        val subType = CaptureTypeRules.correctedSubTypeForCreditCardTarget(
            billType = LocalBillType.TYPE_TRANSFER,
            subType = LocalBillType.SUBTYPE_NORMAL,
            toAssetName = toAsset,
            creditCardNames = creditCardNames,
        ) ?: LocalBillType.SUBTYPE_NORMAL

        val fromLabel = fromAsset ?: CaptureMerchant.preferred(expense)?.takeIf { it.isNotBlank() }
        val toLabel = toAsset ?: CaptureMerchant.preferred(income)?.takeIf { it.isNotBlank() }
        val merchant = when {
            fromLabel != null && toLabel != null -> "$fromLabel → $toLabel"
            fromLabel != null -> fromLabel
            toLabel != null -> toLabel
            else -> "转账"
        }

        val rawJson = JSONObject().apply {
            put("manualTransferMerge", true)
            put("expenseId", expense.id)
            put("incomeId", income.id)
        }.toString()

        return PaymentCapture(
            id = transferId,
            source = expense.source,
            sourceTxnId = null,
            amountCents = expense.amountCents,
            currency = expense.currency.ifBlank { income.currency.ifBlank { "CNY" } },
            merchant = merchant,
            categoryName = null,
            categorySource = null,
            categoryRuleId = null,
            paymentMethodRaw = fromRaw,
            assetId = null,
            assetName = fromAsset,
            toAssetName = toAsset,
            paidAt = minOf(expense.paidAt, income.paidAt),
            capturedAt = maxOf(expense.capturedAt, income.capturedAt),
            bookName = expense.bookName?.takeIf { it.isNotBlank() }
                ?: income.bookName?.takeIf { it.isNotBlank() },
            note = mergeNotes(expense.note, income.note),
            billType = LocalBillType.TYPE_TRANSFER,
            subType = subType,
            needsRefundLink = false,
            refundSourceBillId = null,
            status = CaptureStatus.PENDING,
            splitRequested = false,
            excludeFromStats = expense.excludeFromStats || income.excludeFromStats,
            needsAmount = false,
            rawJson = rawJson,
            ruleVersion = null,
            ruleName = MANUAL_TRANSFER_RULE_NAME,
            sourceAppVersion = null,
            groupId = null,
            channel = DuplicateDetector.mergeChannels(
                expense.channel,
                income.channel,
                expense.source,
                income.source,
            ),
            createdAt = now,
            updatedAt = now,
        )
    }

    fun isManualTransferMerge(capture: PaymentCapture): Boolean {
        if (!CaptureTypeRules.isTransferLike(capture.billType, capture.subType)) return false
        val raw = capture.rawJson?.trim().orEmpty()
        if (raw.isNotEmpty()) {
            val marked = runCatching {
                JSONObject(raw).optBoolean("manualTransferMerge", false)
            }.getOrDefault(false)
            if (marked) return true
        }
        return capture.ruleName == MANUAL_TRANSFER_RULE_NAME
    }

    fun classifyAutoMergedSplit(
        parent: PaymentCapture,
        children: List<PaymentCapture>,
    ): AutoMergedSplitKind {
        val isRepayment = CaptureTypeRules.isRepayment(parent.billType, parent.subType) ||
            parent.billType == LocalBillType.TYPE_REPAYMENT
        if (isRepayment || hasRechargeWalletMarker(parent.rawJson) || isTransferRuleName(parent.ruleName)) {
            return AutoMergedSplitKind.KEPT_TRANSFER
        }

        val hasPlainExpenseChild = children.any { isPlainExpense(it) }
        val hasPlainIncomeChild = children.any { isPlainIncome(it) }
        val remainingChannel = stripChildChannels(parent, children)

        if (hasPlainExpenseChild && !parent.toAssetName.isNullOrBlank()) {
            if (!hasTransferKeyword(remainingChannel)) {
                return AutoMergedSplitKind.RESTORED_TO_INCOME
            }
            return AutoMergedSplitKind.KEPT_TRANSFER
        }

        if (hasPlainIncomeChild &&
            !hasPlainExpenseChild &&
            !hasTransferKeyword(parent.merchant) &&
            !hasTransferKeyword(remainingChannel) &&
            children.any { isRechargeIncomeLike(it) } &&
            parent.channel?.contains("+") == true
        ) {
            return AutoMergedSplitKind.RESTORED_TO_EXPENSE
        }

        return AutoMergedSplitKind.KEPT_TRANSFER
    }

    fun buildRestoredAutoMergedParent(
        parent: PaymentCapture,
        children: List<PaymentCapture>,
        now: Long = System.currentTimeMillis(),
    ): PaymentCapture {
        val cleanedChannel = stripChildChannels(parent, children).takeIf { it.isNotBlank() }
        return when (classifyAutoMergedSplit(parent, children)) {
            AutoMergedSplitKind.RESTORED_TO_INCOME -> {
                val restoredAsset = parent.toAssetName?.takeIf { it.isNotBlank() } ?: parent.assetName
                parent.copy(
                    billType = LocalBillType.TYPE_INCOME,
                    subType = LocalBillType.SUBTYPE_NORMAL,
                    assetName = restoredAsset,
                    paymentMethodRaw = restoredAsset ?: parent.paymentMethodRaw,
                    toAssetName = null,
                    categoryName = null,
                    categorySource = null,
                    categoryRuleId = null,
                    channel = cleanedChannel,
                    updatedAt = now,
                )
            }
            AutoMergedSplitKind.RESTORED_TO_EXPENSE -> {
                parent.copy(
                    billType = LocalBillType.TYPE_EXPENSE,
                    subType = LocalBillType.SUBTYPE_NORMAL,
                    toAssetName = null,
                    categoryName = null,
                    categorySource = null,
                    categoryRuleId = null,
                    channel = cleanedChannel,
                    updatedAt = now,
                )
            }
            AutoMergedSplitKind.KEPT_TRANSFER -> {
                parent.copy(
                    channel = cleanedChannel ?: parent.channel,
                    updatedAt = now,
                )
            }
        }
    }

    fun stripChildChannels(parent: PaymentCapture, children: List<PaymentCapture>): String {
        val parentTokens = splitChannels(parent.channel)
        if (parentTokens.isEmpty()) {
            return sourceFallbackChannel(parent.source)
        }
        val childTokens = children
            .flatMap { child ->
                val explicit = splitChannels(child.channel)
                if (explicit.isNotEmpty()) explicit else listOfNotNull(sourceFallbackChannel(child.source).takeIf { it.isNotEmpty() })
            }
            .toSet()
        val remaining = parentTokens.filterNot { it in childTokens }
        if (remaining.isNotEmpty()) {
            return remaining.joinToString(" + ")
        }
        val fallback = sourceFallbackChannel(parent.source)
        return fallback.ifEmpty { parent.channel?.trim().orEmpty() }
    }

    private fun splitChannels(channel: String?): List<String> =
        channel?.trim().orEmpty()
            .split("+")
            .map { it.trim() }
            .filter { it.isNotEmpty() }

    private fun sourceFallbackChannel(source: String?): String = when (source?.trim()) {
        "WECHAT" -> "微信支付"
        "ALIPAY" -> "支付宝"
        "SMS" -> "银行短信"
        else -> source?.trim().orEmpty()
    }

    private fun mergeNotes(n1: String?, n2: String?): String? {
        val t1 = n1?.trim().orEmpty()
        val t2 = n2?.trim().orEmpty()
        return when {
            t1.isEmpty() -> t2.takeIf { it.isNotEmpty() }
            t2.isEmpty() -> t1.takeIf { it.isNotEmpty() }
            t1 == t2 -> t1
            t1.contains(t2) -> t1
            t2.contains(t1) -> t2
            else -> "$t1；$t2"
        }
    }

    private fun hasRechargeWalletMarker(rawJson: String?): Boolean {
        val raw = rawJson?.trim().orEmpty()
        if (raw.isEmpty()) return false
        return raw.contains("\"walletKind\":\"recharge\"") ||
            raw.contains("\"walletKind\": \"recharge\"")
    }

    private fun isTransferRuleName(ruleName: String?): Boolean {
        val rule = ruleName?.trim().orEmpty()
        if (rule.isEmpty()) return false
        return rule.contains("转账") ||
            rule.contains("提现") ||
            rule.contains("还款") ||
            rule.contains("充值")
    }

    private fun hasTransferKeyword(text: String?): Boolean {
        val value = text?.trim().orEmpty()
        if (value.isEmpty()) return false
        return value.contains("转账") ||
            value.contains("提现") ||
            value.contains("还款")
    }

    private fun isRechargeIncomeLike(capture: PaymentCapture): Boolean {
        val text = "${capture.merchant.orEmpty()} ${capture.channel.orEmpty()} ${capture.rawJson.orEmpty()}"
        return text.contains("充值") || text.contains("存入") || text.contains("转存")
    }
}
