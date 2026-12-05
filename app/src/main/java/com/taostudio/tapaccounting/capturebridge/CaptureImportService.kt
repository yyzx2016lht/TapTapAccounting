package com.taostudio.tapaccounting.capturebridge

import android.content.Context
import android.os.ParcelFileDescriptor
import android.util.Base64
import androidx.room.withTransaction
import com.taostudio.tapaccounting.AiImageCompressor
import com.taostudio.tapaccounting.AIService
import com.taostudio.tapaccounting.BookAccountManager
import com.taostudio.tapaccounting.Prefs
import com.taostudio.tapaccounting.Utils
import com.taostudio.tapaccounting.capture.CaptureInboxEvents
import com.taostudio.tapaccounting.capture.bridge.RuleLearningManager
import com.taostudio.tapaccounting.capture.contract.ImportBill
import com.taostudio.tapaccounting.capture.contract.ImportItemStatus
import com.taostudio.tapaccounting.capture.contract.LocalBillType
import com.taostudio.tapaccounting.capture.data.AssetMappingRule
import com.taostudio.tapaccounting.capture.data.CaptureTypeRules
import com.taostudio.tapaccounting.capture.data.PaymentCapture
import com.taostudio.tapaccounting.capture.parse.CaptureRuleMatcher
import com.taostudio.tapaccounting.data.local.AppDatabase
import com.taostudio.tapaccounting.data.local.entity.Asset
import com.taostudio.tapaccounting.data.local.entity.Bill
import com.taostudio.tapaccounting.data.local.entity.ExternalImport
import com.taostudio.tapaccounting.logic.AssetNameResolver
import com.taostudio.tapaccounting.logic.BillMutationService
import com.taostudio.tapaccounting.logic.CategoryNameResolver
import com.taostudio.tapaccounting.logic.CategoryPathResolver
import com.taostudio.tapaccounting.logic.DuplicateCaptureException
import com.taostudio.tapaccounting.logic.PaymentGroups
import com.taostudio.tapaccounting.logic.RefundImportAction
import com.taostudio.tapaccounting.logic.RefundImportPolicy
import com.taostudio.tapaccounting.logic.SplitAmounts
import com.taostudio.tapaccounting.logic.SplitPreviewException
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream

/** 导入解析出真实资产后，对「原始渠道 → 资产」映射的处理动作。 */
internal enum class AssetMappingLearningAction { CREATE, KEEP, NONE }

/**
 * 保存/导入时资产映射学习决策（纯 Kotlin，便于 JVM 单测）：
 * - 只有入参是原始渠道名（与解析出的资产名不同）才值得学习；
 * - 通用词（银行卡/信用卡等）、已有正则规则、已有指向其它资产的人工规则都不覆盖；
 * - 已有同目标规则保持现状，不重复写。
 */
internal object AssetMappingLearning {
    fun decide(
        requestedName: String?,
        resolvedAssetName: String?,
        existingTarget: String?,
        existingIsRegex: Boolean,
        isGenericChannel: Boolean,
    ): AssetMappingLearningAction {
        val requested = requestedName?.trim().orEmpty()
        val resolved = resolvedAssetName?.trim().orEmpty()
        if (requested.isEmpty() || resolved.isEmpty()) return AssetMappingLearningAction.NONE
        // 已经是真实资产名（用户选择的或现有映射解析后的），不需要再学一条。
        if (requested.equals(resolved, ignoreCase = true)) return AssetMappingLearningAction.NONE
        if (isGenericChannel) return AssetMappingLearningAction.NONE
        if (existingIsRegex) return AssetMappingLearningAction.NONE
        if (existingTarget.isNullOrBlank()) return AssetMappingLearningAction.CREATE
        return if (existingTarget.trim().equals(resolved, ignoreCase = true)) {
            AssetMappingLearningAction.KEEP
        } else {
            AssetMappingLearningAction.NONE
        }
    }
}

/**
 * 待记 → 账单的唯一写入/分类实现。
 *
 * [CaptureBridgeProvider]（插件调用）与 [OverlayPendingCaptureController]（悬浮窗批量入账）
 * 共用这一份逻辑，保证类型/退款/资产校验/幂等回执完全一致，不再各写一套。
 */
internal object CaptureImportService {

    /**
     * 批量导入；每条结果为 `{captureId, billId, status, error?}`。
     * 单条失败不影响其他条目。
     *
     * 若单条因为 `missing_category` 失败，且调用方带来了用户备注（[ImportBill.note]），
     * 只对这些条目做一次轻量智能归类，然后重试一次；归类仍失败就保留原错误。
     */
    suspend fun importBills(ctx: Context, array: JSONArray, requestId: String?): JSONObject {
        val db = AppDatabase.getDatabase(ctx)
        val results = JSONArray()
        var allOk = true
        val missingCategoryRetries = mutableListOf<ImportBill>()

        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index)
            val captureId = item?.optString("captureId", "").orEmpty().trim()
            val import = try {
                requireNotNull(item) { "bills[$index] 不是对象" }
                parseImportBill(item)
            } catch (t: Throwable) {
                allOk = false
                results.put(errorResult(captureId, t.message ?: t.javaClass.simpleName))
                continue
            }

            try {
                val created = importOne(ctx, db, import, requestId)
                results.put(successResult(created))
                if (created.third == ImportItemStatus.ERROR) allOk = false
            } catch (t: DuplicateCaptureException) {
                results.put(duplicateResult(t))
            } catch (t: Throwable) {
                if (t.message == "missing_category" && !import.note.isNullOrBlank()) {
                    missingCategoryRetries.add(import)
                } else {
                    allOk = false
                    results.put(errorResult(import.captureId, t.message ?: t.javaClass.simpleName))
                }
            }
        }

        if (missingCategoryRetries.isNotEmpty()) {
            allOk = try {
                retryMissingCategoriesWithAi(
                    ctx = ctx,
                    db = db,
                    imports = missingCategoryRetries,
                    requestId = requestId,
                    results = results,
                    allOk = allOk,
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (t: Throwable) {
                missingCategoryRetries.forEach {
                    results.put(errorResult(it.captureId, "missing_category"))
                }
                false
            }
        }

        // 入账成功的待记统一推进状态；悬浮窗批量入账时列表不会走生命周期，必须主动通知刷新。
        var createdCount = 0
        val recordedIds = buildList {
            for (i in 0 until results.length()) {
                val r = results.optJSONObject(i) ?: continue
                val status = r.optString("status")
                if (status == ImportItemStatus.CREATED || status == ImportItemStatus.DUPLICATE) {
                    r.optString("captureId").takeIf { it.isNotBlank() }?.let { add(it) }
                }
                if (status == ImportItemStatus.CREATED) createdCount++
            }
        }
        CaptureInboxEvents.markRecorded(db, recordedIds)
        // 自动记账入账（气泡「记这笔」、通知栏、待记页、悬浮窗批量）统一走这里；
        // 和手动记账共用「记账成功震动」开关，避免两套偏好。
        if (createdCount > 0 && Prefs.isSaveVibrateEnabled(ctx)) {
            Utils.vibrate(ctx, duration = 50L, reason = "capture-save", amplitude = 200)
        }

        return JSONObject()
            .put("ok", allOk)
            .put("requestId", requestId ?: JSONObject.NULL)
            .put("results", results)
    }

    /** `missing_category` 的唯一兜底：整批备注做一次轻量归类（相同备注合并），再逐条重试一次。 */
    private suspend fun retryMissingCategoriesWithAi(
        ctx: Context,
        db: AppDatabase,
        imports: List<ImportBill>,
        requestId: String?,
        results: JSONArray,
        allOk: Boolean,
    ): Boolean {
        val requests = JSONArray()
        imports.forEach { import ->
            requests.put(
                JSONObject()
                    .put("captureId", import.captureId)
                    .put("note", import.note?.trim().orEmpty())
                    .put("billType", import.type)
            )
        }
        val classified = try {
            classifyNotes(ctx, requests)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (t: Throwable) {
            null
        }
        if (classified == null || !classified.optBoolean("ok", false)) {
            imports.forEach { results.put(errorResult(it.captureId, "missing_category")) }
            return false
        }

        val byCaptureId = mutableMapOf<String, String>()
        val drafts = classified.optJSONArray("drafts") ?: JSONArray()
        for (i in 0 until drafts.length()) {
            val draft = drafts.optJSONObject(i) ?: continue
            val captureId = draft.optString("captureId", "").trim()
            val categoryName = draft.optString("categoryName", "").trim()
            if (captureId.isNotEmpty() && categoryName.isNotEmpty()) {
                byCaptureId[captureId] = categoryName
            }
        }

        var ok = allOk
        imports.forEach { import ->
            val categoryName = byCaptureId[import.captureId]
            if (categoryName.isNullOrBlank()) {
                ok = false
                results.put(errorResult(import.captureId, "missing_category"))
                return@forEach
            }
            try {
                val created = importOne(
                    ctx = ctx,
                    db = db,
                    import = import.copy(categoryId = null, categoryName = categoryName),
                    requestId = requestId,
                )
                results.put(successResult(created))
                if (created.third == ImportItemStatus.ERROR) ok = false
            } catch (t: DuplicateCaptureException) {
                results.put(duplicateResult(t))
            } catch (t: Throwable) {
                ok = false
                results.put(errorResult(import.captureId, t.message ?: t.javaClass.simpleName))
            }
        }
        return ok
    }

    private fun successResult(created: Triple<String, Long, String>): JSONObject = JSONObject()
        .put("captureId", created.first)
        .put("billId", created.second)
        .put("status", created.third)

    private fun duplicateResult(t: DuplicateCaptureException): JSONObject = JSONObject()
        .put("captureId", t.captureId)
        .put("billId", t.existingBillId)
        .put("status", ImportItemStatus.DUPLICATE)

    private fun errorResult(captureId: String, message: String): JSONObject = JSONObject()
        .put("captureId", captureId)
        .put("billId", JSONObject.NULL)
        .put("status", ImportItemStatus.ERROR)
        .put("error", message)

    /** 返回 captureId / billId / status。 */
    private suspend fun importOne(
        ctx: Context,
        db: AppDatabase,
        import: ImportBill,
        requestId: String?,
    ): Triple<String, Long, String> {
        val existing = db.externalImportDao().getByCaptureId(import.captureId)
        if (existing != null && db.billDao().getBillById(existing.billId) != null) {
            return Triple(import.captureId, existing.billId, ImportItemStatus.DUPLICATE)
        }
        if (existing != null) {
            // 账单已被删除：回执失效，允许重新导入。
            db.externalImportDao().deleteByCaptureId(import.captureId)
        }

        val type = when (import.type) {
            Bill.TYPE_REPAYMENT -> Bill.TYPE_TRANSFER
            else -> import.type
        }
        val subType = when {
            import.type == Bill.TYPE_REPAYMENT -> Bill.SUBTYPE_REPAYMENT
            import.subType == Bill.SUBTYPE_REFUND -> Bill.SUBTYPE_REFUND
            else -> import.subType
        }
        require(type in setOf(Bill.TYPE_EXPENSE, Bill.TYPE_INCOME, Bill.TYPE_TRANSFER)) {
            "unsupported bill type: ${import.type}"
        }

        if (subType == Bill.SUBTYPE_REFUND || import.needsRefundLink) {
            when (
                RefundImportPolicy.decide(
                    isRefund = subType == Bill.SUBTYPE_REFUND,
                    needsRefundLink = import.needsRefundLink,
                    relatedBillId = import.relatedBillId,
                    asNormalIncome = import.asNormalIncome,
                )
            ) {
                RefundImportAction.LINKED_REFUND -> {
                    tryLinkedRefund(db, import, requestId)?.let { return it }
                    throw IllegalArgumentException("needs_refund_link")
                }

                RefundImportAction.AS_NORMAL_INCOME -> {
                    return importAsNormalBill(
                        ctx = ctx,
                        db = db,
                        import = import.copy(
                            type = Bill.TYPE_INCOME,
                            subType = Bill.SUBTYPE_NORMAL,
                            needsRefundLink = false,
                            asNormalIncome = true,
                        ),
                        type = Bill.TYPE_INCOME,
                        subType = Bill.SUBTYPE_NORMAL,
                        requestId = requestId,
                    )
                }

                RefundImportAction.NEEDS_REFUND_LINK ->
                    throw IllegalArgumentException("needs_refund_link")

                RefundImportAction.NORMAL -> Unit
            }
        }

        return importAsNormalBill(ctx, db, import, type, subType, requestId)
    }

    private suspend fun importAsNormalBill(
        ctx: Context,
        db: AppDatabase,
        import: ImportBill,
        type: Int,
        subType: Int,
        requestId: String?,
    ): Triple<String, Long, String> {
        val asset = resolveAsset(db, import.assetId, import.assetName)
        val toAsset = resolveAsset(db, import.toAssetId, import.toAssetName)
        if (type == Bill.TYPE_TRANSFER) {
            require(Prefs.isAssetFeatureEnabled(ctx)) { "asset_feature_disabled" }
            requireNotNull(asset) { "missing_asset" }
            requireNotNull(toAsset) { "missing_to_asset" }
            require(asset.id != toAsset.id) { "same_asset" }
        } else if (type in setOf(Bill.TYPE_EXPENSE, Bill.TYPE_INCOME) && Prefs.isAssetFeatureEnabled(ctx)) {
            requireNotNull(asset) { "missing_asset" }
        }
        // 币种不一致直接拒绝，不猜汇率；资产为 null 时不校验（转账已在上面走 missing_asset/missing_to_asset）。
        val billCurrency = import.currency.trim().ifBlank { "CNY" }
        if (type == Bill.TYPE_TRANSFER) {
            if (asset != null && toAsset != null) {
                validateCurrencyMatch(billCurrency, asset.currency, toAsset.currency)?.let {
                    throw IllegalArgumentException(it)
                }
            }
        } else if (asset != null) {
            validateCurrencyMatch(billCurrency, asset.currency)?.let {
                throw IllegalArgumentException(it)
            }
        }

        val allCategories = db.categoryDao().getAllCategoriesList()
        // 普通收入/支出都必须显式定分类：缺分类抛 missing_category 让调用方弹选择器，
        // 不再兜底「其他/其它/第一个收入分类/退款」（退款走 saveRefundBill 继承原分类，不走这里）。
        // AS_NORMAL_INCOME（asNormalIncome=true）也共用本校验，不单独豁免。
        val resolvedCategory = resolveImportCategory(
            allCategories,
            import.categoryId,
            import.categoryName,
            type,
        )
        if (type in setOf(Bill.TYPE_EXPENSE, Bill.TYPE_INCOME)) {
            // 分类对不上时宁可报错让用户改，也不写一笔“空分类”的账进统计。
            requireNotNull(resolvedCategory) {
                if (import.categoryName.isNullOrBlank()) "missing_category"
                else "category_not_found:${import.categoryName}"
            }
        }
        val categoryName = when {
            type == Bill.TYPE_TRANSFER && subType == Bill.SUBTYPE_REPAYMENT ->
                "还款到${toAsset?.name.orEmpty()}"
            type == Bill.TYPE_TRANSFER -> "转账到${toAsset?.name.orEmpty()}"
            // 存完整展示路径（「宠物 - 药品」），否则后续任何按名字反查都会丢掉父级。
            else -> resolvedCategory?.let { CategoryPathResolver.displayPath(allCategories, it) }.orEmpty()
        }

        val effectiveFeeCents = when {
            import.feeCents > 0L -> import.feeCents
            type == Bill.TYPE_TRANSFER -> {
                val cap = db.paymentCaptureDao().findById(import.captureId)
                val parentFee = cap?.let {
                    com.taostudio.tapaccounting.capture.parse.AutoAccountingRuleEngine.extractFeeCents(it)
                } ?: 0L
                if (parentFee > 0L) {
                    parentFee
                } else {
                    db.paymentCaptureDao().listMergedChildren(import.captureId)
                        .firstNotNullOfOrNull { child ->
                            com.taostudio.tapaccounting.capture.parse.AutoAccountingRuleEngine
                                .extractFeeCents(child)
                                .takeIf { it > 0L }
                        } ?: 0L
                }
            }
            else -> 0L
        }

        val bill = Bill(
            type = type,
            subType = subType,
            amount = import.amountCents / 100.0,
            originalAmount = import.amountCents / 100.0,
            currency = billCurrency,
            exchangeRate = 1.0,
            categoryId = resolvedCategory?.id,
            categoryName = categoryName,
            accountId = asset?.id,
            accountName = asset?.name.orEmpty(),
            toAccountId = toAsset?.id,
            toAccountName = toAsset?.name.orEmpty(),
            time = normalizeMillis(import.paidAt),
            remark = import.remarks,
            fee = effectiveFeeCents / 100.0,
            bookName = BookAccountManager.resolveImportBook(
                ctx,
                import.bookName,
                preferDefaultBook = CaptureTypeRules.isRepayment(type, subType),
            ),
            relatedBillId = import.relatedBillId,
            excludeFromStats = import.excludeFromStats,
        )

        val saved = BillMutationService.insertBillAndApplyImpact(
            db = db,
            bill = bill,
            applyAssetImpact = true,
            captureId = import.captureId,
            requestId = requestId,
        )
        persistAssetMappingFromImport(
            db = db,
            captureId = import.captureId,
            requestedName = import.assetName,
            resolvedAsset = asset,
        )
        try {
            val capture = db.paymentCaptureDao().findById(import.captureId)
            val provSource = capture?.categorySource ?: com.taostudio.tapaccounting.data.local.entity.BillRuleProvenance.Source.MANUAL
            db.billRuleProvenanceDao().upsert(
                com.taostudio.tapaccounting.data.local.entity.BillRuleProvenance(
                    billId = saved.id,
                    captureId = import.captureId,
                    source = provSource,
                    ruleId = capture?.categoryRuleId,
                    keyword = null,
                )
            )
        } catch (_: Exception) {}
        runCatching {
            RuleLearningManager.schedule(ctx, import.captureId)
        }
        return Triple(import.captureId, saved.id, ImportItemStatus.CREATED)
    }

    private suspend fun tryLinkedRefund(
        db: AppDatabase,
        import: ImportBill,
        requestId: String?,
    ): Triple<String, Long, String>? {
        // 纯手动关联：没有 relatedBillId 就返回 null，由上层抛 needs_refund_link，不再自动猜。
        val original = import.relatedBillId?.let { relatedId ->
            db.billDao().getBillById(relatedId)
                ?: throw IllegalArgumentException("refund_source_not_found")
        } ?: return null
        require(original.type == Bill.TYPE_EXPENSE && original.subType != Bill.SUBTYPE_REFUND) {
            "refund_source_not_expense"
        }

        val amount = import.amountCents / 100.0
        // 退款落账账本：以调用方传入为准（用户最终选的账本），缺省回退原账单账本。
        val refundBook = import.bookName?.takeIf { it.isNotBlank() } ?: original.bookName
        // SCENE-19：若用户或抓取指定了有效入账资产（如购物返利退到微信零钱），优先进指定资产；否则回退原消费账户。
        val customAsset = runCatching { resolveAsset(db, import.assetId, import.assetName) }.getOrNull()
        val refund = Bill(
            type = Bill.TYPE_INCOME,
            subType = Bill.SUBTYPE_REFUND,
            amount = amount,
            originalAmount = amount,
            currency = original.currency,
            exchangeRate = original.exchangeRate,
            categoryId = original.categoryId,
            categoryName = "退款：${original.categoryName}",
            accountId = customAsset?.id ?: original.accountId,
            accountName = customAsset?.name ?: original.accountName,
            time = normalizeMillis(import.paidAt),
            remark = import.remarks,
            bookName = refundBook,
            relatedBillId = original.id,
            excludeFromStats = import.excludeFromStats,
        )
        // 退款账单、待记关联与入账回执必须在同一事务里：并发/重试时如果回执已被别人写入，
        // 必须把本次刚写的退款账单一起回滚，否则会留下两笔退款收入。
        val saved = db.withTransaction {
            val savedRefund = BillMutationService.saveRefundBill(
                db = db,
                originalBill = original,
                refundBill = refund,
                targetBookName = refundBook,
            )
            runCatching {
                val now = System.currentTimeMillis()
                db.paymentCaptureDao().updateRefundSourceBillId(
                    id = import.captureId,
                    billId = original.id,
                    needsLink = false,
                    updatedAt = now,
                )
                refund.accountName.takeIf { it.isNotBlank() }?.let { refundAsset ->
                    db.paymentCaptureDao().updateAssetName(
                        id = import.captureId,
                        assetName = refundAsset,
                        updatedAt = now,
                    )
                }
            }

            val inserted = db.externalImportDao().insertIgnore(
                ExternalImport(
                    captureId = import.captureId,
                    billId = savedRefund.id,
                    requestId = requestId,
                    createdAt = System.currentTimeMillis(),
                )
            )
            if (inserted == -1L) {
                val existing = db.externalImportDao().getByCaptureId(import.captureId)
                throw DuplicateCaptureException(
                    import.captureId,
                    existing?.billId ?: savedRefund.id,
                )
            }
            savedRefund
        }
        return Triple(import.captureId, saved.id, ImportItemStatus.CREATED)
    }

    private suspend fun resolveAsset(
        db: AppDatabase,
        id: Long?,
        name: String?
    ): Asset? {
        if (id != null && id > 0L) {
            return db.assetDao().getAssetById(id)
                ?: throw IllegalArgumentException("asset_not_found:$id")
        }
        val trimmed = name?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        return AssetNameResolver.resolve(db.assetDao().getAllAssetsList(), trimmed)
            ?: throw IllegalArgumentException("asset_not_found:$trimmed")
    }

    /**
     * 导入成功后把「实际使用的资产」沉淀回待记与映射表：
     * - 待记的 assetName 始终同步为账单真正使用的资产；
     * - 入参是原始渠道名（如“中国农业银行借记卡(3077)”）时补一条精确映射，
     *   下一次同渠道待记入库即可直接命中；
     * - 已有用户规则（正则或指向其它资产）不覆盖，避免把人工配置改坏。
     */
    private suspend fun persistAssetMappingFromImport(
        db: AppDatabase,
        captureId: String,
        requestedName: String?,
        resolvedAsset: Asset?,
    ) {
        val asset = resolvedAsset ?: return
        val now = System.currentTimeMillis()
        runCatching {
            db.paymentCaptureDao().updateAssetName(captureId, asset.name, now)
        }
        val requested = requestedName?.trim().orEmpty()
        if (requested.isEmpty()) return
        // 入参已经是真实资产名（含归档资产）时不再学渠道映射，避免把资产名当渠道。
        val requestedIsAsset = runCatching {
            db.assetDao().getAssetByName(requested) != null
        }.getOrDefault(false)
        if (requestedIsAsset) return
        val pattern = CaptureRuleMatcher.normalizePaymentChannel(requested)
        if (pattern.isEmpty()) return
        val existing = runCatching {
            db.assetMappingDao().findByPattern(pattern)
                ?: db.assetMappingDao().findByPattern(requested)
        }.getOrNull()
        val action = AssetMappingLearning.decide(
            requestedName = requested,
            resolvedAssetName = asset.name,
            existingTarget = existing?.targetAssetName,
            existingIsRegex = existing?.isRegex == true,
            isGenericChannel = CaptureRuleMatcher.isGenericCardChannel(pattern),
        )
        if (action != AssetMappingLearningAction.CREATE) return
        runCatching {
            db.assetMappingDao().upsert(
                AssetMappingRule(
                    pattern = pattern,
                    targetAssetName = asset.name,
                    isRegex = false,
                    sort = 0,
                    enabled = true,
                    createdAt = now,
                )
            )
        }
    }

    /**
     * 普通收支的分类决议（纯函数，ID 优先）：只认显式 categoryId / categoryName，
     * 普通收入缺分类返回 null（调用方抛 `missing_category`），不再兜底「其他」等。
     * 转账不要求分类，返回 null。
     */
    fun resolveImportCategory(
        categories: List<com.taostudio.tapaccounting.data.local.entity.Category>,
        categoryId: Long?,
        categoryName: String?,
        type: Int,
    ): com.taostudio.tapaccounting.data.local.entity.Category? {
        if (type !in setOf(Bill.TYPE_EXPENSE, Bill.TYPE_INCOME)) return null
        return categoryId?.let { id -> categories.firstOrNull { it.id == id } }
            ?: CategoryNameResolver.resolve(categories, categoryName, type)
    }

    fun validateCurrencyMatch(
        billCurrency: String,
        sourceCurrency: String,
        targetCurrency: String? = null
    ): String? {
        val bill = billCurrency.trim().ifBlank { "CNY" }
        val source = sourceCurrency.trim().ifBlank { "CNY" }
        if (targetCurrency == null) {
            return if (bill.equals(source, ignoreCase = true)) null
            else "currency_mismatch:$bill:$source"
        }
        val target = targetCurrency.trim().ifBlank { "CNY" }
        val matchesSource = bill.equals(source, ignoreCase = true)
        val matchesTarget = bill.equals(target, ignoreCase = true)
        return if (matchesSource && matchesTarget) null
        else "currency_mismatch:$bill:$source:$target"
    }

    fun normalizeLegacyType(type: Int, subType: Int): Pair<Int, Int> {
        return if (type == Bill.TYPE_REPAYMENT) {
            Bill.TYPE_TRANSFER to Bill.SUBTYPE_REPAYMENT
        } else {
            type to subType
        }
    }

    fun parseImportBill(obj: JSONObject): ImportBill {
        val captureId = obj.optString("captureId", "").trim()
        require(captureId.isNotEmpty()) { "missing_captureId" }
        val amountCents = obj.optLong("amountCents", -1L)
        require(amountCents > 0L) { "invalid_amountCents" }
        val rawType = obj.optInt("type", Bill.TYPE_EXPENSE)
        val rawSubType = if (obj.has("subType")) {
            obj.optInt("subType", Bill.SUBTYPE_NORMAL)
        } else if (rawType == Bill.TYPE_REPAYMENT) {
            Bill.SUBTYPE_REPAYMENT
        } else {
            Bill.SUBTYPE_NORMAL
        }
        val (type, subType) = normalizeLegacyType(rawType, rawSubType)
        return ImportBill(
            captureId = captureId,
            type = type,
            subType = subType,
            needsRefundLink = obj.optBoolean(
                "needsRefundLink",
                subType == Bill.SUBTYPE_REFUND
            ),
            amountCents = amountCents,
            currency = obj.optString("currency", "CNY"),
            paidAt = normalizeMillis(obj.optLong("paidAt", System.currentTimeMillis())),
            assetId = obj.longOrNull("assetId"),
            assetName = obj.optString("assetName", "").takeIf { it.isNotBlank() },
            toAssetId = obj.longOrNull("toAssetId"),
            toAssetName = obj.optString("toAssetName", "").takeIf { it.isNotBlank() },
            categoryId = obj.longOrNull("categoryId"),
            categoryName = obj.optString("categoryName", "").takeIf { it.isNotBlank() },
            remarks = obj.optString("remarks", ""),
            note = obj.optString("note", "").takeIf { it.isNotBlank() },
            bookName = obj.optString("bookName", "").takeIf { it.isNotBlank() },
            feeCents = obj.optLong("feeCents", 0L),
            relatedBillId = obj.longOrNull("relatedBillId")
                ?: obj.longOrNull("refundSourceBillId"),
            asNormalIncome = obj.optBoolean("asNormalIncome", false),
            excludeFromStats = obj.optBoolean("excludeFromStats", false),
        )
    }

    // ---------------- 文字拆分记账 ----------------

    /**
     * 把一条待记转成 [importBills] 的入账载荷（通知栏「✓ 记这笔」等无需悬浮窗的入口共用）。
     *
     * 金额/币种/时间/账本/备注/资产全部带上；退款带 `relatedBillId` 与 `refundSourceBillId`，
     * 转账带 `toAssetName`。字段与插件侧 `CaptureBridgeClient.importBills` 保持一致。
     */
    fun captureImportPayload(capture: PaymentCapture): JSONObject {
        val feeCents = com.taostudio.tapaccounting.capture.parse.AutoAccountingRuleEngine.extractFeeCents(capture)
        val payload = JSONObject()
            .put("captureId", capture.id)
            .put("type", capture.billType ?: LocalBillType.TYPE_EXPENSE)
            .put("subType", capture.subType ?: LocalBillType.SUBTYPE_NORMAL)
            .put("needsRefundLink", capture.needsRefundLink)
            .put("amountCents", capture.amountCents ?: 0L)
            .put("currency", capture.currency)
            .put("paidAt", capture.paidAt)
            .put("remarks", capture.note?.takeIf { it.isNotBlank() }.orEmpty())
            .put("excludeFromStats", capture.excludeFromStats)
            .put("feeCents", feeCents)
        capture.assetId?.takeIf { it > 0L }?.let { payload.put("assetId", it) }
        (capture.assetName ?: capture.paymentMethodRaw)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let { payload.put("assetName", it) }
        capture.toAssetName?.trim()?.takeIf { it.isNotEmpty() }?.let { payload.put("toAssetName", it) }
        capture.categoryName?.trim()?.takeIf { it.isNotEmpty() }?.let { payload.put("categoryName", it) }
        capture.note?.takeIf { it.isNotBlank() }?.let { payload.put("note", it) }
        capture.bookName?.trim()?.takeIf { it.isNotEmpty() }?.let { payload.put("bookName", it) }
        capture.refundSourceBillId?.takeIf { it > 0L }?.let {
            payload.put("relatedBillId", it)
            payload.put("refundSourceBillId", it)
        }
        return payload
    }

    /**
     * 只让 AI 按备注拆条目和金额；每个条目的分类由插件先跑本地规则、再用
     * [classifyNotes] 兜底。这里不决定“要不要拆”，也不写任何账单。
     *
     * 返回 `{ok, items:[{name, amountCents, inferred}], sumCents, diffCents,
     * totalCents, fallbackCategoryName}`；失败返回明确错误码。
     */
    suspend fun previewSplit(ctx: Context, payload: JSONObject): JSONObject {
        val note = payload.optString("note", "").trim()
        val totalCents = payload.optLong("totalCents", -1L)
        val billType = payload.optInt("billType", Bill.TYPE_EXPENSE)
        if (note.isEmpty()) {
            return errorJson("split_empty", "备注为空，请先写「苹果30 雪梨40」")
        }
        if (totalCents <= 0L) {
            return errorJson("invalid_total", "付款金额无效，无法拆分")
        }
        if (billType != Bill.TYPE_EXPENSE && billType != Bill.TYPE_INCOME) {
            return errorJson("split_unsupported_type", "转账/还款/退款不支持文字拆分")
        }

        val rawItems = try {
            AIService.splitNoteItems(
                ctx = ctx,
                note = note,
                totalCents = totalCents,
                billType = billType,
            )
        } catch (t: SplitPreviewException) {
            return errorJson(t.code, t.message.orEmpty())
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (t: Throwable) {
            return errorJson("split_ai_failed", t.message ?: "AI 拆分失败，请改备注")
        }

        return when (
            val outcome = SplitAmounts.validate(
                totalCents = totalCents,
                rawItems = rawItems,
                allowExceedsTotal = true,
                allowUnresolvedAmounts = true,
            )
        ) {
            is SplitAmounts.Outcome.Ok -> {
                val db = AppDatabase.getDatabase(ctx)
                val fallbackCategory = resolveFallbackCategory(db, billType)
                val items = JSONArray()
                outcome.items.forEach { item ->
                    val resolvedCat = if (item.amountCents > 0L) {
                        runCatching {
                            com.taostudio.tapaccounting.capture.parse.CaptureRuleMatcher.resolveNoteCategory(ctx, item.name)
                        }.getOrNull()?.takeIf { it.isNotBlank() }
                            ?: fallbackCategory
                    } else {
                        null
                    }
                    items.put(
                        JSONObject()
                            .put("name", item.name)
                            .put("amountCents", item.amountCents)
                            .put("inferred", item.inferred)
                            .putOpt("categoryName", resolvedCat)
                    )
                }
                val canDegrade = outcome.items.size == 1 && outcome.items[0].amountCents == totalCents
                JSONObject()
                    .put("ok", true)
                    .put("items", items)
                    .put("sumCents", outcome.sumCents)
                    .put("diffCents", outcome.diffCents)
                    .put("totalCents", totalCents)
                    .put("fallbackCategoryName", fallbackCategory ?: JSONObject.NULL)
                    .put("canDegradeToSingle", canDegrade)
            }

            is SplitAmounts.Outcome.Error -> errorJson(outcome.code, outcome.message)
        }
    }

    /**
     * 图片拆分记账预览：从 PFD 读取图片，在后台调用多模态模型识图并分类。
     */
    suspend fun previewImageSplit(
        ctx: Context,
        pfd: ParcelFileDescriptor?,
        mime: String,
        payload: JSONObject,
    ): JSONObject = previewImageSplit(ctx, listOfNotNull(pfd), mime, payload)

    suspend fun previewImageSplit(
        ctx: Context,
        pfds: List<ParcelFileDescriptor>,
        mime: String,
        payload: JSONObject,
    ): JSONObject {
        if (pfds.isEmpty()) {
            return errorJson("missing_image", "缺少图片数据，请重新选择图片")
        }
        val totalCents = payload.optLong("totalCents", -1L)
        val billType = payload.optInt("billType", Bill.TYPE_EXPENSE)
        if (totalCents <= 0L) {
            return errorJson("invalid_total", "付款金额无效，无法拆分")
        }
        if (billType != Bill.TYPE_EXPENSE && billType != Bill.TYPE_INCOME) {
            return errorJson("split_unsupported_type", "转账/还款/退款不支持图片拆分")
        }

        val db = AppDatabase.getDatabase(ctx)
        val allCategories = db.categoryDao().getAllCategoriesList()

        val images = mutableListOf<Pair<String, String>>()
        try {
            pfds.forEach { pfd ->
                val tempFile = File.createTempFile("split_img_pfd_", ".tmp", ctx.cacheDir)
                try {
                    FileInputStream(pfd.fileDescriptor).use { input ->
                        tempFile.outputStream().use { output -> input.copyTo(output) }
                    }
                    val compressed = AiImageCompressor.compressInPlace(tempFile)
                    val bytes = tempFile.readBytes()
                    if (bytes.isEmpty()) {
                        return errorJson("image_read_failed", "图片读取失败，请重新选择")
                    }
                    val actualMime = if (compressed) AiImageCompressor.JPEG_MIME else mime
                    images.add(Base64.encodeToString(bytes, Base64.NO_WRAP) to actualMime)
                } finally {
                    tempFile.delete()
                }
            }
        } catch (t: Throwable) {
            return errorJson("image_read_failed", "图片读取处理异常：${t.message}")
        } finally {
            pfds.forEach { runCatching { it.close() } }
        }

        val rawItems = try {
            AIService.splitImageItemsMulti(
                ctx = ctx,
                images = images,
                totalCents = totalCents,
                billType = billType,
                categories = allCategories,
            )
        } catch (t: SplitPreviewException) {
            return errorJson(t.code, t.message.orEmpty())
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (t: Throwable) {
            return errorJson("split_ai_failed", t.message ?: "AI 识图拆分失败，请改用清晰图片")
        }

        val splitAmountsItems = rawItems.map { SplitAmounts.RawItem(it.name, it.amountCents) }
        return when (
            val outcome = SplitAmounts.validate(
                totalCents = totalCents,
                rawItems = splitAmountsItems,
                allowExceedsTotal = true,
                allowUnresolvedAmounts = true,
            )
        ) {
            is SplitAmounts.Outcome.Ok -> {
                val items = JSONArray()
                outcome.items.forEachIndexed { index, item ->
                    val resolvedCat = if (item.amountCents > 0L) {
                        rawItems.getOrNull(index)?.category?.let { catName ->
                            CategoryNameResolver.resolve(allCategories, catName, billType)?.name ?: catName
                        }
                    } else {
                        null
                    }
                    items.put(
                        JSONObject()
                            .put("name", item.name)
                            .put("amountCents", item.amountCents)
                            .put("inferred", item.inferred)
                            .putOpt("categoryName", resolvedCat)
                    )
                }
                val fallbackCategory = resolveFallbackCategory(db, billType)
                JSONObject()
                    .put("ok", true)
                    .put("items", items)
                    .put("sumCents", outcome.sumCents)
                    .put("diffCents", outcome.diffCents)
                    .put("totalCents", totalCents)
                    .put("fallbackCategoryName", fallbackCategory ?: JSONObject.NULL)
            }

            is SplitAmounts.Outcome.Error -> errorJson(outcome.code, outcome.message)
        }
    }

    private suspend fun resolveFallbackCategory(db: AppDatabase, billType: Int): String? {
        val categories = db.categoryDao().getAllCategoriesList()
        return CategoryNameResolver.resolve(categories, "其他", billType)?.name
            ?: CategoryNameResolver.resolve(categories, "其它", billType)?.name
    }

    /** 图片记账补差额用：与文字拆分相同的“其他”兜底分类。 */
    suspend fun resolveFallbackCategoryName(ctx: Context, billType: Int): String? =
        resolveFallbackCategory(AppDatabase.getDatabase(ctx), billType)

    private data class GroupItem(
        val name: String,
        val amountCents: Long,
        val categoryName: String?,
    )

    private data class GroupImportOutcome(
        val duplicate: Boolean,
        val paymentGroupId: String?,
        val billIds: List<Long>,
    )

    /**
     * 拆分入账：N 条账单同一 paymentGroupId，一条 captureId 回执。
     *
     * 整个写入在 [androidx.room.withTransaction] 内完成；重复 captureId 直接回
     * duplicate，不重复建单。广播在事务提交后补一次，供插件加速对账。
     */
    suspend fun importBillGroup(
        ctx: Context,
        payload: JSONObject,
        requestId: String?,
    ): JSONObject {
        val captureId = payload.optString("captureId", "").trim()
        if (captureId.isEmpty()) return errorJson("missing_captureId", "缺少 captureId")

        val type = payload.optInt("type", Bill.TYPE_EXPENSE)
        val subType = payload.optInt("subType", Bill.SUBTYPE_NORMAL)
        val needsRefundLink = payload.optBoolean("needsRefundLink", false)
        if (type != Bill.TYPE_EXPENSE && type != Bill.TYPE_INCOME) {
            return errorJson("split_unsupported_type", "转账/还款/退款不支持文字拆分")
        }
        if (subType != Bill.SUBTYPE_NORMAL || needsRefundLink) {
            return errorJson("split_unsupported_type", "退款/还款账单不支持文字拆分")
        }

        val itemArray = payload.optJSONArray("items")
            ?: return errorJson("split_empty", "缺少拆分条目")
        val items = buildList {
            for (i in 0 until itemArray.length()) {
                val obj = itemArray.optJSONObject(i) ?: continue
                val name = obj.optString("name", "").trim()
                val amountCents = obj.optLong("amountCents", -1L)
                val categoryName = obj.optString("categoryName", "")
                    .trim()
                    .takeIf { it.isNotEmpty() }
                if (name.isEmpty()) return errorJson("split_item_name_missing", "有条目缺少名称")
                if (amountCents <= 0L) return errorJson("split_amount_invalid", "有条目金额无效")
                if (categoryName.isNullOrEmpty()) {
                    return errorJson("missing_category", "「$name」缺少分类")
                }
                add(GroupItem(name = name, amountCents = amountCents, categoryName = categoryName))
            }
        }
        if (items.isEmpty()) return errorJson("split_empty", "缺少拆分条目")

        val sumCents = items.sumOf { it.amountCents }
        val db = AppDatabase.getDatabase(ctx)
        val capture = db.paymentCaptureDao().findById(captureId)
        val expectedTotal = if (payload.has("totalCents")) {
            payload.optLong("totalCents")
        } else {
            capture?.amountCents ?: sumCents
        }
        if (expectedTotal != sumCents) {
            return errorJson(
                "split_total_mismatch",
                "拆分合计与付款不一致，请重新确认",
            )
        }
        val paidAt = normalizeMillis(payload.optLong("paidAt", System.currentTimeMillis()))
        val currency = payload.optString("currency", "CNY").trim().ifBlank { "CNY" }
        val assetId = payload.longOrNull("assetId")
        val assetName = payload.optString("assetName", "")
            .takeUnless { it.isBlank() || it == "null" }
        val bookName = BookAccountManager.resolveImportBook(
            ctx,
            payload.optString("bookName", "").takeUnless { it.isBlank() || it == "null" },
        )
        val excludeFromStats = payload.optBoolean("excludeFromStats", false)

        val outcome = try {
            db.withTransaction {
                val existing = db.externalImportDao().getByCaptureId(captureId)
                if (existing != null) {
                    val existingBill = db.billDao().getBillById(existing.billId)
                    if (existingBill != null) {
                        return@withTransaction GroupImportOutcome(
                            duplicate = true,
                            paymentGroupId = existing.paymentGroupId,
                            billIds = listOf(existing.billId),
                        )
                    }
                    // 首条账单已被删除：回执失效，允许这次重新入账。
                    db.externalImportDao().deleteByCaptureId(captureId)
                }

                val asset = resolveAsset(db, assetId, assetName)
                if (Prefs.isAssetFeatureEnabled(ctx)) {
                    requireNotNull(asset) { "missing_asset" }
                }
                if (asset != null) {
                    validateCurrencyMatch(currency, asset.currency)?.let {
                        throw IllegalArgumentException(it)
                    }
                }
                persistAssetMappingFromImport(
                    db = db,
                    captureId = captureId,
                    requestedName = assetName,
                    resolvedAsset = asset,
                )
                val categories = db.categoryDao().getAllCategoriesList()
                val groupId = PaymentGroups.newGroupId()
                val billIds = ArrayList<Long>(items.size)
                items.forEach { item ->
                    val category = CategoryNameResolver.resolve(categories, item.categoryName, type)
                        ?: throw IllegalArgumentException("category_not_found:${item.categoryName}")
                    val amount = item.amountCents / 100.0
                    val bill = Bill(
                        type = type,
                        subType = Bill.SUBTYPE_NORMAL,
                        amount = amount,
                        originalAmount = amount,
                        currency = currency,
                        exchangeRate = 1.0,
                        categoryId = category.id,
                        categoryName = CategoryPathResolver.displayPath(categories, category),
                        accountId = asset?.id,
                        accountName = asset?.name.orEmpty(),
                        time = paidAt,
                        remark = item.name,
                        bookName = bookName,
                        paymentGroupId = groupId,
                        excludeFromStats = excludeFromStats,
                    )
                    val saved = BillMutationService.insertBillWithinActiveTransaction(
                        db = db,
                        bill = bill,
                        applyAssetImpact = true,
                        captureId = null,
                        requestId = requestId,
                    )
                    billIds.add(saved.id)
                    try {
                        db.billRuleProvenanceDao().upsert(
                            com.taostudio.tapaccounting.data.local.entity.BillRuleProvenance(
                                billId = saved.id,
                                captureId = captureId,
                                source = com.taostudio.tapaccounting.data.local.entity.BillRuleProvenance.Source.AI,
                                ruleId = null,
                                keyword = null,
                            )
                        )
                    } catch (_: Exception) {}
                }

                val inserted = db.externalImportDao().insertIgnore(
                    ExternalImport(
                        captureId = captureId,
                        billId = billIds.first(),
                        requestId = requestId,
                        paymentGroupId = groupId,
                        createdAt = System.currentTimeMillis(),
                    )
                )
                if (inserted == -1L) {
                    val existing = db.externalImportDao().getByCaptureId(captureId)
                    throw DuplicateCaptureException(captureId, existing?.billId ?: billIds.first())
                }
                GroupImportOutcome(
                    duplicate = false,
                    paymentGroupId = groupId,
                    billIds = billIds,
                )
            }
        } catch (t: DuplicateCaptureException) {
            val existing = db.externalImportDao().getByCaptureId(t.captureId)
            return JSONObject()
                .put("ok", true)
                .put("duplicate", true)
                .put("captureId", t.captureId)
                .put("paymentGroupId", existing?.paymentGroupId ?: JSONObject.NULL)
                .put("billIds", JSONArray().put(existing?.billId ?: t.existingBillId))
                .put("count", 1)
        } catch (t: IllegalArgumentException) {
            val message = t.message.orEmpty().ifBlank { "invalid_bill_group" }
            val code = when {
                message.startsWith("category_not_found:") -> "category_not_found"
                message.startsWith("asset_not_found:") -> "asset_not_found"
                message == "missing_asset" -> "missing_asset"
                message == "missing_category" -> "missing_category"
                message.startsWith("currency_mismatch") -> "currency_mismatch"
                else -> message
            }
            return errorJson(code, message)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (t: Throwable) {
            return errorJson("import_failed", t.message ?: t.javaClass.simpleName)
        }

        if (!outcome.duplicate) {
            db.billDao().getBillById(outcome.billIds.firstOrNull() ?: -1L)?.let { bill ->
                BillMutationService.notifyBillCreated(bill, captureId)
            }
            // 标记 splitRequested，确保排除单条规则学习
            runCatching {
                db.paymentCaptureDao().updateSplitRequested(captureId, true, System.currentTimeMillis())
            }
            // 拆分成组入账成功后，调用 RuleLearningManager.scheduleSplit 批量规则学习
            runCatching {
                val entries = items.map { item ->
                    RuleLearningManager.RuleLearnEntry(
                        note = item.name,
                        categoryName = item.categoryName.orEmpty(),
                        billType = type,
                    )
                }
                RuleLearningManager.scheduleSplit(ctx, captureId, entries)
            }
        }
        // 拆分入账同样要把待记推进到 RECORDED，并通知收件箱刷新（悬浮窗后面可能正开着列表）。
        CaptureInboxEvents.markRecorded(db, captureId)
        if (!outcome.duplicate && Prefs.isSaveVibrateEnabled(ctx)) {
            Utils.vibrate(ctx, duration = 50L, reason = "capture-save-split", amplitude = 200)
        }
        val billIds = JSONArray()
        outcome.billIds.forEach { billIds.put(it) }
        return JSONObject()
            .put("ok", true)
            .put("duplicate", outcome.duplicate)
            .put("captureId", captureId)
            .put("paymentGroupId", outcome.paymentGroupId ?: JSONObject.NULL)
            .put("billIds", billIds)
            .put("count", outcome.billIds.size)
    }

    // ---------------- 轻量智能归类 ----------------

    private data class NoteClassifyItem(
        val captureId: String,
        val note: String,
        val billType: Int,
    )

    /**
     * 批量备注 → 批量分类。只把 `captureId / note / billType` 交给 AI 分类器，
     * 不传金额、时间、资产、商户；返回 `{ok, drafts:[{captureId, categoryName?}]}`。
     *
     * 逐条独立失败：某条没备注、AI 判断不了或返回分类不在候选内，该条 categoryName 为空，
     * 不影响其他条。请求按账单类型合并（支出/收入各至多一次），不会变成 N 次整笔记账分析。
     */
    suspend fun classifyNotes(ctx: Context, array: JSONArray): JSONObject {
        val drafts = JSONArray()
        if (array.length() == 0) {
            return JSONObject().put("ok", true).put("drafts", drafts)
        }
        if (Prefs.getAiKey(ctx).isBlank()) {
            return errorJson("ai_not_configured", "请先在敲敲记账中配置 AI API Key")
        }

        val db = AppDatabase.getDatabase(ctx)
        val allCategories = db.categoryDao().getAllCategoriesList()

        val items = buildList {
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val captureId = obj.optString("captureId", "").trim()
                if (captureId.isEmpty()) continue
                add(
                    NoteClassifyItem(
                        captureId = captureId,
                        note = obj.optString("note", "").trim(),
                        billType = obj.optInt("billType", Bill.TYPE_EXPENSE),
                    )
                )
            }
        }

        // 按账单类型分组：支出/收入各一次轻量请求；同一备注在同组内只出现一次。
        val categoryByTypeNote = mutableMapOf<Pair<Int, String>, String?>()
        items
            .filter {
                it.note.isNotEmpty() &&
                    (it.billType == Bill.TYPE_EXPENSE || it.billType == Bill.TYPE_INCOME)
            }
            .groupBy { it.billType }
            .forEach { (billType, group) ->
                val notes = group.map { it.note }.distinct()
                val resolved = try {
                    AIService.classifyCategories(
                        ctx = ctx,
                        notes = notes,
                        billType = billType,
                        categories = allCategories,
                    )
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    emptyList()
                }
                notes.forEachIndexed { index, note ->
                    categoryByTypeNote[billType to note] = resolved.getOrNull(index)
                        ?.let { CategoryNameResolver.displayPath(allCategories, it) }
                }
            }

        items.forEach { item ->
            drafts.put(
                JSONObject().apply {
                    put("captureId", item.captureId)
                    putOpt("categoryName", categoryByTypeNote[item.billType to item.note])
                }
            )
        }
        return JSONObject().put("ok", true).put("drafts", drafts)
    }

    /**
     * 单条备注智能分类 helper。
     *
     * 成功返回规范后的分类展示名（如 "餐饮 - 午餐"）；
     * 失败 / 超时 / 未配置 key / AI 无法判断返回 null。
     */
    suspend fun classifySingleNote(
        ctx: Context,
        captureId: String,
        note: String,
        billType: Int
    ): String? {
        val clean = note.trim()
        if (clean.isEmpty()) return null
        val req = JSONArray().put(
            JSONObject()
                .put("captureId", captureId)
                .put("note", clean)
                .put("billType", billType)
        )
        val resp = try {
            classifyNotes(ctx, req)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            return null
        }
        if (!resp.optBoolean("ok", false)) return null
        val drafts = resp.optJSONArray("drafts") ?: return null
        val first = drafts.optJSONObject(0) ?: return null
        return first.optString("categoryName").takeIf { it.isNotBlank() }
    }

    // ---------------- 工具 ----------------

    fun normalizeMillis(value: Long): Long = when {
        value <= 0L -> System.currentTimeMillis()
        value < 10_000_000_000L -> value * 1000L
        else -> value
    }

    fun errorJson(error: String, message: String?): JSONObject = JSONObject()
        .put("ok", false)
        .put("error", error)
        .put("message", message.orEmpty())

    private fun JSONObject.longOrNull(key: String): Long? {
        if (!has(key) || isNull(key)) return null
        return when (val value = opt(key)) {
            is Number -> value.toLong()
            is String -> value.trim().toLongOrNull()
            else -> null
        }
    }
}
