package com.taostudio.tapaccounting.data.repository

import android.util.Log
import androidx.room.withTransaction
import org.json.JSONArray
import org.json.JSONObject
import com.taostudio.tapaccounting.BookAccountManager
import com.taostudio.tapaccounting.ChatBillMessageParser
import com.taostudio.tapaccounting.data.backup.SharedRestoreData
import com.taostudio.tapaccounting.data.backup.SharedRestoreMode
import com.taostudio.tapaccounting.data.backup.buildSharedRestoreData
import com.taostudio.tapaccounting.data.backup.materializePendingOperation
import com.taostudio.tapaccounting.data.backup.requireSharedRestoreGuard
import com.taostudio.tapaccounting.data.backup.sanitizeBillForRestore
import com.taostudio.tapaccounting.data.backup.sanitizeBudgetForRestore
import com.taostudio.tapaccounting.data.backup.shouldSkipBillOnActiveSharedRestore
import com.taostudio.tapaccounting.data.backup.shouldSkipBudgetOnActiveSharedRestore
import com.taostudio.tapaccounting.data.backup.shouldSkipDeletedBillOnActiveSharedRestore
import com.taostudio.tapaccounting.data.backup.validateSharedReconnect
import com.taostudio.tapaccounting.data.local.AppDatabase
import com.taostudio.tapaccounting.data.local.entity.AccountingRule
import com.taostudio.tapaccounting.data.local.entity.AiRule
import com.taostudio.tapaccounting.data.local.entity.Asset
import com.taostudio.tapaccounting.data.local.entity.Bill
import com.taostudio.tapaccounting.data.local.entity.Book
import com.taostudio.tapaccounting.data.local.entity.Category
import com.taostudio.tapaccounting.data.local.entity.ChatMessage
import com.taostudio.tapaccounting.data.local.entity.Budget
import com.taostudio.tapaccounting.data.local.entity.DeletedBill
import com.taostudio.tapaccounting.data.local.entity.InvestmentLot
import com.taostudio.tapaccounting.data.local.entity.RecurringPattern
import com.taostudio.tapaccounting.data.local.entity.SharedLedger
import com.taostudio.tapaccounting.data.local.entity.SharedMember
import com.taostudio.tapaccounting.data.local.entity.SyncedRemoteFile
import com.taostudio.tapaccounting.data.sync.protocol.Operation
import com.taostudio.tapaccounting.logic.CategoryNameNormalizer
import com.taostudio.tapaccounting.logic.CategoryPathResolver
import com.taostudio.tapaccounting.logic.UncategorizedBillRelinker

internal data class RestoredBudgetCategory(
    val categoryId: Long?,
    val categoryName: String?
)

internal fun normalizeBudgetBookName(bookName: String): String {
    return when {
        bookName.isBlank() || bookName == BookAccountManager.ALL_BOOK -> ""
        else -> BookAccountManager.normalizeBookName(bookName)
    }
}

internal fun normalizeInvestmentLotForRestore(lot: InvestmentLot): InvestmentLot {
    return lot.copy(
        settlementCycle = lot.settlementCycle.takeIf {
            it in InvestmentLot.CYCLE_DAILY..InvestmentLot.CYCLE_YEARLY
        } ?: InvestmentLot.CYCLE_DAILY,
        settlementInterval = lot.settlementInterval.coerceAtLeast(1),
        interestCarry = lot.interestCarry.takeIf { it.isFinite() } ?: 0.0,
        status = lot.status.takeIf {
            it in InvestmentLot.STATUS_ACTIVE..InvestmentLot.STATUS_CLOSED
        } ?: InvestmentLot.STATUS_ACTIVE
    )
}

internal fun resolveBudgetCategoryForRestore(
    budget: Budget,
    categoryIdMap: Map<Long, Long>,
    currentCategories: List<Category>
): RestoredBudgetCategory? {
    val oldCategoryId = budget.categoryId
        ?: return RestoredBudgetCategory(categoryId = null, categoryName = null)
    val expenseCategories = currentCategories.filter { it.type == 0 }
    val byId = expenseCategories.associateBy { it.id }
    val displayNames = CategoryRepository.displayNamesById(expenseCategories)

    categoryIdMap[oldCategoryId]?.let { mappedId ->
        val mapped = byId[mappedId] ?: return@let
        return RestoredBudgetCategory(mapped.id, displayNames[mapped.id] ?: mapped.name)
    }

    val backupName = budget.categoryName?.trim().orEmpty()
    if (backupName.isEmpty()) return null

    byId[oldCategoryId]?.let { sameId ->
        val currentName = displayNames[sameId.id] ?: sameId.name
        if (backupName == currentName || backupName == sameId.name) {
            return RestoredBudgetCategory(sameId.id, currentName)
        }
    }

    val nameMatches = expenseCategories.filter { category ->
        val currentName = displayNames[category.id] ?: category.name
        backupName == currentName || backupName == category.name
    }
    if (nameMatches.size != 1) return null
    val matched = nameMatches.single()
    return RestoredBudgetCategory(matched.id, displayNames[matched.id] ?: matched.name)
}

/**
 * 从 Room 读出业务数据供 `.bak` 导出，或把 `.bak` 写回数据库。
 *
 * 恢复时会重建 ID 映射（分类/资产/账单外键），与 [AppDatabase] Migration 无关。
 * 新增 [com.taostudio.tapaccounting.data.local.entity] 后请同步 [getFullData] 与 [restoreFullData]。
 */
class BackupRepository(private val db: AppDatabase) {
    companion object {
        /**
         * Merge-restore dedup key: time + amount + type + account + bookName.
         * Without bookName two books can collide and remap IDs across ledgers.
         */
        fun isSameBillForMerge(existing: Bill, incoming: Bill): Boolean =
            existing.time == incoming.time &&
                existing.amount == incoming.amount &&
                existing.type == incoming.type &&
                existing.accountName == incoming.accountName &&
                existing.bookName == incoming.bookName

        /**
         * Guard against a corrupt parentId cycle while ordering categories for restore. The UI only
         * ever builds two levels, so anything deeper is already invalid data.
         */
        private const val MAX_CATEGORY_DEPTH = 8

        internal fun orderCategoriesForRebuild(incoming: List<Category>): List<Category> {
            val incomingById = incoming.associateBy(Category::id)
            fun depthOf(category: Category): Int {
                var depth = 0
                var parentId = category.parentId
                while (parentId != null && depth < MAX_CATEGORY_DEPTH) {
                    parentId = incomingById[parentId]?.parentId
                    depth++
                }
                return depth
            }
            return incoming.sortedBy(::depthOf)
        }

        internal fun relinkBudgetAfterCategoryRebuild(
            budget: Budget,
            newCategories: List<Category>
        ): Budget? {
            if (budget.categoryKey == Budget.TOTAL_CATEGORY_KEY || budget.categoryName.isNullOrBlank()) {
                return null
            }
            val cat = CategoryPathResolver.resolve(newCategories, Bill.TYPE_EXPENSE, budget.categoryName)
                ?: return null
            if (cat.id == budget.categoryId && cat.id == budget.categoryKey) return null
            return budget.copy(categoryId = cat.id, categoryKey = cat.id)
        }

        internal fun relinkPatternAfterCategoryRebuild(
            pattern: RecurringPattern,
            newCategories: List<Category>
        ): RecurringPattern? {
            if (pattern.categoryName.isNullOrBlank()) return null
            val cat = CategoryPathResolver.resolve(newCategories, pattern.billType, pattern.categoryName)
                ?: return null
            if (cat.id == pattern.categoryId) return null
            return pattern.copy(categoryId = cat.id)
        }

        /** Path separator used by archives written before [CategoryNameNormalizer] unified on " - ". */
        private const val LEGACY_CHILD_SEPARATOR = ">"

        /**
         * 将恢复数据（可能为 AccountingRule 列表、旧版 AiRule 列表、JSON 字符串或 Map 列表）
         * 统一转换为 [AccountingRule] 列表。
         * 旧版格式默认填充：source = USER, matchField = REMARK, matchMode = ALL_TOKENS。
         */
        fun convertRulesToAccountingRules(rawRules: Any?): List<AccountingRule> {
            if (rawRules == null) return emptyList()
            if (rawRules is String) {
                if (rawRules.isBlank()) return emptyList()
                return try {
                    val array = JSONArray(rawRules)
                    buildList {
                        for (i in 0 until array.length()) {
                            val obj = array.optJSONObject(i) ?: continue
                            add(parseJsonToAccountingRule(obj))
                        }
                    }
                } catch (e: Exception) {
                    Log.w("BackupRepo", "Failed to parse rules json", e)
                    emptyList()
                }
            }
            if (rawRules is JSONArray) {
                return buildList {
                    for (i in 0 until rawRules.length()) {
                        val obj = rawRules.optJSONObject(i) ?: continue
                        add(parseJsonToAccountingRule(obj))
                    }
                }
            }
            if (rawRules is List<*>) {
                return rawRules.mapNotNull { item ->
                    when (item) {
                        is AccountingRule -> item
                        is AiRule -> convertAiRuleToAccountingRule(item)
                        is JSONObject -> parseJsonToAccountingRule(item)
                        is Map<*, *> -> parseMapToAccountingRule(item)
                        is String -> {
                            try {
                                parseJsonToAccountingRule(JSONObject(item))
                            } catch (_: Exception) {
                                null
                            }
                        }
                        else -> null
                    }
                }
            }
            return emptyList()
        }

        private fun convertAiRuleToAccountingRule(aiRule: AiRule): AccountingRule {
            return AccountingRule(
                id = 0L,
                keyword = aiRule.keyword,
                isRegex = false,
                matchField = AccountingRule.MatchField.REMARK,
                matchMode = AccountingRule.MatchMode.ALL_TOKENS,
                targetType = aiRule.targetType,
                targetCategory = aiRule.targetCategory,
                targetBook = null,
                targetAccount1 = aiRule.targetAccount1,
                targetAccount2 = aiRule.targetAccount2,
                sort = 0,
                enabled = aiRule.isEnabled,
                source = AccountingRule.Source.USER,
                learnedAt = null,
                createdAt = System.currentTimeMillis(),
                updatedAt = System.currentTimeMillis()
            )
        }

        private fun parseJsonToAccountingRule(obj: JSONObject): AccountingRule {
            val hasMatchField = obj.has("matchField") || obj.has("matchMode") || obj.has("source")
            val keyword = obj.optString("keyword", "")
            val targetType = if (obj.has("targetType") && !obj.isNull("targetType")) obj.getInt("targetType") else null
            val targetCategory = if (obj.has("targetCategory") && !obj.isNull("targetCategory")) obj.getString("targetCategory") else null
            val targetAccount1 = if (obj.has("targetAccount1") && !obj.isNull("targetAccount1")) obj.getString("targetAccount1") else null
            val targetAccount2 = if (obj.has("targetAccount2") && !obj.isNull("targetAccount2")) obj.getString("targetAccount2") else null

            return if (hasMatchField) {
                val targetBook = if (obj.has("targetBook") && !obj.isNull("targetBook")) obj.getString("targetBook") else null
                val enabled = if (obj.has("enabled")) obj.optBoolean("enabled", true) else obj.optBoolean("isEnabled", true)
                AccountingRule(
                    id = 0L,
                    keyword = keyword,
                    isRegex = obj.optBoolean("isRegex", false),
                    matchField = obj.optString("matchField", AccountingRule.MatchField.REMARK),
                    matchMode = obj.optString("matchMode", AccountingRule.MatchMode.SUBSTRING),
                    targetType = targetType,
                    targetCategory = targetCategory,
                    targetBook = targetBook,
                    targetAccount1 = targetAccount1,
                    targetAccount2 = targetAccount2,
                    sort = obj.optInt("sort", 0),
                    enabled = enabled,
                    source = obj.optString("source", AccountingRule.Source.USER),
                    learnedAt = if (obj.has("learnedAt") && !obj.isNull("learnedAt")) obj.getLong("learnedAt") else null,
                    createdAt = obj.optLong("createdAt", System.currentTimeMillis()),
                    updatedAt = obj.optLong("updatedAt", System.currentTimeMillis())
                )
            } else {
                val enabled = if (obj.has("isEnabled")) obj.optBoolean("isEnabled", true) else obj.optBoolean("enabled", true)
                AccountingRule(
                    id = 0L,
                    keyword = keyword,
                    isRegex = false,
                    matchField = AccountingRule.MatchField.REMARK,
                    matchMode = AccountingRule.MatchMode.ALL_TOKENS,
                    targetType = targetType,
                    targetCategory = targetCategory,
                    targetBook = null,
                    targetAccount1 = targetAccount1,
                    targetAccount2 = targetAccount2,
                    sort = 0,
                    enabled = enabled,
                    source = AccountingRule.Source.USER,
                    learnedAt = null,
                    createdAt = System.currentTimeMillis(),
                    updatedAt = System.currentTimeMillis()
                )
            }
        }

        private fun parseMapToAccountingRule(map: Map<*, *>): AccountingRule {
            val json = JSONObject()
            map.forEach { (k, v) ->
                if (k != null) json.put(k.toString(), v)
            }
            return parseJsonToAccountingRule(json)
        }
    }


    suspend fun getFullData(): Map<String, Any> {
        return db.withTransaction {
            val books = db.bookDao().getAll()
            val sharedData = buildSharedRestoreData(
                books = books,
                ledgers = db.sharedLedgerDao().getAll(),
                members = db.sharedMemberDao().getAll(),
                queue = db.syncQueueDao().getAll(),
                pendingOperations = db.syncOperationDao().getPending(),
                syncedRemoteFiles = db.syncedRemoteFileDao().getAll()
            )
            mapOf(
                "assets" to db.assetDao().getAllAssetsList(),
                "bills" to db.billDao().getAllBillsList(),
                "deleted_bills" to db.deletedBillDao().getAllDeletedBills(),
                "investment_lots" to db.investmentLotDao().getAllLots(),
                "categories" to db.categoryDao().getAllCategoriesList(),
                "rules" to db.accountingRuleDao().listAll(),
                "chat_messages" to db.chatMessageDao().getAll(),
                "budgets" to db.budgetDao().getAll(),
                "recurring_patterns" to db.recurringPatternDao().getAll(),
                "books" to books,
                "shared_ledgers" to sharedData.ledgers,
                "shared_members" to sharedData.members,
                "sync_queue" to sharedData.pendingQueue,
                "sync_operations" to sharedData.pendingOperations,
                "sync_remote_files" to sharedData.syncedRemoteFiles
            )
        }
    }

    suspend fun restoreFullData(
        assets: List<Asset>?,
        bills: List<Bill>?,
        deletedBills: List<DeletedBill>?,
        investmentLots: List<InvestmentLot>?,
        categories: List<Category>?,
        rules: Any? = null,
        chatMessages: List<ChatMessage>?,
        budgets: List<Budget>?,
        recurringPatterns: List<RecurringPattern>?,
        books: List<Book>? = null,
        sharedRestoreData: SharedRestoreData? = null,
        sharedRestoreMode: SharedRestoreMode = SharedRestoreMode.LOCAL_COPY,
        newDeviceId: String? = null,
        beforeCommit: suspend () -> Unit = {}
    ) {
        db.withTransaction {
            requireOverwriteRestoreDependenciesAreComplete(
                bills = bills,
                deletedBills = deletedBills,
                investmentLots = investmentLots,
                chatMessages = chatMessages
            )
            requireInvestmentRestoreIsComplete(assets, investmentLots)
            validateRestoreBeforeMutation(
                bills = bills,
                budgets = budgets,
                sharedRestoreData = sharedRestoreData,
                sharedRestoreMode = sharedRestoreMode,
                newDeviceId = newDeviceId
            )
            val categoryIdMap = mutableMapOf<Long, Long>()
            val assetIdMap = mutableMapOf<Long, Long>()
            val billIdMap = mutableMapOf<Long, Long>()
            val skipActiveShared = sharedRestoreMode == SharedRestoreMode.SKIP_ACTIVE_SHARED
            val skipScope = resolveActiveSharedSkipScope(sharedRestoreMode, sharedRestoreData)

            books.orEmpty().forEach { book ->
                if (book.name.isNotBlank() && (!skipActiveShared || book.name !in skipScope.skippedBookNames)) {
                    db.bookDao().resolveOrCreateId(book.name)
                }
            }

            if (categories != null) {
                Log.d("BackupRepo", "开始恢复分类，共 ${categories.size} 条")
                alignCategoriesForOverwrite(categories, categoryIdMap)
            }

            if (assets != null) {
                alignAssetsForOverwrite(assets, assetIdMap)
            }

            if (bills != null) {
                if (skipActiveShared && skipScope.activeBookNames.isNotEmpty()) {
                    db.billDao().deleteNonSharedExcludingBooks(skipScope.activeBookNames.toList())
                    db.deletedBillDao().deleteExcludingBooks(skipScope.activeBookNames.toList())
                } else {
                    db.billDao().deleteAll()
                    db.deletedBillDao().deleteAll()
                }
                // 全量覆盖恢复会重排账单自增 ID：清空旧 captureId 入账回执，并将未入账退款的
                // refundSourceBillId 置空，防止待记退款错退到重排后的无关账单。
                db.externalImportDao().deleteAll()
                db.paymentCaptureDao().resetPendingRefundLinks(System.currentTimeMillis())
                // Lots survive a bill-only overwrite: sourceBillId is SET_NULL. Deleting them here
                // used to be safe only because overwrite forced assets in the same transaction.
                if (investmentLots != null) db.investmentLotDao().deleteAll()
                val existingCategoriesByName = db.categoryDao().getAllCategoriesList().associateBy { it.name }
                val existingAssetsByName = db.assetDao().getAllAssetsList().associateBy { it.name }
                val pendingRelated = mutableListOf<Pair<Long, Long>>()

                bills.forEach { bill ->
                    if (skipActiveShared && shouldSkipBillOnActiveSharedRestore(bill, skipScope.skippedBookNames)) {
                        return@forEach
                    }
                    val restoredBill = sanitizeBillForRestore(bill, sharedRestoreMode)
                    val remappedCategoryId = resolveCategoryId(bill, categoryIdMap, existingCategoriesByName)
                    val remappedAccountId = resolveAssetId(bill.accountId, bill.accountName, assetIdMap, existingAssetsByName)
                    val remappedToAccountId = resolveAssetId(bill.toAccountId, bill.toAccountName, assetIdMap, existingAssetsByName)

                    val insertedId = try {
                        db.billDao().insertBill(
                            restoredBill.copy(
                                id = 0,
                                categoryId = remappedCategoryId,
                                accountId = remappedAccountId,
                                toAccountId = remappedToAccountId,
                                categoryName = CategoryNameNormalizer.normalizeForStorage(bill.categoryName),
                                relatedBillId = null
                            )
                        )
                    } catch (e: Exception) {
                        Log.e(
                            "BackupRepo",
                            "恢复账单失败 oldBillId=${bill.id}, type=${bill.type}, amount=${bill.amount}, book=${bill.bookName}",
                            e
                        )
                        throw e
                    }
                    billIdMap[bill.id] = insertedId
                    bill.relatedBillId?.let { pendingRelated.add(insertedId to it) }
                }

                pendingRelated.forEach { (newBillId, oldRelatedId) ->
                    val newRelatedId = billIdMap[oldRelatedId] ?: return@forEach
                    val current = db.billDao().getBillById(newBillId) ?: return@forEach
                    db.billDao().updateBill(current.copy(relatedBillId = newRelatedId))
                }

                val filteredDeletedBills = if (skipActiveShared) {
                    deletedBills.orEmpty().filterNot {
                        shouldSkipDeletedBillOnActiveSharedRestore(it, skipScope.skippedBookNames)
                    }
                } else {
                    deletedBills.orEmpty()
                }
                val deletedOriginalIds = filteredDeletedBills
                    .mapTo(hashSetOf(), DeletedBill::originalBillId)
                filteredDeletedBills.forEach { deletedBill ->
                    db.deletedBillDao().insert(
                        prepareDeletedBillForRestore(
                            deletedBill,
                            categoryIdMap,
                            existingCategoriesByName,
                            assetIdMap,
                            existingAssetsByName,
                            billIdMap,
                            deletedOriginalIds
                        )
                    )
                }

                investmentLots.orEmpty().forEach { lot ->
                    val newAssetId = assetIdMap[lot.assetId] ?: lot.assetId
                    db.investmentLotDao().insertLot(
                        normalizeInvestmentLotForRestore(lot).copy(
                            id = 0L,
                            assetId = newAssetId,
                            sourceBillId = lot.sourceBillId?.let { billIdMap[it] }
                        )
                    )
                }
            }

            // Restoring categories without bills (or skipping active shared ledgers) leaves existing
            // bills in place; reconnect the ones carrying an empty category id.
            if (categories != null && (bills == null || skipActiveShared)) relinkBillsWithoutCategory()

            if (rules != null) {
                val incomingRules = convertRulesToAccountingRules(rules)
                val existingRules = db.accountingRuleDao().listAll().toMutableList()
                incomingRules.forEach { incoming ->
                    val existingIndex = existingRules.indexOfFirst {
                        it.keyword == incoming.keyword &&
                            it.matchField == incoming.matchField &&
                            it.targetCategory == incoming.targetCategory
                    }
                    if (existingIndex >= 0) {
                        val existing = existingRules[existingIndex]
                        val updated = incoming.copy(id = existing.id, updatedAt = System.currentTimeMillis())
                        db.accountingRuleDao().upsert(updated)
                        existingRules[existingIndex] = updated
                    } else {
                        val newId = db.accountingRuleDao().upsert(incoming.copy(id = 0L, updatedAt = System.currentTimeMillis()))
                        existingRules.add(incoming.copy(id = newId))
                    }
                }
                com.taostudio.tapaccounting.capture.rules.AccountingRuleEngine.invalidateCache()
            }

            if (chatMessages != null) {
                val existingIds = db.chatMessageDao().getAll().map { it.id }
                if (existingIds.isNotEmpty()) {
                    db.chatMessageDao().deleteByIds(existingIds)
                }
                // 整表覆盖式恢复：上面已清空原有聊天记录，此处无需再去重
                chatMessages.forEach { msg ->
                    db.chatMessageDao().insert(remapChatBillReferences(msg, billIdMap).copy(id = 0))
                }
            }

            if (budgets != null) {
                if (skipActiveShared && skipScope.activeBookIds.isNotEmpty()) {
                    db.budgetDao().deleteNonSharedExcludingBookIds(skipScope.activeBookIds.toList())
                } else {
                    db.budgetDao().deleteAll()
                }
                val currentCategories = db.categoryDao().getAllCategoriesList()
                budgets.forEach { budget ->
                    if (skipActiveShared && shouldSkipBudgetOnActiveSharedRestore(budget, skipScope.skippedBookNames)) {
                        return@forEach
                    }
                    prepareBudgetForRestore(budget, categoryIdMap, currentCategories, sharedRestoreMode)
                        ?.let { db.budgetDao().saveForSlot(it) }
                }
            }

            if (recurringPatterns != null) {
                db.recurringPatternDao().deleteAll()
                val currentCategories = db.categoryDao().getAllCategoriesList()
                recurringPatterns.forEach { pattern ->
                    db.recurringPatternDao().insert(
                        prepareRecurringPatternForRestore(pattern, categoryIdMap, currentCategories)
                    )
                }
            }

            if (categories != null) {
                relinkBudgetsAndPatternsAfterCategoryRebuild(
                    relinkBudgets = budgets == null || skipActiveShared,
                    relinkPatterns = recurringPatterns == null
                )
            }

            if (sharedRestoreMode == SharedRestoreMode.RECONNECT && sharedRestoreData != null) {
                restoreSharedSnapshot(sharedRestoreData, requireNotNull(newDeviceId))
            }
            beforeCommit()
        }
    }

    /**
     * 合并恢复：只补充备份中有、本地没有的数据，不删除现有数据，不回退资产余额。
     * - 资产/分类：按名称去重，已存在则跳过
     * - 账单：按 时间+金额+类型+账户名 去重，已存在则跳过
     * - 设置：覆盖写入（设置本身就是替换语义）
     */
    suspend fun mergeRestoreFullData(
        assets: List<Asset>?,
        bills: List<Bill>?,
        deletedBills: List<DeletedBill>? = null,
        investmentLots: List<InvestmentLot>?,
        categories: List<Category>?,
        rules: Any? = null,
        chatMessages: List<ChatMessage>?,
        budgets: List<Budget>?,
        recurringPatterns: List<RecurringPattern>?,
        books: List<Book>? = null,
        sharedRestoreData: SharedRestoreData? = null,
        sharedRestoreMode: SharedRestoreMode = SharedRestoreMode.LOCAL_COPY,
        newDeviceId: String? = null,
        beforeCommit: suspend () -> Unit = {}
    ): MergeRestoreResult {
        var insertedAssets = 0
        var skippedAssets = 0
        var insertedCategories = 0
        var skippedCategories = 0
        var insertedBills = 0
        var skippedBills = 0
        var insertedInvestmentLots = 0
        var skippedInvestmentLots = 0
        var insertedRules = 0
        var insertedChatMessages = 0
        var insertedBudgets = 0
        var insertedRecurringPatterns = 0

        db.withTransaction {
            requireInvestmentRestoreIsComplete(assets, investmentLots)
            validateRestoreBeforeMutation(
                bills = bills,
                budgets = budgets,
                sharedRestoreData = sharedRestoreData,
                sharedRestoreMode = sharedRestoreMode,
                newDeviceId = newDeviceId
            )
            val categoryIdMap = mutableMapOf<Long, Long>()
            val assetIdMap = mutableMapOf<Long, Long>()
            val billIdMap = mutableMapOf<Long, Long>()
            val skipActiveShared = sharedRestoreMode == SharedRestoreMode.SKIP_ACTIVE_SHARED
            val skipScope = resolveActiveSharedSkipScope(sharedRestoreMode, sharedRestoreData)

            books.orEmpty().forEach { book ->
                if (book.name.isNotBlank() && (!skipActiveShared || book.name !in skipScope.skippedBookNames)) {
                    db.bookDao().resolveOrCreateId(book.name)
                }
            }

            // ── 分类：全新空库（无任何账单/回收站记录）恢复时，先清掉首次启动种入的默认分类，
            // 避免重装后合并恢复多出一堆不需要的默认分类；已有账单的老库仍按名称去重合并 ──
            if (categories != null) {
                val isFreshEmptyDb = db.billDao().getAllBillsList().isEmpty() &&
                    db.deletedBillDao().getCount() == 0
                if (isFreshEmptyDb && categories.isNotEmpty()) {
                    alignCategoriesForOverwrite(categories, categoryIdMap)
                    insertedCategories = categories.size
                } else {
                    val existingByName = db.categoryDao().getAllCategoriesList().associateBy { it.name }
                    val roots = categories.filter { it.parentId == null }
                    val children = categories.filter { it.parentId != null }

                    roots.forEach { cat ->
                        val existing = existingByName[cat.name]
                        if (existing != null) {
                            categoryIdMap[cat.id] = existing.id
                            skippedCategories++
                        } else {
                            val newId = db.categoryDao().insertCategory(cat.copy(id = 0))
                            categoryIdMap[cat.id] = newId
                            insertedCategories++
                        }
                    }
                    children.forEach { cat ->
                        val existing = existingByName[cat.name]
                        if (existing != null) {
                            categoryIdMap[cat.id] = existing.id
                            skippedCategories++
                        } else {
                            val newParentId = cat.parentId?.let { categoryIdMap[it] }
                            val newId = db.categoryDao().insertCategory(cat.copy(id = 0, parentId = newParentId))
                            categoryIdMap[cat.id] = newId
                            insertedCategories++
                        }
                    }
                }
            }

            // ── 资产：按名称去重 ──
            if (assets != null) {
                val existingByName = db.assetDao().getAllAssetsList().associateBy { it.name }
                assets.forEach { asset ->
                    val existing = existingByName[asset.name]
                    if (existing != null) {
                        assetIdMap[asset.id] = existing.id
                        skippedAssets++
                    } else {
                        val newId = db.assetDao().insertAsset(asset.copy(id = 0))
                        assetIdMap[asset.id] = newId
                        insertedAssets++
                    }
                }
            }

            // ── 账单：按 时间+金额+类型+账户名 去重，不改资产余额 ──
            if (bills != null) {
                val existingCategoriesByName = db.categoryDao().getAllCategoriesList().associateBy { it.name }
                val existingAssetsByName = db.assetDao().getAllAssetsList().associateBy { it.name }
                val pendingRelated = mutableListOf<Pair<Long, Long>>()

                bills.forEach { bill ->
                    if (skipActiveShared && shouldSkipBillOnActiveSharedRestore(bill, skipScope.skippedBookNames)) {
                        skippedBills++
                        return@forEach
                    }
                    val restoredBill = sanitizeBillForRestore(bill, sharedRestoreMode)
                    val isReconnectingSharedBill =
                        sharedRestoreMode == SharedRestoreMode.RECONNECT && restoredBill.isShared
                    val existingBill = if (isReconnectingSharedBill) {
                        restoredBill.sharedId?.let { db.billDao().getBySharedId(it) }
                    } else {
                        db.billDao().getBillsBetweenTimesList(bill.time, bill.time).firstOrNull {
                            isSameBillForMerge(it, bill)
                        }
                    }

                    if (existingBill != null) {
                        check(existingBill.bookName == restoredBill.bookName) {
                            "合并恢复去重命中跨账本账单 old=${bill.id} book=${bill.bookName} existingBook=${existingBill.bookName}"
                        }
                        billIdMap[bill.id] = existingBill.id
                        skippedBills++
                        return@forEach
                    }

                    val remappedCategoryId = resolveCategoryId(bill, categoryIdMap, existingCategoriesByName)
                    val remappedAccountId = resolveAssetId(bill.accountId, bill.accountName, assetIdMap, existingAssetsByName)
                    val remappedToAccountId = resolveAssetId(bill.toAccountId, bill.toAccountName, assetIdMap, existingAssetsByName)

                    val insertedId = db.billDao().insertBill(
                        restoredBill.copy(
                            id = 0,
                            categoryId = remappedCategoryId,
                            accountId = remappedAccountId,
                            toAccountId = remappedToAccountId,
                            categoryName = CategoryNameNormalizer.normalizeForStorage(bill.categoryName),
                            relatedBillId = null
                        )
                    )
                    insertedBills++
                    billIdMap[bill.id] = insertedId
                    bill.relatedBillId?.let { pendingRelated.add(insertedId to it) }
                }

                // 修复退款关联
                pendingRelated.forEach { (newBillId, oldRelatedId) ->
                    // 在备份账单中找 oldRelatedId 对应的新 ID
                    val oldRelatedBill = bills.find { it.id == oldRelatedId } ?: return@forEach
                    val match = db.billDao().countDuplicateBills(
                        time = oldRelatedBill.time,
                        amount = oldRelatedBill.amount,
                        type = oldRelatedBill.type,
                        accountName = oldRelatedBill.accountName
                    )
                    // 如果关联账单已存在（之前插入的或本地原有的），尝试匹配
                    val candidates = db.billDao().getBillsBetweenTimesList(oldRelatedBill.time, oldRelatedBill.time)
                    val relatedBill = candidates.find {
                        it.amount == oldRelatedBill.amount &&
                            it.type == oldRelatedBill.type &&
                            it.accountName == oldRelatedBill.accountName
                    }
                    if (relatedBill != null) {
                        val current = db.billDao().getBillById(newBillId) ?: return@forEach
                        db.billDao().updateBill(current.copy(relatedBillId = relatedBill.id))
                    }
                }
            }

            // 合并恢复会跳过已存在的账单，它们的分类关联同样需要补齐（原因见覆盖路径的注释）。
            relinkBillsWithoutCategory()

            if (investmentLots != null) {
                investmentLots.forEach { lot ->
                    val newAssetId = assetIdMap[lot.assetId] ?: return@forEach
                    val mappedSourceBillId = lot.sourceBillId?.let { billIdMap[it] }
                    if (mappedSourceBillId != null &&
                        db.investmentLotDao().getLotBySourceBillId(mappedSourceBillId) != null
                    ) {
                        skippedInvestmentLots++
                        return@forEach
                    }
                    db.investmentLotDao().insertLot(
                        normalizeInvestmentLotForRestore(lot).copy(
                            id = 0L,
                            assetId = newAssetId,
                            sourceBillId = mappedSourceBillId
                        )
                    )
                    insertedInvestmentLots++
                }
            }

            if (deletedBills != null) {
                val existingSignatures = db.deletedBillDao().getAllDeletedBills()
                    .mapTo(hashSetOf(), ::deletedBillSignature)
                val currentCategories = db.categoryDao().getAllCategoriesList().associateBy(Category::name)
                val currentAssets = db.assetDao().getAllAssetsList().associateBy(Asset::name)
                val deletedOriginalIds = deletedBills.mapTo(hashSetOf(), DeletedBill::originalBillId)
                deletedBills.forEach { deletedBill ->
                    if (skipActiveShared && shouldSkipDeletedBillOnActiveSharedRestore(deletedBill, skipScope.skippedBookNames)) {
                        return@forEach
                    }
                    if (deletedBillSignature(deletedBill) in existingSignatures) return@forEach
                    val restored = prepareDeletedBillForRestore(
                        deletedBill,
                        categoryIdMap,
                        currentCategories,
                        assetIdMap,
                        currentAssets,
                        billIdMap,
                        deletedOriginalIds
                    )
                    db.deletedBillDao().insert(restored)
                    existingSignatures += deletedBillSignature(deletedBill)
                }
            }

            // ── 规则：追加 ──
            if (rules != null) {
                val incomingRules = convertRulesToAccountingRules(rules)
                val existingRules = db.accountingRuleDao().listAll().toMutableList()
                incomingRules.forEach { incoming ->
                    val isDup = existingRules.any {
                        it.keyword == incoming.keyword &&
                            it.matchField == incoming.matchField &&
                            it.targetCategory == incoming.targetCategory
                    }
                    if (!isDup) {
                        val newId = db.accountingRuleDao().upsert(incoming.copy(id = 0L, updatedAt = System.currentTimeMillis()))
                        existingRules.add(incoming.copy(id = newId))
                        insertedRules++
                    }
                }
                com.taostudio.tapaccounting.capture.rules.AccountingRuleEngine.invalidateCache()
            }

            // ── 聊天记录：追加 ──
            if (chatMessages != null) {
                // P2-20: 合并恢复按「类型 + 内容 + 时间戳」去重（ChatMessage 时间字段为 timestamp）
                val existingMsgs = db.chatMessageDao().getAll().toMutableList()
                chatMessages.forEach { msg ->
                    val mapped = remapChatBillReferences(msg, billIdMap).copy(id = 0)
                    val isDup = existingMsgs.any { e ->
                        e.msgType == mapped.msgType && e.content == mapped.content && e.timestamp == mapped.timestamp
                    }
                    if (isDup) return@forEach
                    db.chatMessageDao().insert(mapped)
                    existingMsgs += mapped
                    insertedChatMessages++
                }
            }

            // ── 预算：覆盖（按账本+月份+分类去重） ──
            if (budgets != null) {
                val currentCategories = db.categoryDao().getAllCategoriesList()
                budgets.forEach { budget ->
                    if (skipActiveShared && shouldSkipBudgetOnActiveSharedRestore(budget, skipScope.skippedBookNames)) {
                        return@forEach
                    }
                    val restored = prepareBudgetForRestore(
                        budget,
                        categoryIdMap,
                        currentCategories,
                        sharedRestoreMode
                    )
                    if (restored != null) {
                        db.budgetDao().saveForSlot(restored)
                        insertedBudgets++
                    }
                }
            }

            // ── 周期记账模式：追加 ──
            if (recurringPatterns != null) {
                val currentCategories = db.categoryDao().getAllCategoriesList()
                recurringPatterns.forEach { pattern ->
                    db.recurringPatternDao().insert(
                        prepareRecurringPatternForRestore(pattern, categoryIdMap, currentCategories)
                    )
                    insertedRecurringPatterns++
                }
            }

            if (sharedRestoreMode == SharedRestoreMode.RECONNECT && sharedRestoreData != null) {
                restoreSharedSnapshot(sharedRestoreData, requireNotNull(newDeviceId))
            }
            beforeCommit()
        }

        return MergeRestoreResult(
            insertedAssets = insertedAssets, skippedAssets = skippedAssets,
            insertedCategories = insertedCategories, skippedCategories = skippedCategories,
            insertedBills = insertedBills, skippedBills = skippedBills,
            insertedInvestmentLots = insertedInvestmentLots,
            skippedInvestmentLots = skippedInvestmentLots,
            insertedRules = insertedRules, insertedChatMessages = insertedChatMessages,
            insertedBudgets = insertedBudgets, insertedRecurringPatterns = insertedRecurringPatterns
        )
    }

    /**
     * Runs before any table is touched.
     *
     * The guard only cares about the two modules that can carry shared identity, which is exactly
     * when [bills] or [budgets] were selected. Local-only modules are never blocked here.
     */
    private suspend fun validateRestoreBeforeMutation(
        bills: List<Bill>?,
        budgets: List<Budget>?,
        sharedRestoreData: SharedRestoreData?,
        sharedRestoreMode: SharedRestoreMode,
        newDeviceId: String?
    ) {
        val localLedgerUuids = db.sharedLedgerDao().getAll().mapTo(hashSetOf()) { it.uuid }
        requireSharedRestoreGuard(
            hasActiveSharedLedgers = localLedgerUuids.isNotEmpty(),
            writesSharedEntities = bills != null || budgets != null,
            sharedRestoreMode = sharedRestoreMode
        )
        if (sharedRestoreMode == SharedRestoreMode.LOCAL_COPY ||
            sharedRestoreMode == SharedRestoreMode.SKIP_ACTIVE_SHARED
        ) return

        val reconnectData = requireNotNull(sharedRestoreData) {
            "重新连接共享账本需要完整的共享恢复数据"
        }
        val deviceId = requireNotNull(newDeviceId) {
            "重新连接共享账本需要由上层生成新的设备 ID"
        }
        val sharedBookNames = mutableSetOf<String>()
        val ledgersByBook = reconnectData.ledgers.associateBy { it.bookName }
        val membersByLedger = reconnectData.members.groupBy { it.ledgerUuid }

        bills.orEmpty().forEach { bill ->
            val hasSharedMarker = bill.isShared || bill.sharedId != null || bill.memberId != null ||
                bill.sharedRevision != 0L || bill.sharedDeviceId != null || bill.relatedSharedId != null
            if (!hasSharedMarker) return@forEach
            require(bill.isShared && Operation.UUID_PATTERN.matches(bill.sharedId.orEmpty())) {
                "共享账单缺少有效的共享 ID"
            }
            require(Operation.UUID_PATTERN.matches(bill.memberId.orEmpty()) && bill.sharedRevision > 0) {
                "共享账单缺少有效的成员或版本信息"
            }
            bill.relatedSharedId?.let { relatedId ->
                require(Operation.UUID_PATTERN.matches(relatedId)) { "共享账单关联 ID 无效" }
            }
            val ledger = requireNotNull(ledgersByBook[bill.bookName]) {
                "共享账单 ${bill.sharedId} 缺少对应共享账本"
            }
            require(membersByLedger[ledger.uuid].orEmpty().any { it.memberId == bill.memberId }) {
                "共享账单 ${bill.sharedId} 的成员不在共享账本中"
            }
            sharedBookNames += bill.bookName
        }
        budgets.orEmpty().forEach { budget ->
            val hasSharedMarker = budget.isShared || budget.sharedId != null || budget.revision != 0L ||
                budget.sharedDeviceId != null || budget.memberBudgetAllocations != null
            if (!hasSharedMarker) return@forEach
            require(budget.isShared && Operation.UUID_PATTERN.matches(budget.sharedId.orEmpty()) && budget.revision > 0) {
                "共享预算缺少有效的共享 ID 或版本信息"
            }
            require(budget.bookName in ledgersByBook) {
                "共享预算 ${budget.sharedId} 缺少对应共享账本"
            }
            sharedBookNames += budget.bookName
        }

        validateSharedReconnect(reconnectData, deviceId, sharedBookNames)
    }

    private fun requireInvestmentRestoreIsComplete(
        assets: List<Asset>?,
        investmentLots: List<InvestmentLot>?
    ) {
        if (investmentLots == null) return
        val backupAssetIds = requireNotNull(assets) {
            "恢复投资批次时必须同时恢复对应资产"
        }.mapTo(hashSetOf(), Asset::id)
        require(investmentLots.all { it.assetId in backupAssetIds }) {
            "投资批次缺少对应的备份资产"
        }
    }

    /**
     * Rebuilds the shared runtime state the backup describes.
     *
     * Reconnecting on the *same* device is supported: a ledger that is already present is updated in
     * place instead of inserted, so its local id — and every member, outbox row and sync-state row
     * that references it — stays stable. The outbox is merged rather than replaced, so operations
     * queued after the backup was taken survive the restore.
     */
    private suspend fun restoreSharedSnapshot(data: SharedRestoreData, newDeviceId: String) {
        val ledgerIdByUuid = mutableMapOf<String, Long>()
        data.ledgers.forEach { restored ->
            val bookId = db.bookDao().resolveOrCreateId(restored.bookName)
            val existing = db.sharedLedgerDao().getByUuid(restored.uuid)
            val ledgerId = if (existing == null) {
                db.sharedLedgerDao().insert(
                    SharedLedger(
                        uuid = restored.uuid,
                        bookId = bookId,
                        name = restored.name,
                        webdavUrl = restored.webdavUrl,
                        webdavUser = restored.webdavUser,
                        remotePath = restored.remotePath,
                        localMemberId = restored.localMemberId,
                        createdAt = restored.createdAt
                    )
                )
            } else {
                db.sharedLedgerDao().update(
                    existing.copy(
                        bookId = bookId,
                        name = restored.name,
                        webdavUrl = restored.webdavUrl,
                        webdavUser = restored.webdavUser,
                        remotePath = restored.remotePath,
                        localMemberId = restored.localMemberId,
                        createdAt = restored.createdAt
                    )
                )
                // The preflight already fetched the live remote roster, so replacing the cached
                // members of this ledger cannot drop a member who joined after the backup.
                db.sharedMemberDao().deleteByLedgerId(existing.id)
                existing.id
            }
            ledgerIdByUuid[restored.uuid] = ledgerId
        }

        val restoredMembers = data.members.map { restored ->
            SharedMember(
                ledgerId = ledgerIdByUuid.getValue(restored.ledgerUuid),
                memberId = restored.memberId,
                displayName = restored.displayName,
                joinOrder = restored.joinOrder,
                isLocal = restored.isLocal,
                profileId = restored.profileId,
                joinedAt = restored.joinedAt
                    ?: if (restored.displayName.isNotBlank() || restored.joinOrder == 1) 1L else null
            )
        }
        if (restoredMembers.isNotEmpty()) db.sharedMemberDao().insertAll(restoredMembers)

        val operationById = data.pendingOperations.associateBy { it.operationId }
        data.pendingQueue.sortedBy { it.createdAt }.forEach { queued ->
            val operation = operationById.getValue(queued.operationId)
            val ledger = data.ledgers.single { it.uuid == queued.ledgerUuid }
            val (restoredOperation, restoredQueue) = materializePendingOperation(
                operation = operation,
                queue = queued,
                ledgerId = ledgerIdByUuid.getValue(queued.ledgerUuid),
                ledgerRemotePath = ledger.remotePath,
                newDeviceId = newDeviceId
            )
            // Merge instead of asserting emptiness: on a same-device reconnect the outbox already
            // holds these operations, and an operation id is a stable UUID so a duplicate is the
            // same operation rather than a conflict.
            db.syncOperationDao().insertIgnore(restoredOperation)
            db.syncQueueDao().insertIgnore(restoredQueue)
        }

        val restoredRemoteFiles = data.syncedRemoteFiles.mapNotNull { file ->
            val ledgerId = ledgerIdByUuid[file.ledgerUuid] ?: return@mapNotNull null
            SyncedRemoteFile(
                ledgerId = ledgerId,
                remotePath = file.remotePath,
                processedAt = file.processedAt
            )
        }
        if (restoredRemoteFiles.isNotEmpty()) {
            db.syncedRemoteFileDao().insertIgnoreAll(restoredRemoteFiles)
        }
    }

    private data class ActiveSharedSkipScope(
        val activeBookIds: Set<Long> = emptySet(),
        val activeBookNames: Set<String> = emptySet(),
        val skippedBookNames: Set<String> = emptySet()
    )

    private suspend fun resolveActiveSharedSkipScope(
        sharedRestoreMode: SharedRestoreMode,
        sharedRestoreData: SharedRestoreData?
    ): ActiveSharedSkipScope {
        if (sharedRestoreMode != SharedRestoreMode.SKIP_ACTIVE_SHARED) return ActiveSharedSkipScope()
        val activeBookIds = db.sharedLedgerDao().getAll().mapTo(hashSetOf()) { it.bookId }
        val activeBookNames = if (activeBookIds.isNotEmpty()) {
            db.bookDao().getAll().filter { it.id in activeBookIds }.mapTo(hashSetOf()) { it.name }
        } else {
            emptySet()
        }
        val skippedBookNames = activeBookNames + sharedRestoreData?.ledgers.orEmpty().map { it.bookName }
        return ActiveSharedSkipScope(
            activeBookIds = activeBookIds,
            activeBookNames = activeBookNames,
            skippedBookNames = skippedBookNames
        )
    }

    /**
     * Overwrite restore for categories clears all existing/default categories and rebuilds the exact
     * parent-child hierarchy from the backup.
     *
     * Parents are inserted before children using [orderCategoriesForRebuild] and `categoryIdMap`
     * remaps each `parentId` to the newly inserted Room id. Untouched bills (via `SET_NULL` +
     * [relinkBillsWithoutCategory]), budgets, and recurring patterns are relinked by path/name
     * afterwards ([relinkBudgetsAndPatternsAfterCategoryRebuild]).
     */
    private suspend fun alignCategoriesForOverwrite(
        incoming: List<Category>,
        categoryIdMap: MutableMap<Long, Long>
    ) {
        db.categoryDao().deleteAll()
        // Parents must exist before their children so the parent id map is already populated.
        orderCategoriesForRebuild(incoming).forEach { category ->
            val parentId = category.parentId?.let { categoryIdMap[it] }
            categoryIdMap[category.id] = db.categoryDao().insertCategory(
                category.copy(id = 0, parentId = parentId)
            )
        }
    }

    private suspend fun relinkBudgetsAndPatternsAfterCategoryRebuild(
        relinkBudgets: Boolean,
        relinkPatterns: Boolean
    ) {
        if (!relinkBudgets && !relinkPatterns) return
        val newCategories = db.categoryDao().getAllCategoriesList()
        if (newCategories.isEmpty()) return

        if (relinkBudgets) {
            db.budgetDao().getAll().forEach { budget ->
                val relinked = relinkBudgetAfterCategoryRebuild(budget, newCategories) ?: return@forEach
                if (db.budgetDao().getBySlot(budget.bookId, budget.yearMonth, relinked.categoryKey) == null) {
                    db.budgetDao().update(relinked)
                }
            }
        }

        if (relinkPatterns) {
            db.recurringPatternDao().getAll().forEach { pattern ->
                val relinked = relinkPatternAfterCategoryRebuild(pattern, newCategories) ?: return@forEach
                db.recurringPatternDao().update(relinked)
            }
        }
    }

    /**
     * Overwrite restore for assets mirrors categories: match by name and keep the existing id, so
     * bills, investment lots and drafts that reference the asset keep resolving.
     */
    private suspend fun alignAssetsForOverwrite(
        incoming: List<Asset>,
        assetIdMap: MutableMap<Long, Long>
    ) {
        val existing = db.assetDao().getAllAssetsList()
        val existingByName = existing.groupBy(Asset::name)
        val matchedLocalIds = mutableSetOf<Long>()

        incoming.forEach { asset ->
            val local = existingByName[asset.name].orEmpty().firstOrNull { it.id !in matchedLocalIds }
            if (local == null) {
                assetIdMap[asset.id] = db.assetDao().insertAsset(asset.copy(id = 0))
            } else {
                matchedLocalIds += local.id
                db.assetDao().updateAsset(asset.copy(id = local.id))
                assetIdMap[asset.id] = local.id
            }
        }

        existing.forEach { local ->
            if (local.id !in matchedLocalIds) db.assetDao().deleteAsset(local)
        }
    }

    /**
     * Reconnects bills whose category id is empty to the category their own name snapshot points at.
     *
     * A bill stores the display path (`吃的 - 三餐`) while the category stores the leaf, so the match
     * goes through the leaf. Only a (leaf, type) pair that singles out exactly one category is used,
     * which keeps the duplicate names this app allows (`其他` exists as both expense and income) from
     * being resolved to the wrong side. Bills whose name no longer exists as a category are left
     * alone: they keep their own snapshot for display and simply stay out of category budgets.
     */
    private suspend fun relinkBillsWithoutCategory() {
        UncategorizedBillRelinker.relink(db)
    }

    private suspend fun prepareBudgetForRestore(
        budget: Budget,
        categoryIdMap: Map<Long, Long>,
        currentCategories: List<Category>,
        sharedRestoreMode: SharedRestoreMode
    ): Budget? {
        val category = resolveBudgetCategoryForRestore(budget, categoryIdMap, currentCategories)
            ?: return null
        val bookName = normalizeBudgetBookName(budget.bookName)
        return sanitizeBudgetForRestore(budget, sharedRestoreMode).copy(
            id = 0,
            bookId = db.bookDao().resolveOrCreateId(bookName),
            bookName = bookName,
            categoryId = category.categoryId,
            categoryKey = category.categoryId ?: Budget.TOTAL_CATEGORY_KEY,
            categoryName = category.categoryName
        )
    }

    /**
     * Overwrite restore rebuilds the bill id space, so every table that stores a bill id must be
     * rewritten in the same transaction.
     *
     * Categories and assets are deliberately *not* part of this group:
     * - Categories clear existing/default rows and rebuild the backup's hierarchy
     *   ([alignCategoriesForOverwrite]), then relink untouched bills, budgets, and recurring
     *   patterns by path/name ([relinkBillsWithoutCategory], [relinkBudgetsAndPatternsAfterCategoryRebuild]).
     * - Assets match by name and keep their existing ids ([alignAssetsForOverwrite]).
     *
     * So a category-only or asset-only overwrite no longer drags bills in with it.
     */
    private fun requireOverwriteRestoreDependenciesAreComplete(
        bills: List<Bill>?,
        deletedBills: List<DeletedBill>?,
        investmentLots: List<InvestmentLot>?,
        chatMessages: List<ChatMessage>?
    ) {
        if (bills == null) {
            require(deletedBills == null && investmentLots == null && chatMessages == null) {
                "未恢复账单时不能单独覆盖删除记录、投资批次或聊天记录"
            }
            return
        }
        require(deletedBills != null && chatMessages != null) {
            "覆盖恢复账单时必须同时恢复删除记录与聊天记录，否则账单引用会断裂"
        }
    }

    private fun prepareRecurringPatternForRestore(
        pattern: RecurringPattern,
        categoryIdMap: Map<Long, Long>,
        currentCategories: List<Category>
    ): RecurringPattern {
        val categoriesByName = currentCategories.associateBy(Category::name)
        val mappedCategoryId = pattern.categoryId?.let { oldId ->
            categoryIdMap[oldId] ?: pattern.categoryName
                ?.let(::categoryNameCandidates)
                ?.firstNotNullOfOrNull { categoriesByName[it]?.id }
        }
        return pattern.copy(
            id = 0,
            categoryId = mappedCategoryId,
            categoryName = pattern.categoryName?.let(CategoryNameNormalizer::normalizeForStorage)
        )
    }

    private fun prepareDeletedBillForRestore(
        deletedBill: DeletedBill,
        categoryIdMap: Map<Long, Long>,
        categoriesByName: Map<String, Category>,
        assetIdMap: Map<Long, Long>,
        assetsByName: Map<String, Asset>,
        liveBillIdMap: Map<Long, Long>,
        deletedOriginalIds: Set<Long>
    ): DeletedBill {
        val categoryId = deletedBill.categoryId?.let { oldId ->
            categoryIdMap[oldId] ?: categoryNameCandidates(deletedBill.categoryName)
                .firstNotNullOfOrNull { categoriesByName[it]?.id }
        }
        val relatedId = deletedBill.relatedBillId?.let { oldRelatedId ->
            liveBillIdMap[oldRelatedId] ?: oldRelatedId.takeIf { it in deletedOriginalIds }
        }
        return deletedBill.copy(
            id = 0L,
            originalBillId = deletedBill.originalBillId,
            categoryId = categoryId,
            accountId = resolveAssetId(
                deletedBill.accountId, deletedBill.accountName, assetIdMap, assetsByName
            ),
            toAccountId = resolveAssetId(
                deletedBill.toAccountId, deletedBill.toAccountName, assetIdMap, assetsByName
            ),
            categoryName = CategoryNameNormalizer.normalizeForStorage(deletedBill.categoryName),
            relatedBillId = relatedId
        )
    }

    private fun deletedBillSignature(bill: DeletedBill): String =
        listOf(
            bill.originalBillId,
            bill.type,
            bill.subType,
            bill.amount.toBits(),
            bill.time,
            bill.bookName,
            bill.deletedAt
        ).joinToString("\u0000")

    private fun remapChatBillReferences(msg: ChatMessage, billIdMap: Map<Long, Long>): ChatMessage {
        if (msg.msgType != 4) return msg

        val oldBillIds = ChatBillMessageParser.parseBillIds(msg.billIds)
        val newBillIds = oldBillIds.mapNotNull(billIdMap::get)
        val baseBillIdsJson = JSONArray(newBillIds.map { it.toString() }).toString()
        val newBillIdsText = if (ChatBillMessageParser.isDeprecatedBillMessage(msg.billIds)) {
            ChatBillMessageParser.markBillIdsAsDeprecated(baseBillIdsJson)
        } else {
            baseBillIdsJson
        }

        return msg.copy(
            billIds = newBillIdsText,
            content = remapChatBillContentIds(msg.content, billIdMap)
        )
    }

    private fun remapChatBillContentIds(content: String, billIdMap: Map<Long, Long>): String {
        if (content.isBlank()) return content
        return runCatching {
            val root = JSONObject(content)
            root.optJSONArray("bills")?.let { bills ->
                for (i in 0 until bills.length()) {
                    val billJson = bills.optJSONObject(i) ?: continue
                    val oldId = billJson.optLong("id", 0L)
                    billIdMap[oldId]?.let { mapped ->
                        billJson.put("id", mapped)
                    } ?: billJson.remove("id")
                }
            }
            remapIdArray(root, "deprecatedBillIds", billIdMap)
            remapIdArray(root, "editedBillIds", billIdMap)
            root.toString()
        }.getOrElse { content }
    }

    private fun remapIdArray(root: JSONObject, key: String, billIdMap: Map<Long, Long>) {
        val source = root.optJSONArray(key) ?: return
        val remapped = JSONArray()
        for (i in 0 until source.length()) {
            val oldId = source.optLong(i, 0L)
            billIdMap[oldId]?.let(remapped::put)
        }
        root.put(key, remapped)
    }

    private fun resolveCategoryId(
        bill: Bill,
        categoryIdMap: Map<Long, Long>,
        existingCategoriesByName: Map<String, Category>
    ): Long? {
        val oldCategoryId = bill.categoryId ?: return null
        categoryIdMap[oldCategoryId]?.let { return it }
        for (name in categoryNameCandidates(bill.categoryName)) {
            existingCategoriesByName[name]?.id?.let { return it }
        }
        return null
    }

    private fun resolveAssetId(
        oldAssetId: Long?,
        assetName: String,
        assetIdMap: Map<Long, Long>,
        existingAssetsByName: Map<String, Asset>
    ): Long? {
        oldAssetId?.let { assetIdMap[it]?.let { mapped -> return mapped } }
        val key = assetName.trim()
        if (key.isBlank()) return null
        return existingAssetsByName[key]?.id
    }

    /**
     * Names a stored bill category may be keyed by.
     *
     * Bills keep a display path such as `吃的 - 三餐` while `categories.name` holds the leaf `三餐`,
     * so the leaf has to be a candidate. [CategoryNameNormalizer.UNIFIED_CHILD_SEPARATOR] is the
     * separator this app writes; `>` only survives in archives produced by older versions. Refund
     * bills add a `退款：` prefix that is never part of a category name.
     */
    private fun categoryNameCandidates(raw: String): List<String> {
        val candidates = linkedSetOf<String>()
        listOf(raw, CategoryNameNormalizer.stripRefundPrefix(raw)).forEach { source ->
            val normalized = CategoryNameNormalizer.normalizeForStorage(source)
            if (normalized.isBlank()) return@forEach
            candidates += normalized
            candidates += CategoryNameNormalizer.leafName(normalized)
            val legacyLeaf = normalized.substringAfterLast(LEGACY_CHILD_SEPARATOR, "").trim()
            if (legacyLeaf.isNotBlank()) candidates += legacyLeaf
        }
        return candidates.filter { it.isNotBlank() }
    }
}

data class MergeRestoreResult(
    val insertedAssets: Int = 0,
    val skippedAssets: Int = 0,
    val insertedCategories: Int = 0,
    val skippedCategories: Int = 0,
    val insertedBills: Int = 0,
    val skippedBills: Int = 0,
    val insertedInvestmentLots: Int = 0,
    val skippedInvestmentLots: Int = 0,
    val insertedRules: Int = 0,
    val insertedChatMessages: Int = 0,
    val insertedBudgets: Int = 0,
    val insertedRecurringPatterns: Int = 0
)
