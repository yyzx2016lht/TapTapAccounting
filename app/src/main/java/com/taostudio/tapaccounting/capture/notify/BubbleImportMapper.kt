package com.taostudio.tapaccounting.capture.notify

import com.taostudio.tapaccounting.capture.contract.ImportBill
import com.taostudio.tapaccounting.capture.contract.LocalBillType
import com.taostudio.tapaccounting.capture.data.PaymentCapture
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 气泡落账映射与错误文案的纯归口（纯 Kotlin/JVM，可直接单测）。
 *
 * 由 `CaptureBubbleManager` 抽取，字段映射与文案一字不差平移；
 * 需要 Android/DB 的部分（还款默认账本、手续费提取）由调用方先行解析后传入，
 * 本文件只做纯映射与纯文案。
 */
object BubbleImportMapper {

    /**
     * 落账预填 JSON（与原 `CaptureBubbleManager.buildPrefill` 一字对齐）。
     *
     * @param defaultBookForRepayment 还款待记在无账本时回退的默认账本；调用方仅在
     *   `CaptureTypeRules.isRepayment(billType, subType)` 为 true 时经由
     *   `BookAccountManager.getDefaultBook(context)` 解析传入（原样保留
     *   `getDefaultBook` 可能返回空串即照写入 `book_name` 的边界语义）。
     * @param feeCents 调用方经由 `AutoAccountingRuleEngine.extractFeeCents(item)` 预解析的手续费（分）。
     */
    fun buildPrefill(
        item: PaymentCapture,
        defaultBookForRepayment: String?,
        feeCents: Long,
    ): JSONObject {
        val timeFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
        return JSONObject().apply {
            put("type", item.billType ?: LocalBillType.TYPE_EXPENSE)
            put("subType", item.subType ?: LocalBillType.SUBTYPE_NORMAL)
            put("amount", (item.amountCents ?: 0L) / 100.0)
            put("currency", item.currency)
            (item.assetName ?: item.paymentMethodRaw)?.let { put("asset_name", it) }
            item.toAssetName?.let { put("to_asset_name", it) }
            item.categoryName?.let { put("category_name", it) }
            put("time", timeFormat.format(Date(item.paidAt)))
            put("remarks", item.note?.takeIf { it.isNotBlank() } ?: "")
            val prefillBook = item.bookName?.takeIf { it.isNotBlank() }
                ?: defaultBookForRepayment
            prefillBook?.let { put("book_name", it) }
            put("exclude_from_stats", item.excludeFromStats)
            if (feeCents > 0L) {
                put("fee", feeCents / 100.0)
            }
            if (item.subType == LocalBillType.SUBTYPE_REFUND || item.needsRefundLink) {
                put("refund_mode", true)
            }
            item.refundSourceBillId?.takeIf { it > 0L }?.let {
                put("refund_source_bill_id", it)
                put("relatedBillId", it)
            }
        }
    }

    /**
     * 待记转导入账单（与原 `CaptureBubbleManager.toImportBill` 一字对齐；
     * SL-05 已修复：`relatedBillId` 仅在 `refundSourceBillId > 0L` 时写入，
     * 与 `buildPrefill` 的 `takeIf { it > 0L }` 口径一致）。
     *
     * @param asNormalIncome 用户显式选择「按普通收入记」时才为 true；
     *   调用方（`importAsNormalIncome`）在归一化为普通收入后以
     *   `copy(asNormalIncome = true)` 显式降级，禁止静默混用。
     */
    fun toImportBill(
        item: PaymentCapture,
        feeCents: Long,
        asNormalIncome: Boolean = false,
    ): ImportBill = ImportBill(
        captureId = item.id,
        type = item.billType ?: LocalBillType.TYPE_EXPENSE,
        subType = item.subType ?: LocalBillType.SUBTYPE_NORMAL,
        needsRefundLink = item.needsRefundLink,
        amountCents = item.amountCents ?: 0L,
        feeCents = feeCents,
        currency = item.currency,
        paidAt = item.paidAt,
        assetName = item.assetName ?: item.paymentMethodRaw,
        toAssetName = item.toAssetName,
        categoryName = item.categoryName,
        remarks = item.note?.takeIf { it.isNotBlank() }.orEmpty(),
        note = item.note,
        bookName = item.bookName,
        relatedBillId = item.refundSourceBillId?.takeIf { it > 0L },
        asNormalIncome = asNormalIncome,
        excludeFromStats = item.excludeFromStats,
    )

    /** 文字/图片拆分失败文案（与原 `humanizeSplitError` 一字对齐）。 */
    fun humanizeSplitError(rawError: String?, rawMessage: String?): String {
        val code = rawError?.trim().orEmpty()
        val message = rawMessage?.trim().orEmpty()
        return when {
            code == "split_empty" -> message.ifEmpty {
                "没从备注里拆出条目，请补充明细和金额"
            }
            code == "split_total_exceeds" -> message.ifEmpty { "明细合计超过付款，请改备注" }
            code == "split_amount_missing" -> message.ifEmpty { "有多项缺金额，请补金额或改备注" }
            code == "split_amount_invalid" -> message.ifEmpty { "有条目金额无效，请改备注" }
            code == "split_total_mismatch" -> message.ifEmpty { "拆分合计与付款不一致，请重新确认" }
            code == "split_unsupported_type" -> message.ifEmpty { "转账/还款/退款不支持文字拆分" }
            code == "ai_not_configured" -> message.ifEmpty { "请先在敲敲记账中配置 AI API Key" }
            code == "ai_timeout" -> message.ifEmpty { "AI 拆分超时，请重试或改备注" }
            code == "split_ai_failed" -> message.ifEmpty { "AI 拆分失败，请检查 AI 设置或改备注" }
            code == "bridge_unavailable" -> "暂时无法写入账单，已保留在待记"
            code == "missing_category" -> message.ifEmpty { "有条目缺少分类，请改备注或配置 AI/规则" }
            code == "category_not_found" || code.startsWith("category_not_found:") -> {
                // SL-03 已修复：精确码（无冒号后缀）不回显原始码；仅当 code/message
                // 携带 `category_not_found:<name>` 前缀时才提取 <name>。
                val fromCode = code.takeIf { it.startsWith("category_not_found:") }
                    ?.removePrefix("category_not_found:").orEmpty()
                val fromMessage = message.takeIf { it.startsWith("category_not_found:") }
                    ?.removePrefix("category_not_found:").orEmpty()
                val name = fromCode.ifBlank { fromMessage }
                if (name.isNotBlank()) {
                    "敲敲记账中不存在分类「$name」，请改备注或先建分类"
                } else {
                    "敲敲记账中没有对应分类，请改备注或先建分类"
                }
            }
            code == "asset_not_found" || code.startsWith("asset_not_found:") -> {
                // SL-03 已修复：同上，精确码走通用文案，仅前缀携带时提取 <name>。
                val fromCode = code.takeIf { it.startsWith("asset_not_found:") }
                    ?.removePrefix("asset_not_found:").orEmpty()
                val fromMessage = message.takeIf { it.startsWith("asset_not_found:") }
                    ?.removePrefix("asset_not_found:").orEmpty()
                val name = fromCode.ifBlank { fromMessage }
                if (name.isNotBlank()) {
                    "敲敲记账中不存在账户「$name」，请先绑定资产"
                } else {
                    "敲敲记账中没有对应账户，请先绑定资产"
                }
            }
            code == "missing_asset" -> "缺少账户，请先绑定资产"
            message.isNotEmpty() -> message
            code.isNotEmpty() -> code
            else -> "请检查分类、账户与备注"
        }
    }

    /** 单笔导入失败文案（与原 `humanizeImportError` 一字对齐）。 */
    fun humanizeImportError(rawError: String?): String {
        val err = rawError?.trim().orEmpty()
        return when {
            err == "missing_category" -> "请先选择分类"
            err.startsWith("category_not_found:") ->
                "敲敲记账中不存在分类「${err.removePrefix("category_not_found:")}」，请点「改」重选"
            err.startsWith("asset_not_found:") ->
                "敲敲记账中不存在账户「${err.removePrefix("asset_not_found:")}」，请点「改」绑定资产"
            err == "needs_refund_link" -> "退款账单需在悬浮窗关联原消费账单"
            err == "missing_asset" -> "缺少账户，请在悬浮窗选择"
            err == "missing_to_asset" -> "缺少转入账户，请在悬浮窗选择"
            err == "same_asset" -> "转出与转入账户不能相同"
            err == "asset_feature_disabled" -> "敲敲记账未开启资产功能"
            err.isNotEmpty() -> err
            else -> "请检查分类与账户映射"
        }
    }
}
