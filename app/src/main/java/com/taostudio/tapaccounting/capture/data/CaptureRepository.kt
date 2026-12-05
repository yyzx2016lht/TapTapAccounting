package com.taostudio.tapaccounting.capture.data

import android.content.Context
import com.taostudio.tapaccounting.capture.CaptureInboxEvents
import com.taostudio.tapaccounting.capture.contract.CapturePayload
import com.taostudio.tapaccounting.capture.contract.CaptureStatus
import com.taostudio.tapaccounting.capture.contract.LocalBillType
import com.taostudio.tapaccounting.capture.dedup.DuplicateDetector
import com.taostudio.tapaccounting.capture.parse.CaptureRuleMatcher
import com.taostudio.tapaccounting.data.local.entity.AccountingRule
import java.util.UUID
import kotlin.math.abs

/**
 * 一次插入的结果；inserted=false 表示命中幂等去重（id 或 source+sourceTxnId）或合并进已有记录。
 * [mergedIntoRecorded] 为 true 时表示新记录被已记账的父单吸收，可据此给用户一次轻提示。
 */
data class InsertOutcome(
    val capture: PaymentCapture,
    val inserted: Boolean,
    val mergedIntoRecorded: Boolean = false,
)

data class SplitTransferOutcome(
    val transferId: String,
    val wasManualMerge: Boolean,
    val restoredChildren: List<PaymentCapture>,
    val updatedParent: PaymentCapture?,
)

class CaptureRepository(private val dao: PaymentCaptureDao) {

    private companion object {
        /** 自动判重窗口上限：防止用户配置异常导致全表扫描。 */
        const val MAX_DEDUP_WINDOW_MILLIS: Long = 3_600_000L

        val HISTORY_STATUSES = listOf(
            CaptureStatus.RECORDED,
            CaptureStatus.IGNORED,
            CaptureStatus.DUPLICATE,
        )
    }

    suspend fun insert(
        payload: CapturePayload,
        transferIncomeDedupEnabled: Boolean = true,
        transferIncomeDedupWindowMillis: Long = DuplicateDetector.DEFAULT_WINDOW_MILLIS,
        ruleName: String? = null,
        rechargeAssetNames: Set<String> = emptySet(),
    ): InsertOutcome {
        val now = System.currentTimeMillis()

        // 订单号优先去重；没有订单号时不做“金额+时间”自动合并（见需求 10.1）。
        payload.sourceTxnId?.takeIf { it.isNotBlank() }?.let { txn ->
            dao.findBySourceTxn(payload.source, txn)?.let { existing ->
                // 同一笔转账会从 WCDB message 与 AppMessage 各来一次：
                // 先到的可能没有 isSend、无法分类，或者商户名是脏的“待xxx确认收款”；后到的补全更新。
                val incomingMerchant = payload.merchant?.takeIf { it.isNotBlank() }
                val shouldUpgradeMerchant = incomingMerchant != null && (
                    existing.merchant.isNullOrBlank() ||
                        existing.merchant.startsWith("待") ||
                        existing.merchant.startsWith("wxid_")
                    )
                if ((existing.billType == null && payload.billType != null) ||
                    shouldUpgradeMerchant ||
                    (existing.paymentMethodRaw == null && payload.paymentMethodRaw != null)
                ) {
                    val merged = existing.copy(
                        amountCents = payload.amountCents ?: existing.amountCents,
                        merchant = if (shouldUpgradeMerchant) incomingMerchant else (existing.merchant ?: incomingMerchant),
                        categoryName = payload.categoryName ?: existing.categoryName,
                        paymentMethodRaw = payload.paymentMethodRaw ?: existing.paymentMethodRaw,
                        assetName = payload.assetName ?: existing.assetName,
                        toAssetName = payload.toAssetName ?: existing.toAssetName,
                        billType = payload.billType ?: existing.billType,
                        subType = payload.subType ?: existing.subType,
                        needsRefundLink = existing.needsRefundLink || payload.needsRefundLink,
                        rawJson = payload.rawJson ?: existing.rawJson,
                        ruleVersion = payload.ruleVersion ?: existing.ruleVersion,
                        updatedAt = now,
                    )
                    dao.update(merged)
                    return InsertOutcome(merged, inserted = false)
                }
                return InsertOutcome(existing, inserted = false)
            }
        }

        val entity = payload.toEntity(now, ruleName)

        // 自动去重与跨渠道合并检测（5分钟时间窗口，金额完全一致）
        val amount = entity.amountCents
        if (amount != null && amount > 0L) {
            val window = DuplicateDetector.DEFAULT_WINDOW_MILLIS
            val startTime = entity.paidAt - window
            val endTime = entity.paidAt + window
            // 对齐自动记账：已记账的账单也能当父单，接住晚到的银行/平台推送。
            // 已记账父单只标子记录 DUPLICATE，不 merge（账单已经写进账本，回写会改乱历史）。
            val duplicateParentStatuses = listOf(
                CaptureStatus.PENDING,
                CaptureStatus.AI_DRAFT,
                CaptureStatus.POSSIBLE_DUPLICATE,
                CaptureStatus.RECORDED,
            )
            val candidates = dao.findPotentialDuplicates(amount, startTime, endTime, duplicateParentStatuses)
            val duplicateParent = DuplicateDetector.findDuplicate(entity, candidates, rechargeAssetNames)
            if (duplicateParent != null) {
                // 1. 保存当前 capture 为 DUPLICATE 子记录，指向父单 groupId
                val child = entity.copy(
                    status = CaptureStatus.DUPLICATE,
                    groupId = duplicateParent.id,
                    updatedAt = now,
                )
                dao.insert(child)

                if (duplicateParent.status == CaptureStatus.RECORDED) {
                    // 父单已入账：不合并字段、不新建账单，只留子记录供“解除合并”。
                    return InsertOutcome(child, inserted = false, mergedIntoRecorded = true)
                }

                // 2. 将互补信息合并到待记父单
                val mergedParent = DuplicateDetector.merge(duplicateParent, entity)
                dao.update(mergedParent)

                return InsertOutcome(mergedParent, inserted = false)
            }

            // 转账 → 到账收款：微信/支付宝先记一笔转账，收款银行随后推送“入账/收款”。
            // 两边来源和 billType 都不同，普通去重会放过；这里按用户配置的窗口归入「重复」。
            if (transferIncomeDedupEnabled) {
                val transferWindow = transferIncomeDedupWindowMillis.coerceIn(0L, MAX_DEDUP_WINDOW_MILLIS)
                // 转账↔到账判重只插 DUPLICATE 子记录、不 merge 父单，所以 RECORDED 也能当父账单，
                // 但 IGNORED（已不计）不能被关联。
                val transferCandidateStatuses = listOf(
                    CaptureStatus.PENDING,
                    CaptureStatus.AI_DRAFT,
                    CaptureStatus.POSSIBLE_DUPLICATE,
                    CaptureStatus.RECORDED,
                )
                val transferCandidates = dao.findPotentialDuplicates(
                    amount,
                    entity.paidAt - transferWindow,
                    entity.paidAt + transferWindow,
                    transferCandidateStatuses,
                )
                val transferParent = transferCandidates.firstOrNull { candidate ->
                    candidate.groupId == null &&
                        candidate.status != CaptureStatus.DUPLICATE &&
                        DuplicateDetector.isTransferIncomeDuplicate(entity, candidate, transferWindow)
                }
                if (transferParent != null) {
                    val child = entity.copy(
                        status = CaptureStatus.DUPLICATE,
                        groupId = transferParent.id,
                        updatedAt = now,
                    )
                    dao.insert(child)
                    return InsertOutcome(child, inserted = false)
                }
            }
        }

        val rowId = dao.insert(entity)
        if (rowId == -1L) {
            val existing = dao.findById(entity.id) ?: entity
            return InsertOutcome(existing, inserted = false)
        }

        // 反向顺序：银行到账通知先到、微信/支付宝转账记录后到。
        if (transferIncomeDedupEnabled && entity.billType == LocalBillType.TYPE_TRANSFER) {
            val mergedTransfer = markEarlierIncomeAsDuplicate(entity, now, transferIncomeDedupWindowMillis)
            return InsertOutcome(mergedTransfer, inserted = true)
        }
        return InsertOutcome(entity, inserted = true)
    }

    /**
     * 反向顺序的转账判重：只处理还没入账的待记。
     * RECORDED 的收入已经写成账单，再标重复会造成“账单还在、待记没了”的漏账。
     * 返回补全转入账户后的转账主记录。
     */
    private suspend fun markEarlierIncomeAsDuplicate(
        transfer: PaymentCapture,
        now: Long,
        transferIncomeDedupWindowMillis: Long,
    ): PaymentCapture {
        val amount = transfer.amountCents ?: return transfer
        if (amount <= 0L) return transfer
        val window = transferIncomeDedupWindowMillis.coerceIn(0L, MAX_DEDUP_WINDOW_MILLIS)
        val candidates = dao.findPotentialDuplicates(
            amount,
            transfer.paidAt - window,
            transfer.paidAt + window,
            CaptureStatus.PENDING_COUNT_STATUSES.toList(),
        )
        val income = candidates.firstOrNull { candidate ->
            candidate.groupId == null &&
                candidate.status != CaptureStatus.DUPLICATE &&
                DuplicateDetector.isTransferIncomeDuplicate(candidate, transfer, window)
        } ?: return transfer

        // 收入先到时，转入账户只能从收入侧补；转出账户仍保留转账侧（如微信零钱）。
        val targetAsset = transfer.toAssetName?.takeIf { it.isNotBlank() }
            ?: income.assetName?.takeIf { it.isNotBlank() }
        val mergedTransfer = if (targetAsset != null && targetAsset != transfer.toAssetName) {
            transfer.copy(toAssetName = targetAsset, updatedAt = now).also { dao.update(it) }
        } else {
            transfer
        }
        dao.update(
            income.copy(
                status = CaptureStatus.DUPLICATE,
                groupId = transfer.id,
                updatedAt = now,
            )
        )
        return mergedTransfer
    }

    suspend fun findById(id: String): PaymentCapture? = dao.findById(id)

    suspend fun list(limit: Int = 200): List<PaymentCapture> =
        dao.listRecent(limit).map { normalizeHistoricalRow(it) }

    suspend fun listPending(limit: Int = 100, onlyExpense: Boolean = false): List<PaymentCapture> {
        val rows = dao.listByStatuses(CaptureStatus.PENDING_COUNT_STATUSES.toList(), limit)
            .map { normalizeHistoricalRow(it) }
        return if (onlyExpense) {
            rows.filter {
                it.billType == null ||
                    it.billType == LocalBillType.TYPE_EXPENSE ||
                    it.subType == LocalBillType.SUBTYPE_REFUND ||
                    it.needsRefundLink
            }
        } else {
            rows
        }
    }

    private suspend fun normalizeHistoricalRow(row: PaymentCapture): PaymentCapture {
        val cleanedMerchant = row.merchant?.let { raw ->
            Regex("""^待(.+?)确认收款$""").matchEntire(raw.trim())?.groupValues?.getOrNull(1)?.trim()
                ?: raw
        }
        val isRefund = row.subType == LocalBillType.SUBTYPE_REFUND || row.needsRefundLink
        val cleanedCategory = if (isRefund && row.categoryName == "收红包") "退款" else row.categoryName
        if (cleanedMerchant != row.merchant || cleanedCategory != row.categoryName) {
            val fixed = row.copy(merchant = cleanedMerchant, categoryName = cleanedCategory)
            runCatching { dao.update(fixed) }
            return fixed
        }
        return row
    }

    /** “已不计”列表，支持在待记页底部恢复为待记。 */
    suspend fun listIgnored(limit: Int = 50): List<PaymentCapture> =
        dao.listByStatuses(listOf(CaptureStatus.IGNORED), limit).map { normalizeHistoricalRow(it) }

    /**
     * 历史记录：已记 / 已不计 / 重复。
     *
     * 待记、疑似重复、失败仍留在收件箱，不进入历史；历史只负责“已经处理完”的条目。
     */
    suspend fun listHistory(limit: Int = 200, offset: Int = 0): List<PaymentCapture> =
        dao.listByStatusesPage(HISTORY_STATUSES, limit, offset).map { normalizeHistoricalRow(it) }

    suspend fun countHistory(): Int = dao.countByStatus(HISTORY_STATUSES)

    /** 清理 N 天前的已完成/已不计/重复记录；返回删除条数。 */
    suspend fun deleteHistoryOlderThan(cutoff: Long): Int =
        dao.deleteByStatusesOlderThan(HISTORY_STATUSES, cutoff)

    suspend fun clearHistory(): Int = dao.deleteByStatuses(HISTORY_STATUSES)

    suspend fun countPending(onlyExpense: Boolean = false): Int {
        if (!onlyExpense) {
            return dao.countByStatus(CaptureStatus.PENDING_COUNT_STATUSES.toList())
        }
        return listPending(200, onlyExpense = true).size
    }

    suspend fun updateStatus(id: String, status: String, notify: Boolean = true): Boolean {
        val updated = dao.updateStatus(id, status, System.currentTimeMillis()) > 0
        if (updated && notify) {
            CaptureInboxEvents.notifyChanged()
        }
        return updated
    }

    suspend fun updateNote(id: String, note: String?): Boolean =
        dao.updateNote(id, note?.takeIf { it.isNotBlank() }, System.currentTimeMillis()) > 0

    suspend fun updateBillTypeAndSubType(id: String, billType: Int, subType: Int): Boolean =
        dao.updateBillTypeAndSubType(id, billType, subType, System.currentTimeMillis()) > 0

    /** 只更新“拆分记账”勾选；不影响备注/分类，也不触发 AI。 */
    suspend fun updateSplitRequested(id: String, requested: Boolean): Boolean =
        dao.updateSplitRequested(id, requested, System.currentTimeMillis()) > 0

    suspend fun updateBookName(id: String, bookName: String?): Boolean =
        dao.updateBookName(id, bookName, System.currentTimeMillis()) > 0

    suspend fun updateToAssetName(id: String, toAssetName: String?): Boolean =
        dao.updateToAssetName(
            id,
            toAssetName?.trim()?.takeIf { it.isNotEmpty() },
            System.currentTimeMillis(),
        ) > 0

    /**
     * 用户第一次给转账选转入资产时，记住「原始转入键 → 资产」的映射，
     * 并把同键的其它待记转账一起补上。下次充值直接解析，资产改名只需改映射。
     */
    suspend fun rememberToAssetMapping(
        context: Context,
        rawToAssetName: String?,
        chosenAssetName: String,
    ): Int {
        val raw = rawToAssetName?.trim().orEmpty()
        val chosen = chosenAssetName.trim()
        if (raw.isEmpty() || chosen.isEmpty() || raw == chosen) return 0

        val db = com.taostudio.tapaccounting.data.local.AppDatabase.getDatabase(context)
        val assets = runCatching { db.assetDao().getAllAssetsList() }.getOrDefault(emptyList())
        // 已经是真实资产名，不再写映射，避免把「公交卡」映射成「交通卡」。
        if (assets.any { it.name.trim() == raw }) return 0

        val existing = db.assetMappingDao().findByPattern(raw)
        // 同名的用户正则规则不能覆盖，避免把用户的匹配逻辑改坏。
        if (existing?.isRegex == true) return 0
        db.assetMappingDao().upsert(
            AssetMappingRule(
                id = existing?.id ?: 0L,
                pattern = raw,
                targetAssetName = chosen,
                isRegex = false,
                sort = existing?.sort ?: 0,
                enabled = true,
            )
        )
        return dao.resolvePendingToAssetName(raw, chosen, System.currentTimeMillis())
    }

    suspend fun updateRefundSourceBillId(id: String, billId: Long?): Boolean =
        dao.updateRefundSourceBillId(
            id = id,
            billId = billId?.takeIf { it > 0L },
            needsLink = billId == null || billId <= 0L,
            updatedAt = System.currentTimeMillis(),
        ) > 0

    /** 普通收入手动关联原账单：转为退款，保留关联，账本由调用方按可写规则解析后传入。 */
    suspend fun markAsRefund(
        id: String,
        source: com.taostudio.tapaccounting.data.local.entity.Bill,
        bookName: String,
    ): PaymentCapture? {
        val existing = dao.findById(id) ?: return null
        val updated = existing.copy(
            billType = LocalBillType.TYPE_INCOME,
            subType = LocalBillType.SUBTYPE_REFUND,
            needsRefundLink = false,
            refundSourceBillId = source.id,
            bookName = bookName.takeIf { it.isNotBlank() } ?: existing.bookName,
            updatedAt = System.currentTimeMillis(),
        )
        dao.update(updated)
        return updated
    }

    /** 用户取消关联：清掉原账单关联，保留退款态等待重新关联（不静默转回普通收入）。 */
    suspend fun unlinkRefundSource(id: String): PaymentCapture? {
        val existing = dao.findById(id) ?: return null
        val updated = existing.copy(
            refundSourceBillId = null,
            needsRefundLink = true,
            updatedAt = System.currentTimeMillis(),
        )
        dao.update(updated)
        return updated
    }

    /** 用户显式「按普通收入记」：清掉退款标记与原账单关联。 */
    suspend fun markAsNormalIncome(id: String): PaymentCapture? {        val existing = dao.findById(id) ?: return null
        val updated = existing.copy(
            billType = LocalBillType.TYPE_INCOME,
            subType = LocalBillType.SUBTYPE_NORMAL,
            needsRefundLink = false,
            refundSourceBillId = null,
            updatedAt = System.currentTimeMillis(),
        )
        dao.update(updated)
        return updated
    }

    suspend fun updateExcludeFromStats(id: String, excludeFromStats: Boolean): Boolean =
        dao.updateExcludeFromStats(id, excludeFromStats, System.currentTimeMillis()) > 0

    /** 清除分类，重置为待分类状态。 */
    suspend fun clearCategory(id: String): PaymentCapture? {
        val existing = dao.findById(id) ?: return null
        val updated = existing.copy(
            categoryName = null,
            categorySource = null,
            updatedAt = System.currentTimeMillis(),
        )
        dao.update(updated)
        return updated
    }

    /**
     * 更新备注并立即用“备注分类规则”重新推断分类（如手写“咖啡”立即命中“餐饮 - 咖啡”）。
     *
     * 只跑 NOTE / ANY 规则，不跑商户规则。用户手动选择的分类（MANUAL）不被覆盖；
     * 其余来源在未命中时清空分类，等待智能归类。
     *
     * 转账/还款/退款按 [CaptureTypeRules.canReclassifyByNote] 拦截：不满足时只更新备注，
     * 保留原 `categoryName / categorySource / categoryRuleId`，不跑规则、不清空分类。
     */
    suspend fun updateNoteAndReclassify(context: Context, id: String, note: String?): PaymentCapture? {
        val cleanNote = note?.trim()?.takeIf { it.isNotEmpty() }
        val existing = dao.findById(id) ?: return null
        val now = System.currentTimeMillis()
        if (!CaptureTypeRules.canReclassifyByNote(existing.billType, existing.subType, existing.needsRefundLink)) {
            val updated = existing.copy(note = cleanNote, updatedAt = now)
            dao.update(updated)
            return updated
        }
        val keepManual = existing.categorySource == CategorySource.MANUAL
        val ruleMatch = if (keepManual) {
            null
        } else {
            com.taostudio.tapaccounting.capture.rules.AccountingRuleEngine.matchNote(context, cleanNote)
        }
        val updated = when {
            keepManual -> existing.copy(note = cleanNote, updatedAt = now)
            ruleMatch != null -> existing.copy(
                note = cleanNote,
                categoryName = ruleMatch.categoryName,
                categorySource = CategorySource.RULE,
                categoryRuleId = ruleMatch.ruleId,
                updatedAt = now,
            )
            else -> existing.copy(
                note = cleanNote,
                categoryName = null,
                categorySource = null,
                categoryRuleId = null,
                updatedAt = now,
            )
        }
        dao.update(updated)
        return updated
    }

    /**
     * 更新待记草稿（备注/资产/分类），并支持顺手记住资产映射与分类规则。
     *
     * 分类写入优先级：
     * 1. 显式传入 [categoryName]（手动选择默认 MANUAL；AI 归类需传 [CategorySource.AI]）；
     * 2. 备注变化时只跑备注规则，命中写 RULE；
     * 3. 未命中且非 MANUAL 时清空分类，等待智能归类；
     * 4. 备注未变且未显式传分类时保持原分类与来源。
     */
    suspend fun updateDraft(
        context: Context,
        id: String,
        note: String? = null,
        assetName: String? = null,
        categoryName: String? = null,
        categorySource: String? = null,
        rememberAssetMapping: Boolean = false,
        rememberCategoryKeyword: String? = null,
    ): PaymentCapture? {
        val existing = dao.findById(id) ?: return null
        val now = System.currentTimeMillis()
        val noteProvided = note != null
        val cleanNote = if (noteProvided) note?.trim()?.takeIf { it.isNotEmpty() } else existing.note
        val cleanAsset = if (assetName != null) assetName.trim().takeIf { it.isNotEmpty() } else existing.assetName
        val noteChanged = noteProvided && cleanNote != existing.note

        val resolvedCategory: String?
        val resolvedCategorySource: String?
        val resolvedRuleId: Long?
        when {
            categorySource == CategorySource.MANUAL -> {
                val trimmed = categoryName?.trim()
                if (trimmed.isNullOrEmpty()) {
                    resolvedCategory = null
                    resolvedCategorySource = null
                    resolvedRuleId = null
                } else {
                    resolvedCategory = trimmed
                    resolvedCategorySource = CategorySource.MANUAL
                    resolvedRuleId = null
                }
            }
            categorySource == CategorySource.AI -> {
                val trimmed = categoryName?.trim()
                resolvedCategory = trimmed?.takeIf { it.isNotEmpty() }
                resolvedCategorySource = if (resolvedCategory != null) CategorySource.AI else null
                resolvedRuleId = null
            }
            categorySource == CategorySource.RULE -> {
                val trimmed = categoryName?.trim()
                resolvedCategory = trimmed?.takeIf { it.isNotEmpty() }
                resolvedCategorySource = if (resolvedCategory != null) CategorySource.RULE else null
                resolvedRuleId = existing.categoryRuleId
            }
            categoryName != null -> {
                val trimmed = categoryName.trim()
                if (trimmed.isEmpty()) {
                    resolvedCategory = null
                    resolvedCategorySource = null
                    resolvedRuleId = null
                } else {
                    resolvedCategory = trimmed
                    resolvedCategorySource = if (trimmed == existing.categoryName) existing.categorySource else CategorySource.MANUAL
                    resolvedRuleId = if (resolvedCategorySource == CategorySource.RULE) existing.categoryRuleId else null
                }
            }
            existing.categorySource == CategorySource.MANUAL -> {
                resolvedCategory = existing.categoryName
                resolvedCategorySource = CategorySource.MANUAL
                resolvedRuleId = existing.categoryRuleId
            }
            noteChanged &&
                CaptureTypeRules.canReclassifyByNote(existing.billType, existing.subType, existing.needsRefundLink) -> {
                val matched = com.taostudio.tapaccounting.capture.rules.AccountingRuleEngine.matchNote(context, cleanNote)
                resolvedCategory = matched?.categoryName
                resolvedCategorySource = if (matched != null) CategorySource.RULE else null
                resolvedRuleId = matched?.ruleId
            }
            else -> {
                resolvedCategory = existing.categoryName
                resolvedCategorySource = existing.categorySource
                resolvedRuleId = existing.categoryRuleId
            }
        }

        val updated = existing.copy(
            note = cleanNote,
            assetName = cleanAsset,
            categoryName = resolvedCategory,
            categorySource = resolvedCategorySource,
            categoryRuleId = resolvedRuleId,
            updatedAt = now,
        )
        dao.update(updated)

        val db = com.taostudio.tapaccounting.data.local.AppDatabase.getDatabase(context)
        val rawChannel = existing.paymentMethodRaw?.let { CaptureRuleMatcher.normalizePaymentChannel(it) }.orEmpty()
        if (rememberAssetMapping &&
            rawChannel.isNotEmpty() &&
            !CaptureRuleMatcher.isGenericCardChannel(rawChannel) &&
            !cleanAsset.isNullOrBlank()
        ) {
            val existingRule = db.assetMappingDao().findByPattern(rawChannel)
                ?: existing.paymentMethodRaw?.trim()?.let { db.assetMappingDao().findByPattern(it) }
            db.assetMappingDao().upsert(
                AssetMappingRule(
                    id = existingRule?.id ?: 0L,
                    pattern = rawChannel,
                    targetAssetName = cleanAsset,
                    isRegex = false,
                    sort = existingRule?.sort ?: 0,
                    enabled = true,
                )
            )
            // 顺手把其它同支付方式的待记条目也填上该资产（忽略中英文括号差异）
            listPending(200, onlyExpense = false)
                .filter {
                    it.id != id &&
                        it.paymentMethodRaw?.let { ch -> CaptureRuleMatcher.normalizePaymentChannel(ch) }
                            .equals(rawChannel, ignoreCase = true)
                }
                .forEach { other ->
                    dao.updateAssetName(other.id, cleanAsset, now)
                }
        }

        val ruleKeyword = rememberCategoryKeyword?.trim().orEmpty()
        if (ruleKeyword.isNotEmpty() && !resolvedCategory.isNullOrBlank()) {
            val existingCatRule = db.categoryRuleDao()
                .findByKeywordAndField(ruleKeyword, CategoryRule.MATCH_ANY)
            db.categoryRuleDao().upsert(
                CategoryRule(
                    id = existingCatRule?.id ?: 0L,
                    keyword = ruleKeyword,
                    matchField = CategoryRule.MATCH_ANY,
                    isRegex = false,
                    targetCategoryName = resolvedCategory,
                    sort = existingCatRule?.sort ?: 0,
                    enabled = true,
                    source = CategoryRule.SOURCE_USER,
                    learnedAt = null,
                )
            )
            // 统一规则表：插件旧 API 的“记住分类”也要写 accounting_rules，否则新引擎读不到。
            val existingAcc = db.accountingRuleDao()
                .findAllByKeyword(ruleKeyword)
                .firstOrNull { it.matchField == AccountingRule.MatchField.ANY }
            db.accountingRuleDao().upsert(
                AccountingRule(
                    id = existingAcc?.id ?: 0L,
                    keyword = ruleKeyword,
                    matchField = AccountingRule.MatchField.ANY,
                    matchMode = com.taostudio.tapaccounting.capture.parse.RuleLearningPolicy
                        .preferredMatchMode(ruleKeyword),
                    targetCategory = resolvedCategory,
                    sort = existingAcc?.sort ?: 0,
                    enabled = true,
                    source = AccountingRule.Source.USER,
                    learnedAt = null,
                    createdAt = existingAcc?.createdAt ?: now,
                    updatedAt = now,
                )
            )
            com.taostudio.tapaccounting.capture.rules.AccountingRuleEngine.invalidateCache()
        }

        return updated
    }

    /**
     * 根据指定资产映射规则，重跑所有状态为 PENDING 的待记条目中匹配该渠道的记录，自动填入新映射的资产。
     * 返回更新的记录数。
     */
    suspend fun reapplyAssetMappingForRule(rule: AssetMappingRule): Int {
        if (rule.pattern.isBlank() || rule.targetAssetName.isBlank()) return 0
        val now = System.currentTimeMillis()
        val pendingItems = listPending(200, onlyExpense = false)
            .filter { it.status == CaptureStatus.PENDING }
        var count = 0
        val normPattern = CaptureRuleMatcher.normalizePaymentChannel(rule.pattern)
        val regex = if (rule.isRegex) {
            runCatching { Regex(rule.pattern, RegexOption.IGNORE_CASE) }.getOrNull()
        } else null

        for (item in pendingItems) {
            val raw = item.paymentMethodRaw?.trim().orEmpty()
            if (raw.isEmpty()) continue
            val normRaw = CaptureRuleMatcher.normalizePaymentChannel(raw)
            val matches = if (regex != null) {
                regex.containsMatchIn(raw) || regex.containsMatchIn(normRaw)
            } else if (CaptureRuleMatcher.isGenericCardChannel(normPattern)) {
                normRaw.equals(normPattern, ignoreCase = true)
            } else {
                normRaw.contains(normPattern, ignoreCase = true)
            }
            if (matches) {
                if (item.assetName != rule.targetAssetName) {
                    dao.updateAssetName(item.id, rule.targetAssetName, now)
                    count++
                }
            }
        }
        // 转账的“转入资产”用的是原始键（如 OPPO/一加钱包），同一条映射也要补到待记转账上。
        count += dao.resolvePendingToAssetName(rule.pattern, rule.targetAssetName, now)
        return count
    }

    suspend fun deleteById(id: String): Boolean = dao.deleteById(id) > 0

    suspend fun listMergedChildren(groupId: String): List<PaymentCapture> =
        dao.listMergedChildren(groupId).map { normalizeHistoricalRow(it) }

    suspend fun unmerge(childId: String): Boolean {
        val child = dao.findById(childId) ?: return false
        val parentId = child.groupId ?: return false
        val parent = dao.findById(parentId)
        val now = System.currentTimeMillis()
        if (parent != null && PendingTransferPairer.isManualTransferMerge(parent)) {
            return dao.unmergeAllAndDeleteParentTransaction(
                parentId = parentId,
                updatedAt = now,
                extraChildId = childId,
            ) > 0
        }

        val updated = dao.unmerge(childId, CaptureStatus.PENDING, now) > 0
        if (updated && parent != null) {
            val remainingChildren = dao.listMergedChildren(parentId).filter { it.id != childId }
            val remainingChannels = mutableListOf<String>()
            fun addChan(ch: String?, src: String?) {
                val raw = ch?.trim().orEmpty()
                if (raw.isNotEmpty()) {
                    raw.split("+").map { it.trim() }.filter { it.isNotEmpty() }.forEach {
                        if (!remainingChannels.contains(it)) remainingChannels.add(it)
                    }
                } else {
                    val fallback = when (src?.trim()) {
                        "WECHAT" -> "微信支付"
                        "ALIPAY" -> "支付宝"
                        "SMS" -> "银行短信"
                        else -> src?.trim().orEmpty()
                    }
                    if (fallback.isNotEmpty() && !remainingChannels.contains(fallback)) {
                        remainingChannels.add(fallback)
                    }
                }
            }
            addChan(null, parent.source)
            for (c in remainingChildren) {
                addChan(c.channel, c.source)
            }
            val newChannel = remainingChannels.joinToString(" + ")
            dao.update(parent.copy(channel = newChannel, updatedAt = now))
        }
        return updated
    }

    /**
     * 手动将一笔待记普通支出与一笔待记普通收入合为一张转账/还款父单，
     * 两条原记录保留所有原始字段并标为 DUPLICATE（groupId 指向新转账）。
     */
    suspend fun mergeExpenseAndIncomeAsTransfer(
        firstId: String,
        secondId: String,
        creditCardNames: Collection<String> = emptyList(),
    ): PaymentCapture? {
        if (firstId == secondId) return null
        val first = dao.findById(firstId) ?: return null
        val second = dao.findById(secondId) ?: return null
        if (first.status !in CaptureStatus.PENDING_COUNT_STATUSES ||
            second.status !in CaptureStatus.PENDING_COUNT_STATUSES
        ) {
            return null
        }
        val (expense, income) = when {
            PendingTransferPairer.isPlainExpense(first) && PendingTransferPairer.isPlainIncome(second) ->
                first to second
            PendingTransferPairer.isPlainIncome(first) && PendingTransferPairer.isPlainExpense(second) ->
                second to first
            else -> return null
        }
        if (!PendingTransferPairer.canPairAsTransfer(expense, income)) return null

        val now = System.currentTimeMillis()
        val syntheticTransfer = PendingTransferPairer.buildSyntheticTransfer(
            expense = expense,
            income = income,
            creditCardNames = creditCardNames,
            now = now,
        )
        val ok = dao.mergeManualTransferTransaction(
            syntheticTransfer = syntheticTransfer,
            expenseId = expense.id,
            incomeId = income.id,
            updatedAt = now,
        )
        return if (ok) syntheticTransfer else null
    }

    /**
     * 拆开已合并的转账（支持手动合成转账与系统自动合并转账）。
     */
    suspend fun splitMergedTransfer(transferId: String): SplitTransferOutcome? {
        val parent = dao.findById(transferId) ?: return null
        if (!CaptureTypeRules.isTransferLike(parent.billType, parent.subType)) return null
        val children = dao.listMergedChildren(transferId)
        if (children.isEmpty()) return null

        val now = System.currentTimeMillis()
        if (PendingTransferPairer.isManualTransferMerge(parent)) {
            dao.unmergeAllAndDeleteParentTransaction(transferId, now)
            return SplitTransferOutcome(
                transferId = transferId,
                wasManualMerge = true,
                restoredChildren = children.map {
                    it.copy(status = CaptureStatus.PENDING, groupId = null, updatedAt = now)
                },
                updatedParent = null,
            )
        }

        val updatedParent = PendingTransferPairer.buildRestoredAutoMergedParent(parent, children, now)
        dao.splitAutoMergedTransferTransaction(
            updatedParent = updatedParent,
            childIds = children.map { it.id },
            updatedAt = now,
        )
        return SplitTransferOutcome(
            transferId = transferId,
            wasManualMerge = false,
            restoredChildren = children.map {
                it.copy(status = CaptureStatus.PENDING, groupId = null, updatedAt = now)
            },
            updatedParent = updatedParent,
        )
    }

    /** 单条转账拆成 1 笔支出（原记录保留转出账户）+ 1 笔收入（新增记录使用转入账户）。 */
    suspend fun splitSingleTransferToExpenseAndIncome(
        transferId: String,
    ): Pair<PaymentCapture, PaymentCapture>? {
        val transfer = dao.findById(transferId) ?: return null
        if (!CaptureTypeRules.isTransferLike(transfer.billType, transfer.subType)) return null

        val now = System.currentTimeMillis()
        val updatedExpense = transfer.copy(
            billType = LocalBillType.TYPE_EXPENSE,
            subType = LocalBillType.SUBTYPE_NORMAL,
            toAssetName = null,
            categoryName = null,
            categorySource = null,
            categoryRuleId = null,
            updatedAt = now,
        )
        val incomeAsset = transfer.toAssetName?.takeIf { it.isNotBlank() }
        val newIncome = PaymentCapture(
            id = UUID.randomUUID().toString(),
            source = transfer.source,
            sourceTxnId = null,
            amountCents = transfer.amountCents,
            currency = transfer.currency,
            merchant = CaptureMerchant.preferred(transfer) ?: transfer.merchant,
            categoryName = null,
            categorySource = null,
            categoryRuleId = null,
            paymentMethodRaw = incomeAsset,
            assetId = null,
            assetName = incomeAsset,
            toAssetName = null,
            paidAt = transfer.paidAt,
            capturedAt = transfer.capturedAt,
            bookName = transfer.bookName,
            note = transfer.note,
            billType = LocalBillType.TYPE_INCOME,
            subType = LocalBillType.SUBTYPE_NORMAL,
            needsRefundLink = false,
            refundSourceBillId = null,
            status = CaptureStatus.PENDING,
            splitRequested = false,
            excludeFromStats = transfer.excludeFromStats,
            needsAmount = transfer.needsAmount,
            rawJson = null,
            ruleVersion = transfer.ruleVersion,
            ruleName = null,
            sourceAppVersion = transfer.sourceAppVersion,
            groupId = null,
            channel = transfer.channel,
            createdAt = now,
            updatedAt = now,
        )
        val ok = dao.splitSingleTransferToExpenseAndIncomeTransaction(updatedExpense, newIncome)
        return if (ok) (updatedExpense to newIncome) else null
    }

    /** 单条转账直接改为普通支出（保留转出账户，清空转入账户与分类）。 */
    suspend fun convertTransferToExpense(transferId: String): PaymentCapture? {
        val transfer = dao.findById(transferId) ?: return null
        if (!CaptureTypeRules.isTransferLike(transfer.billType, transfer.subType)) return null
        val updated = transfer.copy(
            billType = LocalBillType.TYPE_EXPENSE,
            subType = LocalBillType.SUBTYPE_NORMAL,
            toAssetName = null,
            categoryName = null,
            categorySource = null,
            categoryRuleId = null,
            updatedAt = System.currentTimeMillis(),
        )
        return if (dao.update(updated) > 0) updated else null
    }

    /** 单条转账直接改为普通收入（优先使用转入账户作为资产，清空转入账户与分类）。 */
    suspend fun convertTransferToIncome(transferId: String): PaymentCapture? {
        val transfer = dao.findById(transferId) ?: return null
        if (!CaptureTypeRules.isTransferLike(transfer.billType, transfer.subType)) return null
        val resolvedAsset = transfer.toAssetName?.takeIf { it.isNotBlank() } ?: transfer.assetName
        val resolvedRaw = transfer.toAssetName?.takeIf { it.isNotBlank() } ?: transfer.paymentMethodRaw
        val updated = transfer.copy(
            billType = LocalBillType.TYPE_INCOME,
            subType = LocalBillType.SUBTYPE_NORMAL,
            assetName = resolvedAsset,
            paymentMethodRaw = resolvedRaw,
            toAssetName = null,
            categoryName = null,
            categorySource = null,
            categoryRuleId = null,
            updatedAt = System.currentTimeMillis(),
        )
        return if (dao.update(updated) > 0) updated else null
    }

    suspend fun deduplicatePendingItems(): Int {
        val pendingList = dao.listByStatuses(CaptureStatus.PENDING_COUNT_STATUSES.toList(), limit = 500)
        if (pendingList.size < 2) return 0

        val byAmount = pendingList.groupBy { it.amountCents }.filter { (amount, list) ->
            amount != null && amount > 0L && list.size > 1
        }

        var mergedCount = 0
        val now = System.currentTimeMillis()

        for ((_, items) in byAmount) {
            val sorted = items.sortedWith(compareBy({ it.paidAt }, { it.createdAt })).toMutableList()
            val processedIds = mutableSetOf<String>()

            for (i in 0 until sorted.size) {
                val parent = sorted[i]
                if (parent.id in processedIds) continue

                for (j in i + 1 until sorted.size) {
                    val candidate = sorted[j]
                    if (candidate.id in processedIds) continue

                    if (abs(candidate.paidAt - parent.paidAt) <= DuplicateDetector.DEFAULT_WINDOW_MILLIS) {
                        if (DuplicateDetector.isDuplicate(candidate, parent)) {
                            val merged = DuplicateDetector.merge(parent, candidate)
                            dao.update(merged)
                            val child = candidate.copy(
                                status = CaptureStatus.DUPLICATE,
                                groupId = parent.id,
                                updatedAt = now,
                            )
                            dao.update(child)

                            processedIds.add(candidate.id)
                            sorted[i] = merged
                            mergedCount++
                        }
                    }
                }
            }
        }
        return mergedCount
    }

    private fun CapturePayload.toEntity(now: Long, ruleName: String?): PaymentCapture = PaymentCapture(
        id = captureId,
        source = source,
        sourceTxnId = sourceTxnId?.takeIf { it.isNotBlank() },
        amountCents = amountCents,
        currency = currency.ifBlank { "CNY" },
        merchant = merchant?.takeIf { it.isNotBlank() },
        categoryName = categoryName?.takeIf { it.isNotBlank() },
        paymentMethodRaw = paymentMethodRaw?.takeIf { it.isNotBlank() },
        assetName = assetName?.takeIf { it.isNotBlank() },
        toAssetName = toAssetName?.takeIf { it.isNotBlank() },
        billType = billType,
        subType = subType,
        needsRefundLink = needsRefundLink,
        paidAt = if (paidAt > 0L) paidAt else now,
        capturedAt = if (capturedAt > 0L) capturedAt else now,
        bookName = bookName?.takeIf { it.isNotBlank() },
        note = note?.takeIf { it.isNotBlank() },
        // hook 投递的一律先落 PENDING；状态只能由插件自己推进。
        status = status.ifBlank { CaptureStatus.PENDING },
        needsAmount = needsAmount || amountCents == null,
        rawJson = rawJson,
        ruleVersion = ruleVersion,
        ruleName = ruleName,
        sourceAppVersion = sourceAppVersion,
        excludeFromStats = excludeFromStats,
        groupId = groupId?.takeIf { it.isNotBlank() },
        channel = channel?.takeIf { it.isNotBlank() } ?: (if (source == "WECHAT") "微信支付" else if (source == "ALIPAY") "支付宝" else source),
        createdAt = now,
        updatedAt = now,
    )
}
