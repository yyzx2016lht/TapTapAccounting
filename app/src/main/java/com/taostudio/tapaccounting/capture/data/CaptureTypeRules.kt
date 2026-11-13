package com.taostudio.tapaccounting.capture.data

import com.taostudio.tapaccounting.capture.contract.LocalBillType

/**
 * 待记页账单类型口径的单一来源（无 Android 依赖，纯 Kotlin）。
 *
 * 待记页、仓库、气泡、导入层都应共用本文件，不要再在别处各写一套
 * `billType / subType` 的判断，否则会出现“转账被当支出”、“备注规则给
 * 转账写分类”之类的口径漂移。
 *
 * 约定（与 [PaymentCapture] / [LocalBillType] 对齐）：
 * - `billType`：0 支出 / 1 收入 / 2 转账；历史数据还可能有 3（旧还款值）。
 * - `subType`：0 普通 / 1 还款 / 2 退款；null 表示未识别。
 * - `needsRefundLink = true` 表示退款待关联原账单。
 */
object CaptureTypeRules {

    /**
     * 是否按转账（含还款）处理。
     *
     * `billType == 2 || billType == 3 || subType == 1`
     * 历史 `billType == 3` 是旧还款表示，规范表示是 `type=2 + subType=1`，
     * 读历史时一律按转账处理，避免被当成支出/收入。
     * 待记页/仓库/导入层共用，不要再在别处各写一套。
     */
    fun isTransferLike(billType: Int?, subType: Int?): Boolean =
        billType == LocalBillType.TYPE_TRANSFER ||
            billType == LocalBillType.TYPE_REPAYMENT ||
            subType == LocalBillType.SUBTYPE_REPAYMENT

    /**
     * 是否为还款：`subType == 1 && (billType == 2 || billType == 3)`。
     * 仅 `subType == 1` 但主类型是支出/收入的脏数据不算还款（这类数据以
     * [isTransferLike] 拦截，避免被误记为还款）。
     * 待记页/仓库/导入层共用，不要再在别处各写一套。
     */
    fun isRepayment(billType: Int?, subType: Int?): Boolean =
        subType == LocalBillType.SUBTYPE_REPAYMENT &&
            (billType == LocalBillType.TYPE_TRANSFER ||
                billType == LocalBillType.TYPE_REPAYMENT)

    /**
     * 是否为退款形态：`subType == 2 || needsRefundLink`。
     * `needsRefundLink = true` 表示退款待关联，即使 `subType` 尚未落为 2
     * 也要按退款处理。待记页/仓库/导入层共用，不要再在别处各写一套。
     */
    fun isRefundLike(subType: Int?, needsRefundLink: Boolean): Boolean =
        subType == LocalBillType.SUBTYPE_REFUND || needsRefundLink

    /**
     * 是否仍需要分类（true = 还缺分类/应要求分类）。
     *
     * - 转账/还款（[isTransferLike]）不需要分类，返回 false；
     * - 已关联退款（[isRefundLike] 且 `refundSourceBillId > 0`）不需要分类，
     *   分类由原账单继承，返回 false；
     * - 其余情况要求 `categoryName` 非空：缺失返回 true，已填返回 false。
     *   未关联退款/未识别主类型都落到“其余”，走非空检查。
     * 待记页/仓库/导入层共用，不要再在别处各写一套。
     */
    fun needsCategory(
        billType: Int?,
        subType: Int?,
        needsRefundLink: Boolean,
        categoryName: String?,
        refundSourceBillId: Long?,
    ): Boolean {
        if (isTransferLike(billType, subType)) return false
        if (isRefundLike(subType, needsRefundLink) && (refundSourceBillId ?: 0L) > 0L) return false
        return categoryName.isNullOrBlank()
    }

    /**
     * 转入资产是信用卡时，普通转账按还款处理。
     *
     * 花呗/白条/月付这类信用账户，转到它就是还款；规则和气泡常有只给
     * `2/0` 的情况（真机 2026-11-13：支付宝「还款到花呗」被存成普通转账），
     * 入库时统一纠正，避免还款被当成转账，也让默认账本/合并规则认得出它。
     *
     * 只改 `2/0`：已是还款、非转账、目标为空或不是信用卡都保持原样。
     */
    fun correctedSubTypeForCreditCardTarget(
        billType: Int?,
        subType: Int?,
        toAssetName: String?,
        creditCardNames: Collection<String>,
    ): Int? {
        if (billType != LocalBillType.TYPE_TRANSFER) return subType
        if (subType != null && subType != LocalBillType.SUBTYPE_NORMAL) return subType
        return if (isCreditCardTarget(toAssetName, creditCardNames)) {
            LocalBillType.SUBTYPE_REPAYMENT
        } else {
            subType
        }
    }

    /** 资产名归一化：去掉卡号后缀与分隔符，用于跨报文/跨资产比较。 */
    fun normalizeAssetKey(raw: String?): String = raw.orEmpty()
        .replace(Regex("""[（(][^）)]*[）)]"""), "")
        .replace(Regex("""[\s\-_·•/]"""), "")
        .trim()

    /** 目标资产是否命中信用卡名单（两侧都先归一化）。 */
    fun isCreditCardTarget(toAssetName: String?, creditCardNames: Collection<String>): Boolean {
        val key = normalizeAssetKey(toAssetName)
        if (key.isEmpty()) return false
        return creditCardNames.any { normalizeAssetKey(it) == key }
    }

    /**
     * 归一化历史主类型（返回 `(billType, subType)`）：
     * `null -> null`；`3 -> (2, 1)`；`0/1/2 -> (billType, subType ?: 0)`；
     * 其他 -> null。
     *
     * 用于迁移历史 `TYPE_REPAYMENT(3)` 数据到规范 `2/1`，以及保留已有 `subType`
     *（如 `2/1` 不会被压成 `2/0`、`1/2` 不会被压成 `1/0`）。
     * 已知 `subType` 时应优先用 [isRepayment]/[isTransferLike] 判断，本函数只做迁移归一化。
     * 未知主类型返回 null（调用方需自行处理非法值）。
     * 待记页/仓库/导入层共用，不要再在别处各写一套。
     */
    fun normalizeType(billType: Int?, subType: Int?): Pair<Int, Int>? = when (billType) {
        null -> null
        LocalBillType.TYPE_REPAYMENT -> Pair(LocalBillType.TYPE_TRANSFER, LocalBillType.SUBTYPE_REPAYMENT)
        LocalBillType.TYPE_EXPENSE,
        LocalBillType.TYPE_INCOME,
        LocalBillType.TYPE_TRANSFER,
        -> Pair(billType, subType ?: LocalBillType.SUBTYPE_NORMAL)
        else -> null
    }

    /**
     * 备注规则是否允许改分类：普通支出/普通收入，以及未识别主类型 `null`
     * （待记页把 `null` 按支出处理，用户写备注时仍应能命中备注规则改分类）
     * 允许；转账、还款、退款一律不允许（还款/退款/转账没有按备注写分类的语义），
     * 结果为 false 时调用方应只更新备注，保留原 `categoryName / categorySource /
     * categoryRuleId`，不跑规则、不清空分类。
     * 先排除 `needsRefundLink`、`isRefundLike`、`isTransferLike`，
     * 再允许 `billType == null || 0 || 1`。
     * 待记页/仓库/导入层共用，不要再在别处各写一套。
     */
    fun canReclassifyByNote(
        billType: Int?,
        subType: Int?,
        needsRefundLink: Boolean,
    ): Boolean {
        if (needsRefundLink) return false
        if (isRefundLike(subType, needsRefundLink)) return false
        if (isTransferLike(billType, subType)) return false
        return billType == null ||
            billType == LocalBillType.TYPE_EXPENSE ||
            billType == LocalBillType.TYPE_INCOME
    }
}
