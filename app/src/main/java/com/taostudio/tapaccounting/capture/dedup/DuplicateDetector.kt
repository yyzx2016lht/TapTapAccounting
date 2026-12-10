package com.taostudio.tapaccounting.capture.dedup

import com.taostudio.tapaccounting.capture.contract.CaptureStatus
import com.taostudio.tapaccounting.capture.contract.LocalBillType
import com.taostudio.tapaccounting.capture.data.CaptureMerchant
import com.taostudio.tapaccounting.capture.data.CaptureTypeRules
import com.taostudio.tapaccounting.capture.data.PaymentCapture
import org.json.JSONObject
import kotlin.math.abs

/**
 * 跨渠道交易自动去重检测与合并器。
 *
 * 核心对齐 AutoAccounting 权威去重逻辑：
 * 1. 同一笔交易被多个渠道捕获（如微信支付凭单 + 银行卡动账短信）：
 *    - 时间窗口：±300 秒（5分钟）
 *    - 金额完全一致
 *    - 渠道不同 -> 判定为同一笔交易的重复记录，智能合并为一条最完整的待记账单。
 * 2. 同一渠道连续支付（如在自动售货机连续买两次 5 元饮料）：
 *    - 渠道与来源一致，时间相差 > 2 秒 -> 判定为多次真实付款，绝不误杀！
 */
object DuplicateDetector {

    /** 默认时间窗口（毫秒）：5分钟 */
    const val DEFAULT_WINDOW_MILLIS: Long = 300_000L

    /**
     * 能当去重父账单的状态。
     *
     * 对齐自动记账的思路：账本里已经记过的账单同样可以接住晚到的重复报文
     * （典型是微信先记、银行动账推送 20 秒~75 分钟后才到）。
     * RECORDED 父单只允许「把新记录标成 DUPLICATE」，不允许 merge 回写，
     * 由 CaptureRepository 控制。
     */
    private val DEDUP_PARENT_STATUSES = setOf(
        CaptureStatus.PENDING,
        CaptureStatus.AI_DRAFT,
        CaptureStatus.POSSIBLE_DUPLICATE,
        CaptureStatus.RECORDED,
    )

    private fun normalizedCurrency(raw: String?): String =
        raw?.trim()?.ifBlank { "CNY" } ?: "CNY"

    private fun currenciesMatch(a: String?, b: String?): Boolean =
        normalizedCurrency(a).equals(normalizedCurrency(b), ignoreCase = true)

    /**
     * 在候选列表中查找最匹配的父账单。
     */
    fun findDuplicate(
        incoming: PaymentCapture,
        candidates: List<PaymentCapture>,
        rechargeAssetNames: Set<String> = emptySet(),
    ): PaymentCapture? {
        val incomingAmount = incoming.amountCents ?: return null
        if (incomingAmount <= 0L) return null

        // 优先未记账的父单：能 merge 到待记里就不要写进已记账那条。
        // 已记账父单只在没有待记父单时才接住，避免历史账单被静默吞掉。
        return candidates
            .asSequence()
            .filter { candidate ->
                candidate.id != incoming.id &&
                    candidate.groupId == null &&
                    candidate.status in DEDUP_PARENT_STATUSES
            }
            .sortedBy { if (it.status == CaptureStatus.RECORDED) 1 else 0 }
            .firstOrNull { isDuplicate(incoming, it, rechargeAssetNames) }
    }

    /**
     * 转账 ↔ 到账收款 判重。
     *
     * 典型场景（真机 2026-11-05）：微信零钱提现到招商银行，微信先产生一条转账记录，
     * 两秒后招商银行再推送一条“收款人民币 10.00”。来源渠道不同、billType 一边是转账
     * 一边是收入，普通去重会认为是两笔；但它其实是同一笔资金动作的流出与流入。
     *
     * 判定条件（全部满足）：
     * 1. [income] 是收入，[transfer] 是转账；
     * 2. 金额完全一致（宁可漏判，也不把金额不同的人情往来吞掉）；
     * 3. 时间差在用户配置的窗口内（默认 300 秒）；
     * 4. 入账账户与转账的目标账户**映射后完全一致**（两侧都必须有资产名；
     *    招商银行1 / 招商银行2 这类同前缀的不同卡不会互判；转给对方个人不参与判重）。
     */
    fun isTransferIncomeDuplicate(
        income: PaymentCapture,
        transfer: PaymentCapture,
        windowMillis: Long = DEFAULT_WINDOW_MILLIS,
    ): Boolean {
        if (income.id == transfer.id) return false
        if (income.billType != LocalBillType.TYPE_INCOME) return false
        if (transfer.billType != LocalBillType.TYPE_TRANSFER) return false

        val amount = income.amountCents ?: return false
        if (amount <= 0L || amount != transfer.amountCents) return false

        if (abs(income.paidAt - transfer.paidAt) > windowMillis.coerceAtLeast(0L)) return false

        // 币种不同不是同一笔资金动作（空按 CNY，忽略大小写）。
        if (!currenciesMatch(income.currency, transfer.currency)) return false

        return assetsCompatible(income.assetName, transfer.toAssetName)
    }

    /**
     * 入账账户 vs 转账目标账户。
     *
     * 只看**映射后的资产名**：两边都是“招商银行”才算同一账户。
     * 不再做前缀/包含匹配 —— 用户给两张卡分别映射“招商银行1”“招商银行2”时，
     * 它们共享“招商银行”前缀，但必须是两个不同资产，不能互判重复。
     * 卡号后缀（如“(4852)”）在归一化时去掉；两侧都必须有资产名。
     */
    private fun assetsCompatible(incomeAsset: String?, transferTargetAsset: String?): Boolean {
        val a = normalizeAssetName(incomeAsset)
        val b = normalizeAssetName(transferTargetAsset)
        if (a.isEmpty() || b.isEmpty()) return false
        return a == b
    }

    private fun normalizeAssetName(raw: String?): String = CaptureTypeRules.normalizeAssetKey(raw)

    /**
     * 重复裁决规则：
     * 1. 金额必须完全一致。
     * 2. 交易类型（支出/收入）若均存在，必须一致。
     * 3. 时间差超过时间窗口（300s） -> 非重复。
     * 4. 时间完全一致 -> 重复（同一事件多次重放/重发）。
     * 5. 渠道存在重叠（如均为微信支付，或一方已合并该渠道）-> 【非重复】，视为连续付款。
     * 6. 无重叠渠道（如 微信支付 vs 招商银行短信） -> 判定为【重复】！
     * 7. 同来源的提现/转账阶段报文（发起/到账/确认收款，5分钟内、金额一致）-> 判定为【重复】。
     * 8. 流水号不参与判重：同一笔交易不同报文的流水号经常不一致。
     */
    fun isDuplicate(
        incoming: PaymentCapture,
        existing: PaymentCapture,
        rechargeAssetNames: Set<String> = emptySet(),
    ): Boolean {
        // 待补金额记录（amountCents 为 null / 0 / 负数）之间没有“金额一致”可言，
        // 直接判为不同交易，避免两笔待补金额记录被误合并。
        val incomingAmount = incoming.amountCents
        val existingAmount = existing.amountCents
        if (incomingAmount == null || existingAmount == null ||
            incomingAmount <= 0L || existingAmount <= 0L
        ) {
            return false
        }
        if (incomingAmount != existingAmount) return false

        val timeDiff = abs(incoming.paidAt - existing.paidAt)
        if (timeDiff > DEFAULT_WINDOW_MILLIS) return false

        // 币种不同不是同一笔交易：避免把外币账单并进人民币账单（空按 CNY，忽略大小写）。
        if (!currenciesMatch(incoming.currency, existing.currency)) return false

        // 微信转账收款的两条上报：WCDB 主消息 + remittance 到账回调。
        // 两条的流水号来源不同（transferid/transcationid + paysubtype vs transcationid），
        // 渠道标签也一个带“详情”一个不带；同渠道保护会把它们当成两笔独立收款。
        // 金额一致且到账时间相差不超过 1 分钟时，按同一笔处理。
        if (isWechatTransferReceiptPair(incoming, existing)) return true

        // 提现/转账会先后产生“发起”“到账”两三条不同报文，它们不是两笔付款。
        // 这些报文常常流水号不同、billType 也会被规则识别成支出/收入/转账中的不同值，
        // 所以必须在下面的类型与流水号校验之前裁决，否则永远合并不了（真机已验证）。
        if (isTransferStatusPair(incoming, existing)) return true

        // 银行公众号/动账通知 vs 支付账单（如微信支付凭证 vs 招行公众号），5分钟内、金额一致视为重复
        if (isBankPaymentPair(incoming, existing)) return true

        // 还款 vs 转出账户支出：同一笔资金动作的流出与还款两条报文。
        // 必须在下面的“类型不同不算重复”之前裁决，否则 2/1 和 0/0 永远合并不了。
        if (isRepaymentFundingPair(incoming, existing)) return true

        // 充值转账/到账 ↔ 付款支出：同一笔资金从付款账户流进充值账户。
        // 同样必须在“类型不同不算重复”之前裁决。
        if (isRechargeTransferExpensePair(incoming, existing, rechargeAssetNames)) return true
        if (isRechargeIncomeExpensePair(incoming, existing, rechargeAssetNames)) return true

        // 交易类型不同不属于普通重复（应由转账识别处理）
        if (incoming.billType != null && existing.billType != null && incoming.billType != existing.billType) {
            return false
        }

        // 同一笔退款的不同阶段：转账退款状态 + 退款到账通知 + 银行到账。
        // 它们通常流水号不同、结构不同，但金额、对方、到账时间一致。
        if (isSameRefundEvent(incoming, existing)) return true

        // 通知类消息：同一条通知可能从两个入口各来一次，消息 ID 不同，但内容完全一样。
        // 必须先于“同来源不同流水号 = 不同交易”的硬否决，否则会像 37.77 / 退款通知一样漏判。
        if (isSameNotificationContent(incoming, existing)) return true

        // 对齐自动记账：不再用“商户名不同”否决合并。
        // 同一时间同金额的跨渠道报文，默认按同一笔处理；误合并可在历史里解除。
        // （merchantsConflict 仍留给 CaptureBillMatch 的“疑似已记”判断，那个只提醒不合并。）

        // 中等把握：同一来源、通知类、金额相同、时间很近、商户/渠道一致。
        // 允许自动合并，用户可在历史记录里恢复为待记。
        if (isLikelyNotificationDuplicate(incoming, existing)) return true

        // 对齐自动记账：流水号不参与判重。
        // 同一笔交易在不同报文里流水号经常不一样（真机已确认），拿它当“两笔”的证据会漏判。

        // 1. 同渠道且订单号/流水号或可信真实商户明确冲突 -> 不同交易（防止同秒合单连付被吞）
        //    银行动账（动账提醒/银行名）与通用支付词（微信支付/支付宝）不触发商户冲突，
        //    跨渠道报文（如微信/支付宝主单 vs 银行动账推送）也不受商户名限制。
        val sameChannel = !isRefundLike(incoming) && !isRefundLike(existing) && hasChannelOverlap(incoming, existing)
        if (sameChannel && (hasDistinctSameChannelOrderId(incoming, existing) || merchantsConflict(incoming, existing))) {
            return false
        }

        // 2. 时间戳完全相同 -> 视为同一笔交易（已排除同渠道不同订单或不同真实商户）
        if (incoming.paidAt == existing.paidAt) return true

        // 3. 同渠道/同方式 -> 两笔（连续付款给同一商户）；但退款特征豁免同渠道拦截
        if (sameChannel) {
            return false
        }

        // 4. 渠道不同（如 微信支付 vs 银行动账短信）或退款事件 -> 判定为重复
        return true
    }

    /**
     * 提取并规范化账单所包含的渠道集合。
     * 格式如 "微信支付 + 招商银行短信" -> {"微信支付", "招商银行短信"}
     */
    fun extractChannels(channel: String?, source: String?): Set<String> {
        val result = mutableSetOf<String>()
        val raw = channel?.trim().orEmpty()
        if (raw.isNotEmpty()) {
            raw.split("+").map { it.trim() }.filter { it.isNotEmpty() }.forEach { result.add(it) }
        } else {
            val fallback = when (source?.trim()) {
                "WECHAT" -> "微信支付"
                "ALIPAY" -> "支付宝"
                "SMS" -> "银行短信"
                else -> source?.trim().orEmpty()
            }
            if (fallback.isNotEmpty()) result.add(fallback)
        }
        return result
    }

    private val ORDER_TXN_ID_REGEX = Regex(
        """(?:tradeNO=|\\?"(?:tradeNo|tradeNumber)\\?"\s*:\s*\\?")([A-Za-z0-9_-]{8,})""",
    )

    private fun extractOrderTxnId(rawJson: String?): String? {
        val raw = rawJson?.trim().orEmpty()
        if (raw.isEmpty()) return null
        return ORDER_TXN_ID_REGEX.find(raw)?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }
    }

    /**
     * 同来源、同渠道下，若双方都有明确的订单号/流水号且不相等，说明是两笔独立订单
     * （例如支付宝同秒合单连付三笔 1 元，mct 都对齐到同一秒，但 tradeNO 不同）。
     */
    private fun hasDistinctSameChannelOrderId(a: PaymentCapture, b: PaymentCapture): Boolean {
        if (a.source.isNotBlank() && b.source.isNotBlank() && a.source != b.source) return false
        val txnA = a.sourceTxnId?.trim()?.takeIf { it.isNotEmpty() }
        val txnB = b.sourceTxnId?.trim()?.takeIf { it.isNotEmpty() }
        if (txnA != null && txnB != null && txnA != txnB) return true
        val orderA = extractOrderTxnId(a.rawJson)
        val orderB = extractOrderTxnId(b.rawJson)
        return orderA != null && orderB != null && orderA != orderB
    }

    /**
     * 判断两笔账单是否存在重叠渠道。
     */
    fun hasChannelOverlap(c1: PaymentCapture, c2: PaymentCapture): Boolean {
        val set1 = extractChannels(c1.channel, c1.source)
        val set2 = extractChannels(c2.channel, c2.source)
        if (set1.any { it in set2 }) return true

        // 如果 source 相同且 paymentMethodRaw 相同且非空
        val m1 = c1.paymentMethodRaw?.trim().orEmpty()
        val m2 = c2.paymentMethodRaw?.trim().orEmpty()
        if (c1.source.isNotBlank() && c1.source == c2.source && m1.isNotEmpty() && m1 == m2) {
            return true
        }

        return false
    }

    /**
     * 微信转账收款的两条上报：
     * - WCDB 转账消息：渠道「微信[转账收款]」；
     * - remittance 到账回调：渠道「微信[转账收款详情]」。
     *
     * 两者金额一致、到账时间相差不超过 1 分钟，且恰好一条是主消息、一条是详情时，
     * 视为同一笔。流水号不参与：主消息取 transferid/transcationid + paysubtype，
     * 回调取 transcationid，天然对不上。
     *
     * 两条主消息或两条详情都不在此规则内；已经合并过的父单（同时含两个渠道）
     * 也不再接新记录，避免把同一分钟内的两次真实收款吞掉。
     */
    private fun isWechatTransferReceiptPair(a: PaymentCapture, b: PaymentCapture): Boolean {
        if (a.source != "WECHAT" || b.source != "WECHAT") return false
        if (a.billType != LocalBillType.TYPE_INCOME || b.billType != LocalBillType.TYPE_INCOME) return false
        if (isRefundLike(a) || isRefundLike(b)) return false

        val amount = a.amountCents ?: return false
        if (amount <= 0L || amount != b.amountCents) return false
        if (!currenciesMatch(a.currency, b.currency)) return false
        if (abs(a.paidAt - b.paidAt) > WECHAT_TRANSFER_RECEIPT_WINDOW_MS) return false

        val aMain = hasWechatTransferReceiptMainChannel(a)
        val aDetail = hasWechatTransferReceiptDetailChannel(a)
        val bMain = hasWechatTransferReceiptMainChannel(b)
        val bDetail = hasWechatTransferReceiptDetailChannel(b)

        // 只认“纯主消息 + 纯详情”各一条。
        // 已经合并过的父单同时含两个渠道，不再接新的主消息/详情，
        // 避免同一分钟内两个人各转同额时，第二笔被第一笔的父单吞掉。
        return (aMain && !aDetail && bDetail && !bMain) ||
            (aDetail && !aMain && bMain && !bDetail)
    }

    private fun hasWechatTransferReceiptMainChannel(capture: PaymentCapture): Boolean =
        capture.channel.orEmpty()
            .split("+")
            .any { it.contains("转账收款") && !it.contains("详情") }

    private fun hasWechatTransferReceiptDetailChannel(capture: PaymentCapture): Boolean =
        capture.channel.orEmpty()
            .split("+")
            .any { it.contains("转账收款") && it.contains("详情") }

    /**
     * 转账/提现的“发起/到账/确认收款”是同一笔资金动作的不同阶段，不是两笔付款。
     * 要求来源相同、至少一侧是转账、文案明确包含阶段关键词；
     * 普通两人转账、连续同金额付款不会被误合并。
     */
    private fun isTransferStatusPair(a: PaymentCapture, b: PaymentCapture): Boolean {
        val aTransfer = a.billType == LocalBillType.TYPE_TRANSFER
        val bTransfer = b.billType == LocalBillType.TYPE_TRANSFER
        // 至少一侧是转账；另一侧可能是“到账”被规则识别成收入，仍属于同一笔提现。
        if (!aTransfer && !bTransfer) return false
        if (a.source != b.source) return false
        val text = buildString {
            append(a.merchant.orEmpty())
            append(' ')
            append(b.merchant.orEmpty())
            append(' ')
            append(a.channel.orEmpty())
            append(' ')
            append(b.channel.orEmpty())
            append(' ')
            append(a.note.orEmpty())
            append(' ')
            append(b.note.orEmpty())
        }
        return text.contains("提现") ||
            text.contains("到账") ||
            text.contains("发起") ||
            text.contains("确认收款")
    }

    /**
     * 还款 ↔ 转出账户支出。
     *
     * 真机 2026-11-13：支付宝「花呗还款 57.41（建设银行储蓄卡）」先到，
     * 20 秒后建设银行动账「支出 57.41」才到。两边类型是 2/1 与 0/0，
     * 普通判重因类型不同放过、银行配对也被类型冲突否决，最后只能手动「已不计」。
     *
     * 判定条件（金额/币种/时间窗已在 [isDuplicate] 校验）：
     * 1. 恰好一侧是还款（2/1 或历史 3），另一侧是普通支出（非退款）；
     * 2. 转出账户与支出账户映射后一致，两侧都必须有资产名；
     * 3. 已入账的父单只能是还款侧 —— 不能把新还款吞进已入账的支出。
     */
    private fun isRepaymentFundingPair(incoming: PaymentCapture, existing: PaymentCapture): Boolean {
        val incomingRepayment = isRepaymentCapture(incoming)
        val existingRepayment = isRepaymentCapture(existing)
        if (incomingRepayment == existingRepayment) return false

        val repayment = if (incomingRepayment) incoming else existing
        val expense = if (incomingRepayment) existing else incoming
        if (!isPlainExpense(expense)) return false
        if (repayment.toAssetName.isNullOrBlank()) return false
        if (existing.status == CaptureStatus.RECORDED && !existingRepayment) return false

        val from = normalizeAssetName(repayment.assetName ?: repayment.paymentMethodRaw)
        val paidFrom = normalizeAssetName(expense.assetName ?: expense.paymentMethodRaw)
        if (from.isEmpty() || paidFrom.isEmpty()) return false
        return from == paidFrom
    }

    private fun isRepaymentCapture(capture: PaymentCapture): Boolean =
        capture.billType == LocalBillType.TYPE_REPAYMENT ||
            CaptureTypeRules.isRepayment(capture.billType, capture.subType)

    private fun isPlainExpense(capture: PaymentCapture): Boolean =
        capture.billType == LocalBillType.TYPE_EXPENSE &&
            capture.subType != LocalBillType.SUBTYPE_REFUND &&
            !capture.needsRefundLink

    /**
     * 钱包/卡类“充值”通知生成的转账。
     *
     * 不绑定具体 App 或资产名：插件在 rawJson 写 `walletKind=recharge`，渠道名含“充值”也认。
     * 转入资产由主应用的资产映射解析，资产改名不影响这里的判断。
     */
    private fun isRechargeTransfer(capture: PaymentCapture): Boolean {
        if (capture.billType != LocalBillType.TYPE_TRANSFER) return false
        if (capture.toAssetName.isNullOrBlank()) return false
        val raw = capture.rawJson.orEmpty()
        if (raw.contains("\"walletKind\":\"recharge\"") || raw.contains("\"walletKind\": \"recharge\"")) {
            return true
        }
        return capture.channel.orEmpty().contains("充值")
    }

    /**
     * 充值类支出的商户/渠道关键词。
     *
     * 只在“转账还不知道付款账户”时用来挑第一笔支出，避免把同金额的普通消费吞进来；
     * 转账已经知道付款账户后，只按账户一致配对，不再看关键词。
     */
    private val TOP_UP_EXPENSE_KEYWORDS = listOf(
        "岭南通", "羊城通", "深圳通", "交通卡", "公交卡", "一卡通", "通卡", "储值卡",
    )

    private fun looksLikeTopUpExpense(capture: PaymentCapture): Boolean {
        val text = "${capture.merchant.orEmpty()} ${capture.channel.orEmpty()}"
        return TOP_UP_EXPENSE_KEYWORDS.any { text.contains(it) }
    }

    private fun isRechargeAsset(name: String?, rechargeAssetNames: Set<String>): Boolean {
        val asset = normalizeAssetName(name)
        if (asset.isEmpty()) return false
        return rechargeAssetNames.any { normalizeAssetName(it) == asset }
    }

    /**
     * 充值转账 ↔ 付款支出。
     *
     * 典型：微信“岭南通 50.00”支出 + 钱包“充值成功 50.00”。
     * 条件：
     * 1. 恰好一侧是充值转账（walletKind=recharge / 渠道含充值），另一侧是普通支出；
     * 2. 金额、币种一致，时间差在 5 分钟内；
     * 3. 转账已知付款账户时，支出账户必须一致；
     *    未知时只认充值类商户，或“转入资产是充值账户 + 支出是银行通知”。
     */
    fun isRechargeTransferExpensePair(
        a: PaymentCapture,
        b: PaymentCapture,
        rechargeAssetNames: Set<String> = emptySet(),
    ): Boolean {
        val (transfer, expense) = when {
            isRechargeTransfer(a) && isPlainExpense(b) -> a to b
            isRechargeTransfer(b) && isPlainExpense(a) -> b to a
            else -> return false
        }
        if (transfer.id == expense.id) return false

        val amount = transfer.amountCents ?: return false
        if (amount <= 0L || amount != expense.amountCents) return false
        if (!currenciesMatch(transfer.currency, expense.currency)) return false
        if (abs(transfer.paidAt - expense.paidAt) > DEFAULT_WINDOW_MILLIS) return false

        val fromAsset = normalizeAssetName(transfer.assetName)
        val expenseAsset = normalizeAssetName(expense.assetName ?: expense.paymentMethodRaw)
        if (fromAsset.isNotEmpty()) {
            return expenseAsset.isNotEmpty() && fromAsset == expenseAsset
        }
        if (looksLikeTopUpExpense(expense)) return true
        // 直接用工行/建行卡充值、没有微信/支付宝账单时，支出侧只有银行动账：
        // 转入资产是充值账户（公交卡/话费/储值卡）且支出是银行通知，也认。
        return isRechargeAsset(transfer.toAssetName, rechargeAssetNames) && isBankNotification(expense)
    }

    /**
     * 充值到账（收入） ↔ 付款支出。
     *
     * 有些卡/钱包的“到账”会被识别成收入而不是转账。满足以下条件才合并：
     * 1. 收入落到的资产是充值账户（公交卡/话费/储值卡）；
     * 2. 收入文案含“充值/存入/转存”；
     * 3. 另一侧是普通支出，两个账户不同；
     * 4. 金额、币种一致，时间差在 5 分钟内。
     */
    fun isRechargeIncomeExpensePair(
        a: PaymentCapture,
        b: PaymentCapture,
        rechargeAssetNames: Set<String> = emptySet(),
    ): Boolean {
        val (income, expense) = when {
            isRechargeIncome(a, rechargeAssetNames) && isPlainExpense(b) -> a to b
            isRechargeIncome(b, rechargeAssetNames) && isPlainExpense(a) -> b to a
            else -> return false
        }
        if (income.id == expense.id) return false

        val amount = income.amountCents ?: return false
        if (amount <= 0L || amount != expense.amountCents) return false
        if (!currenciesMatch(income.currency, expense.currency)) return false
        if (abs(income.paidAt - expense.paidAt) > DEFAULT_WINDOW_MILLIS) return false

        val incomeAsset = normalizeAssetName(income.assetName)
        val expenseAsset = normalizeAssetName(expense.assetName ?: expense.paymentMethodRaw)
        if (incomeAsset.isEmpty() || expenseAsset.isEmpty()) return false
        return incomeAsset != expenseAsset
    }

    private fun isRechargeIncome(capture: PaymentCapture, rechargeAssetNames: Set<String>): Boolean {
        if (capture.billType != LocalBillType.TYPE_INCOME) return false
        // 退款/返现也可能写“存入”，不能当成充值到账去和一笔支出合并。
        if (capture.subType == LocalBillType.SUBTYPE_REFUND || capture.needsRefundLink) return false
        if (!isRechargeAsset(capture.assetName, rechargeAssetNames)) return false
        val text = "${capture.merchant.orEmpty()} ${capture.channel.orEmpty()} ${capture.rawJson.orEmpty()}"
        return text.contains("充值") || text.contains("存入") || text.contains("转存")
    }

    /**
     * 收入 + 支出 → 转账（充值到账场景）。
     *
     * 到账侧保留为父单，支出侧补上付款账户；父单 id 不变，子单由调用方标 DUPLICATE。
     * 只有 [isRechargeIncomeExpensePair] 已经裁决为同一笔时才会走到这里，
     * 所以这里不需要再查一次充值账户。
     */
    private fun mergeRechargeIncomeExpense(
        existing: PaymentCapture,
        incoming: PaymentCapture,
    ): PaymentCapture? {
        val (income, expense) = when {
            existing.billType == LocalBillType.TYPE_INCOME && isPlainExpense(incoming) -> existing to incoming
            incoming.billType == LocalBillType.TYPE_INCOME && isPlainExpense(existing) -> incoming to existing
            else -> return null
        }
        // 父单 id 必须保持 existing.id：若返回 incoming.id，调用方会把子单复活成 PENDING，
        // 原账单又仍是 PENDING，造成双重记账且 groupId 链断裂。
        return existing.copy(
            billType = LocalBillType.TYPE_TRANSFER,
            subType = LocalBillType.SUBTYPE_NORMAL,
            assetName = expense.assetName?.takeIf { it.isNotBlank() } ?: expense.paymentMethodRaw,
            paymentMethodRaw = expense.paymentMethodRaw ?: expense.assetName,
            toAssetName = income.assetName,
            merchant = selectBetterMerchant(expense.merchant, income.merchant),
            channel = mergeChannels(expense.channel, income.channel, expense.source, income.source),
            amountCents = income.amountCents ?: expense.amountCents,
            paidAt = minOf(income.paidAt, expense.paidAt),
            note = selectBetterNote(expense.note, income.note),
            categoryName = null,
            categorySource = null,
            categoryRuleId = null,
            bookName = existing.bookName?.takeIf { it.isNotBlank() }
                ?: incoming.bookName?.takeIf { it.isNotBlank() },
            excludeFromStats = income.excludeFromStats || expense.excludeFromStats,
            needsRefundLink = false,
            refundSourceBillId = null,
            rawJson = selectBetterRawJson(expense.rawJson, income.rawJson),
            ruleName = expense.ruleName ?: income.ruleName,
            updatedAt = System.currentTimeMillis(),
        )
    }

    /**
     * 将两笔重复账单智能合并为一笔更完善的主账单：
     * - 资产：优先选择更具体的名称（长名称优先），若一方为空则补充另一方
     * - 商户：优先选择更具体非脏文本的商户名称
     * - 渠道：合并记录所有捕获渠道（如 "微信支付 + 招商银行短信"）
     * - 备注：合并互补备注
     */
    fun merge(existing: PaymentCapture, incoming: PaymentCapture): PaymentCapture {
        mergeRechargeIncomeExpense(existing, incoming)?.let { return it }
        val transferSide = when {
            existing.billType == LocalBillType.TYPE_TRANSFER -> existing
            incoming.billType == LocalBillType.TYPE_TRANSFER -> incoming
            else -> null
        }
        val incomeSide = when {
            existing.billType == LocalBillType.TYPE_INCOME -> existing
            incoming.billType == LocalBillType.TYPE_INCOME -> incoming
            else -> null
        }
        val otherSide = if (transferSide === existing) incoming else existing

        // 转账合并必须分清「转出账户」和「转入账户」：
        // 银行到账的 assetName 是收款卡，绝不能覆盖微信零钱的转出账户。
        val betterAsset: String?
        val betterRaw: String?
        if (transferSide != null) {
            betterAsset = transferSide.assetName?.takeIf { it.isNotBlank() }
                ?: otherSide.assetName?.takeIf { it.isNotBlank() }
            betterRaw = transferSide.paymentMethodRaw?.takeIf { it.isNotBlank() }
                ?: otherSide.paymentMethodRaw?.takeIf { it.isNotBlank() }
        } else {
            val selected = selectBetterAsset(
                existing.assetName,
                incoming.assetName,
                existing.paymentMethodRaw,
                incoming.paymentMethodRaw,
            )
            betterAsset = selected.first
            betterRaw = selected.second
        }
        val betterToAsset = when {
            transferSide != null -> transferSide.toAssetName?.takeIf { it.isNotBlank() }
                ?: incomeSide?.assetName?.takeIf { it.isNotBlank() }
                ?: otherSide.toAssetName?.takeIf { it.isNotBlank() }
            else -> existing.toAssetName?.takeIf { it.isNotBlank() }
                ?: incoming.toAssetName?.takeIf { it.isNotBlank() }
        }
        val betterMerchant = selectBetterMerchant(existing.merchant, incoming.merchant)
        val mergedChannel = mergeChannels(
            existing.channel,
            incoming.channel,
            existing.source,
            incoming.source,
        )
        val betterNote = selectBetterNote(existing.note, incoming.note)
        val betterCategory = existing.categoryName?.takeIf { it.isNotBlank() }
            ?: incoming.categoryName?.takeIf { it.isNotBlank() }
        val betterCategorySource = existing.categorySource ?: incoming.categorySource
        val betterBook = existing.bookName?.takeIf { it.isNotBlank() }
            ?: incoming.bookName?.takeIf { it.isNotBlank() }
        val excludeStats = existing.excludeFromStats || incoming.excludeFromStats
        val anyRefund = isRefundLike(existing) || isRefundLike(incoming)
        val mergedRefundSourceBillId = existing.refundSourceBillId ?: incoming.refundSourceBillId
        val betterBillType = when {
            anyRefund -> LocalBillType.TYPE_INCOME
            existing.billType == LocalBillType.TYPE_TRANSFER ||
                incoming.billType == LocalBillType.TYPE_TRANSFER -> LocalBillType.TYPE_TRANSFER
            else -> existing.billType ?: incoming.billType
        }
        val betterSubType = when {
            anyRefund -> LocalBillType.SUBTYPE_REFUND
            existing.subType == LocalBillType.SUBTYPE_REPAYMENT ||
                incoming.subType == LocalBillType.SUBTYPE_REPAYMENT -> LocalBillType.SUBTYPE_REPAYMENT
            else -> existing.subType ?: incoming.subType ?: LocalBillType.SUBTYPE_NORMAL
        }
        val betterNeedsRefundLink = if (anyRefund) {
            (mergedRefundSourceBillId ?: 0L) <= 0L
        } else {
            existing.needsRefundLink || incoming.needsRefundLink
        }
        val betterRawJson = selectBetterRawJson(existing.rawJson, incoming.rawJson)
        // 转账单不应残留支出侧的消费分类。
        val isTransferMerge = betterBillType == LocalBillType.TYPE_TRANSFER
        val betterRuleId = existing.categoryRuleId ?: incoming.categoryRuleId

        return existing.copy(
            billType = betterBillType,
            subType = betterSubType,
            needsRefundLink = betterNeedsRefundLink,
            refundSourceBillId = mergedRefundSourceBillId,
            assetName = betterAsset,
            paymentMethodRaw = betterRaw,
            toAssetName = betterToAsset,
            merchant = betterMerchant,
            channel = mergedChannel,
            note = betterNote,
            categoryName = if (isTransferMerge) null else betterCategory,
            categorySource = if (isTransferMerge) null else betterCategorySource,
            categoryRuleId = if (isTransferMerge) null else betterRuleId,
            bookName = betterBook,
            excludeFromStats = excludeStats,
            rawJson = betterRawJson,
            ruleName = existing.ruleName ?: incoming.ruleName,
            updatedAt = System.currentTimeMillis(),
        )
    }

    private fun selectBetterRawJson(raw1: String?, raw2: String?): String? {
        if (raw1.isNullOrBlank()) return raw2
        if (raw2.isNullOrBlank()) return raw1
        val hasFee1 = raw1.contains("_parsedFeeCents") || raw1.contains("手续费") || raw1.contains("服务费")
        val hasFee2 = raw2.contains("_parsedFeeCents") || raw2.contains("手续费") || raw2.contains("服务费")
        if (!hasFee1 && hasFee2) return raw2
        if (hasFee1 && !hasFee2) return raw1
        // 手续费优先级相同的情况下，保留带 walletKind 的钱包侧原始账单（充值语义）。
        val hasWallet1 = raw1.contains("walletKind")
        val hasWallet2 = raw2.contains("walletKind")
        if (!hasWallet1 && hasWallet2) return raw2
        return raw1
    }

    private fun selectBetterAsset(
        asset1: String?,
        asset2: String?,
        raw1: String?,
        raw2: String?,
    ): Pair<String?, String?> {
        val a1 = asset1?.trim().orEmpty()
        val a2 = asset2?.trim().orEmpty()
        val r1 = raw1?.trim().orEmpty()
        val r2 = raw2?.trim().orEmpty()
        val r1Generic = r1.isEmpty() || isDirtyMerchant(r1)
        val r2Generic = r2.isEmpty() || isDirtyMerchant(r2)
        val chosenAsset = when {
            a1.isNotEmpty() && a2.isNotEmpty() -> when {
                r1Generic && !r2Generic -> a2
                !r1Generic && r2Generic -> a1
                a2.length > a1.length -> a2
                else -> a1
            }
            a1.isNotEmpty() -> a1
            a2.isNotEmpty() -> a2
            else -> null
        }

        val chosenRaw = when {
            r1.isNotEmpty() && r2.isNotEmpty() -> when {
                r1Generic && !r2Generic -> r2
                !r1Generic && r2Generic -> r1
                r2.length > r1.length -> r2
                else -> r1
            }
            r1.isNotEmpty() -> r1
            r2.isNotEmpty() -> r2
            else -> null
        }
        return Pair(chosenAsset, chosenRaw)
    }

    private val BANK_INSTITUTION_KEYWORDS = listOf(
        "银行", "信用卡", "储蓄卡", "银行卡", "信用社", "农商行"
    )

    private val BANK_ACTION_KEYWORDS = listOf(
        "动账", "消费", "入账", "支出", "交易", "转账"
    )

    /**
     * 判断账单是否为银行通知（公众号/短信/动账提醒）。
     *
     * 商户名必须包含明确的机构后缀词（银行/信用卡/储蓄卡/信用社/农商行），
     * 不再用“中信/平安/建设/招商/农业”等二字简称匹配商户，防止将“中信书店”“平安大药房”误判为银行动账。
     */
    fun isBankNotification(c: PaymentCapture): Boolean {
        val m = c.merchant?.trim().orEmpty()
        val ch = c.channel?.trim().orEmpty()
        val n = c.note?.trim().orEmpty()

        // 已经合并过多条银行通知的父账单：只有全部渠道都是银行渠道，才算银行通知。
        // 例：微信[中国建设银行-支出] + 建设银行动账提醒。
        if (ch.contains("+")) {
            val channels = extractChannels(ch, c.source)
            return channels.isNotEmpty() && channels.all { isBankChannelLabel(it) }
        }

        // 商户直接为银行机构（如 "招商银行"、"招商银行信用卡"、"中国工商银行" 等）
        if (isBankMerchant(m)) return true

        // 或渠道为纯银行渠道且非通用支付平台
        if (BANK_INSTITUTION_KEYWORDS.any { ch.contains(it) } && !ch.contains("微信支付") && !ch.contains("支付宝")) {
            return true
        }

        // 或文本明确包含动账与银行机构词
        val text = "$m $ch $n"
        return text.contains("动账") ||
            (BANK_INSTITUTION_KEYWORDS.any { text.contains(it) } && BANK_ACTION_KEYWORDS.any { text.contains(it) } && !text.contains("微信支付凭证"))
    }

    /**
     * 判断是否属于“银行通知 ↔ 支付凭证/商户消费”对。
     *
     * 场景：用户使用银行卡微信支付，微信产生一条支付凭证（source = WECHAT），
     * 银行公众号紧接着推送一条动账提醒（source = WECHAT，不同流水号或无流水号）。
     * 两者同源但属于跨机构通知，在 300s 窗口与金额一致时应合并判重，不按同渠道流水号不相等误杀。
     */
    fun isBankPaymentPair(a: PaymentCapture, b: PaymentCapture): Boolean {
        // 已经同时包含银行渠道和微信/支付宝渠道的父账单，不再继续做银行配对，
        // 避免把后续真实的同渠道消费吞进来。
        // 只合并了多条银行通知的父账单仍然可以继续和微信支付主单配对。
        if (hasMixedBankAndPaymentChannels(a) || hasMixedBankAndPaymentChannels(b)) return false

        val aBank = isBankNotification(a)
        val bBank = isBankNotification(b)
        // 必须恰好一方为银行通知类消息，另一方为非银行的普通支付/商户账单
        if (aBank == bBank) return false

        // 交易类型若均存在且明确冲突（如一收一支），不能误判为重复
        val t1 = a.billType
        val t2 = b.billType
        if (t1 != null && t2 != null && t1 != t2) return false

        return true
    }

    private fun isBankMerchant(name: String): Boolean =
        BANK_INSTITUTION_KEYWORDS.any { name.contains(it) }

    private fun isBankChannelLabel(label: String): Boolean {
        val text = label.trim()
        if (text.isEmpty()) return false
        if (text.contains("微信支付") || text.contains("支付宝")) return false
        return BANK_INSTITUTION_KEYWORDS.any { text.contains(it) } || text.contains("动账")
    }

    private fun hasMixedBankAndPaymentChannels(capture: PaymentCapture): Boolean {
        val channels = extractChannels(capture.channel, capture.source)
        val bankCount = channels.count { isBankChannelLabel(it) }
        return bankCount > 0 && bankCount < channels.size
    }

    /**
     * 同一笔退款的不同消息。
     *
     * 真机例子：
     * - 微信转账退款状态：merchant=吴希城6.4；
     * - 退款到账通知：merchant=微信退款，description 里有“退款原因吴希城6.4退还了你的转账”；
     * - 两条金额相同、到账时间相同、对方相同。
     *
     * 退款不是普通支付，不能因为流水号/消息 ID 不同就判成两笔。
     */
    private fun isSameRefundEvent(a: PaymentCapture, b: PaymentCapture): Boolean {
        if (!isRefundLike(a) || !isRefundLike(b)) return false
        if (minTimeDiff(a, b) > REFUND_EVENT_WINDOW_MS) return false
        val nameA = refundCounterparty(a)
        val nameB = refundCounterparty(b)
        if (nameA.isNotEmpty() && nameB.isNotEmpty()) {
            return nameA == nameB || nameA.contains(nameB) || nameB.contains(nameA)
        }
        return true
    }

    private fun isRefundLike(capture: PaymentCapture): Boolean =
        capture.subType == LocalBillType.SUBTYPE_REFUND || capture.needsRefundLink

    private fun minTimeDiff(a: PaymentCapture, b: PaymentCapture): Long = minOf(
        abs(a.paidAt - b.paidAt),
        abs(a.paidAt - b.updatedAt),
        abs(b.paidAt - a.updatedAt),
        abs(a.capturedAt - b.capturedAt),
    )

    private fun refundCounterparty(capture: PaymentCapture): String {
        val merchant = capture.merchant?.trim().orEmpty()
        val looksGeneric = merchant.isEmpty() ||
            merchant == "微信退款" ||
            merchant == "退款" ||
            merchant.contains("退款")
        if (!looksGeneric) return normalizeCounterparty(merchant)

        val description = runCatching {
            JSONObject(capture.rawJson.orEmpty())
                .optJSONObject("mMap")
                ?.optString("description")
                .orEmpty()
        }.getOrDefault("")
        val matched = Regex("""退款原因(.+?)退还了你的转账""")
            .find(description)
            ?.groupValues
            ?.getOrNull(1)
            .orEmpty()
        return normalizeCounterparty(matched)
    }

    private fun normalizeCounterparty(value: String): String = value
        .trim()
        .replace(Regex("""[\s·•,，。:：()（）]"""), "")
        .lowercase()

    /**
     * 通知类消息的内容去重：同来源、3 秒内、去掉易变字段后的内容完全一致。
     *
     * 典型：37.77 亲属卡通知两条只差 t；退款到账通知两条只差 t。
     * 真实转账/支付报文里有 wcpayinfo/transcationid，不会被当成通知类。
     */
    private fun isSameNotificationContent(a: PaymentCapture, b: PaymentCapture): Boolean {
        if (a.source != b.source) return false
        if (minTimeDiff(a, b) > NOTIFICATION_CONTENT_WINDOW_MS) return false
        if (!isNotificationLike(a) || !isNotificationLike(b)) return false
        val keyA = CaptureContentFingerprint.of(a.source, a.rawJson) ?: return false
        val keyB = CaptureContentFingerprint.of(b.source, b.rawJson) ?: return false
        return keyA == keyB
    }

    /**
     * 中等把握的通知重复：金额已在最前面校验过，这里要求来源相同、通知类、
     * 时间很近（或与刚合并进父单的通知间隔 <= 3 秒），并且商户或渠道至少有一项明确一致。
     *
     * 允许自动合并；用户可以在历史记录里恢复为待记。
     */
    private fun isLikelyNotificationDuplicate(a: PaymentCapture, b: PaymentCapture): Boolean {
        if (a.source != b.source) return false
        val diff = minTimeDiff(a, b)
        if (diff > NOTIFICATION_LIKELY_WINDOW_MS) return false
        val aNotif = isNotificationLike(a)
        val bNotif = isNotificationLike(b)
        val mergedParentWithNotif = (aNotif && b.channel?.contains("+") == true) ||
            (bNotif && a.channel?.contains("+") == true)
        if (!(aNotif && bNotif) && !(mergedParentWithNotif && diff <= NOTIFICATION_CONTENT_WINDOW_MS)) {
            return false
        }

        val merchantA = normalizeText(a.merchant)
        val merchantB = normalizeText(b.merchant)
        val channelA = normalizeText(a.channel)
        val channelB = normalizeText(b.channel)
        val sameMerchant = merchantA.isNotEmpty() && merchantA == merchantB
        val sameChannel = channelA.isNotEmpty() && (channelA == channelB || hasChannelOverlap(a, b))
        if (!sameMerchant && !sameChannel) return false

        val methodA = normalizeText(a.paymentMethodRaw)
        val methodB = normalizeText(b.paymentMethodRaw)
        if (methodA.isNotEmpty() && methodB.isNotEmpty() && methodA != methodB) return false

        return true
    }

    private fun isNotificationLike(capture: PaymentCapture): Boolean {
        val raw = capture.rawJson.orEmpty()
        if (raw.contains("\"wcpayinfo\"") || raw.contains("transcationid") || raw.contains("transferid")) {
            return false
        }
        return raw.contains("\"mMap\"") ||
            raw.contains("\"title\"") ||
            raw.contains("\"text\"") ||
            raw.contains("\"description\"")
    }

    private fun normalizeText(value: String?): String = value.orEmpty()
        .trim()
        .replace(Regex("\\s+"), " ")
        .lowercase()

    private const val NOTIFICATION_CONTENT_WINDOW_MS = 3_000L
    private const val NOTIFICATION_LIKELY_WINDOW_MS = 5_000L
    private const val REFUND_EVENT_WINDOW_MS = DEFAULT_WINDOW_MILLIS

    /** 微信转账收款主消息与到账回调的定向合并窗口。 */
    private const val WECHAT_TRANSFER_RECEIPT_WINDOW_MS = 60_000L

    private fun selectBetterMerchant(m1: String?, m2: String?): String? {
        val t1 = m1?.trim().orEmpty()
        val t2 = m2?.trim().orEmpty()
        return when {
            t1.isEmpty() -> t2.takeIf { it.isNotEmpty() }
            t2.isEmpty() -> t1.takeIf { it.isNotEmpty() }
            isDirtyMerchant(t1) && !isDirtyMerchant(t2) -> t2
            !isDirtyMerchant(t1) && isDirtyMerchant(t2) -> t1
            // 真实商户名优先于银行公众号名（如 "瑞幸咖啡" 优于 "招商银行" / "招商银行信用卡"）
            !isBankMerchant(t1) && isBankMerchant(t2) -> t1
            isBankMerchant(t1) && !isBankMerchant(t2) -> t2
            t2.length > t1.length -> t2
            else -> t1
        }
    }

    private fun isDirtyMerchant(name: String): Boolean =
        name.startsWith("待") ||
            name.startsWith("wxid_") ||
            name == "财付通" ||
            name == "支付宝" ||
            name == "支付宝 - 交易" ||
            name == "微信支付凭证" ||
            name == "微信支付" ||
            name == "微信退款" ||
            name == "支付宝退款" ||
            name == "退款" ||
            name in GENERIC_MERCHANTS

    private val MERCHANT_NOISE = Regex("""[\s\-_·•,，.。:：;；/\\|()（）\[\]【】"'“”‘’]""")

    private val GENERIC_MERCHANTS = setOf(
        "商户", "商家", "收款方", "付款方", "消费", "交易", "转账",
        "二维码收款", "扫二维码付款", "付款给个人", "个人收款",
        "动账提醒", "动账", "消费提醒", "交易提醒", "入账提醒",
        "支出提醒", "收款提醒", "付款提醒", "银行通知", "银行短信",
    )

    /**
     * 只把“能区分店铺”的商户名拿来参与判重。
     *
     * 银行/信用卡、支付平台、脏文本（待确认、wxid_…）以及“商户”“消费”这类
     * 通用词都不算可信商户名；它们必须继续走原来的跨渠道合并逻辑。
     */
    fun trustedMerchantName(raw: String?): String {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return ""
        if (isBankMerchant(trimmed) || isDirtyMerchant(trimmed)) return ""
        val normalized = trimmed.replace(MERCHANT_NOISE, "").lowercase()
        if (normalized.length < 2) return ""
        if (normalized in GENERIC_MERCHANTS) return ""
        return normalized
    }

    /**
     * 两边都有可信商户名，且既不相等也不互相包含时，判为不同商户。
     *
     * “星巴克”与“星巴克臻选上海烘焙工坊”视为同一家；只有明显不同的两家店才返回 true。
     * 任一侧没有可信商户名时返回 false，保持原来的金额/时间/渠道判重能力。
     */
    fun merchantsConflict(a: String?, b: String?): Boolean {
        val na = trustedMerchantName(a)
        val nb = trustedMerchantName(b)
        if (na.isEmpty() || nb.isEmpty()) return false
        if (na == nb) return false
        return !na.contains(nb) && !nb.contains(na)
    }

    /**
     * 取一笔待记里“最能代表收款方”的商户名。
     *
     * 微信支付通知的 `merchant` 来自插件缓存 `cachedPayShop`，新付款到达时可能还是上一笔的旧值；
     * 原始报文里的 `display_name` 才是本次真实收款方（如“从新改变”/“小霞包”）。
     * 因此优先用 display_name，取不到再回退 merchant。
     */
    fun merchantKey(capture: PaymentCapture): String {
        val display = CaptureMerchant.rawDisplayName(capture.rawJson)
        if (!display.isNullOrBlank() && trustedMerchantName(display).isNotEmpty()) {
            return trustedMerchantName(display)
        }
        return trustedMerchantName(capture.merchant)
    }

    fun merchantsConflict(a: PaymentCapture, b: PaymentCapture): Boolean {
        // 银行动账/短信没有真实收款方，商户名经常是“动账提醒”“中国建设银行”这类占位文本，
        // 不能拿它和微信支付主单的真实商户互判不同，否则跨渠道合并会漏。
        if (isBankNotification(a) || isBankNotification(b)) return false
        val na = merchantKey(a)
        val nb = merchantKey(b)
        if (na.isEmpty() || nb.isEmpty()) return false
        if (na == nb) return false
        return !na.contains(nb) && !nb.contains(na)
    }

    private fun selectBetterNote(n1: String?, n2: String?): String? {
        val t1 = n1?.trim().orEmpty()
        val t2 = n2?.trim().orEmpty()
        return when {
            t1.isEmpty() -> t2.takeIf { it.isNotEmpty() }
            t2.isEmpty() -> t1.takeIf { it.isNotEmpty() }
            t1 == t2 -> t1
            t1.contains(t2) -> t1
            t2.contains(t1) -> t2
            else -> "$t1 $t2"
        }
    }

    fun mergeChannels(chan1: String?, chan2: String?, source1: String?, source2: String?): String {
        val list = mutableListOf<String>()
        fun addLabel(ch: String?, src: String?) {
            val raw = ch?.trim().orEmpty()
            if (raw.isNotEmpty()) {
                raw.split("+").map { it.trim() }.filter { it.isNotEmpty() }.forEach {
                    if (!list.contains(it)) list.add(it)
                }
            } else {
                val fallback = when (src) {
                    "WECHAT" -> "微信支付"
                    "ALIPAY" -> "支付宝"
                    "SMS" -> "银行短信"
                    else -> src?.trim().orEmpty()
                }
                if (fallback.isNotEmpty() && !list.contains(fallback)) {
                    list.add(fallback)
                }
            }
        }
        addLabel(chan1, source1)
        addLabel(chan2, source2)
        return list.joinToString(" + ")
    }
}
