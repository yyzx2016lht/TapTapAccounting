package com.taostudio.tapaccounting.logic

import com.taostudio.tapaccounting.data.local.entity.Bill
import com.taostudio.tapaccounting.data.local.entity.BillRuleProvenance
import com.taostudio.tapaccounting.capture.data.CapturePrefs
import org.json.JSONObject
import java.util.Calendar
import java.util.Locale

/**
 * 转账资产约束与表单纯决策的唯一归口（纯 Kotlin/JVM，无 Android 依赖）。
 *
 * 由 `AccountingFormController` 抽取，行为一字不差平移：
 * [AccountingFormController] 的同名 companion 方法与私有方法全部保留，
 * 仅做委托转发，外部调用方与既有单测零感知。
 */
object TransferConstraintGuard {

    /**
     * 数字键盘确认键行为判定核心（纯函数，便于单测）：
     * 含算术运算符时应执行 `=` 就地求值规整，否则应显示 `确定`。
     * 调用方（[AccountingFormController]）据此映射到按键文案枚举，API 零感知。
     */
    fun isKeypadEqualsAction(rawAmount: String): Boolean =
        AmountExpression.containsOperator(rawAmount)

    /** 快捷日期胶囊归属（纯函数，便于单测）：今天 / 昨天 / 其它日期。 */
    enum class QuickDateChip {
        TODAY,
        YESTERDAY,
        NONE
    }

    /**
     * 快捷日期胶囊高亮判定（纯函数，便于单测）：
     * 将选定时间戳与当前日期对比，归属为今天、昨天或其它日期。
     * 调用方（[AccountingFormController]）映射到同名枚举，API 零感知。
     */
    fun resolveQuickDateChip(
        selectedMillis: Long,
        nowMillis: Long = System.currentTimeMillis()
    ): QuickDateChip {
        if (selectedMillis <= 0L) return QuickDateChip.NONE
        val selectedCal = Calendar.getInstance().apply { timeInMillis = selectedMillis }
        val todayCal = Calendar.getInstance().apply { timeInMillis = nowMillis }
        if (isSameDay(selectedCal, todayCal)) return QuickDateChip.TODAY
        val yesterdayCal = Calendar.getInstance().apply {
            timeInMillis = nowMillis
            add(Calendar.DAY_OF_YEAR, -1)
        }
        if (isSameDay(selectedCal, yesterdayCal)) return QuickDateChip.YESTERDAY
        return QuickDateChip.NONE
    }

    private fun isSameDay(a: Calendar, b: Calendar): Boolean =
        a.get(Calendar.YEAR) == b.get(Calendar.YEAR) &&
            a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR)

    /**
     * DIRECT 结果条出现条件（纯函数，便于单测）：
     * 待记入账（captureId 非空）、收支、已分类、来源为 AI、AI 模式为 DIRECT 且无队列待处理。
     */
    fun shouldShowDirectResultBar(
        pendingCaptureId: String?,
        finalCategory: String,
        source: String?,
        type: Int,
        aiMode: String,
        hasPendingQueue: Boolean,
    ): Boolean {
        if (pendingCaptureId.isNullOrBlank()) return false
        if (type != 0 && type != 1) return false
        if (finalCategory.isBlank()) return false
        if (source != BillRuleProvenance.Source.AI) return false
        if (aiMode != CapturePrefs.AI_CATEGORY_DIRECT) return false
        if (hasPendingQueue) return false
        return true
    }

    /** 结果条文案（纯函数）：已入账分类 + 金额。 */
    fun directResultText(categoryName: String, amount: Double, currencySymbol: String): String {
        val formatted = String.format(Locale.getDefault(), "%.2f", amount)
        return "已记入 ${categoryName} ${currencySymbol}${formatted}"
    }

    /**
     * 是否应拦截“退款模式但没选原账单”的保存（纯函数，便于单测）：
     * 退款模式（[isRefundMode]）下没选原账单必须弹退款选择器，禁止按普通收入落账；
     * 只有显式退出退款模式（isRefundMode=false）后才按普通收入走。
     */
    fun shouldInterceptUnlinkedRefund(
        isRefundMode: Boolean,
        hasRefundSource: Boolean,
    ): Boolean = isRefundMode && !hasRefundSource

    /**
     * 待记单笔保存是否因缺分类拦截（纯函数，便于单测，P1-4 口径）：
     * 待记模式收支缺分类一律拦截弹分类选择器，备注不能替代分类直接写库；
     * 退款模式（分类继承原账单）、转账/还款不拦截。
     */
    fun isPendingSaveBlockedByCategory(
        captureId: String?,
        type: Int,
        isRepayment: Boolean,
        isRefundMode: Boolean,
        categoryName: String?,
    ): Boolean {
        if (captureId == null) return false
        if (isRefundMode) return false
        if (isRepayment || (type != 0 && type != 1)) return false
        return categoryName.isNullOrBlank()
    }

    /**
     * 转账资产约束是否需要走异步校验（纯门控，与原实现 L4315-4317 一字对齐）：
     * 资产功能关闭 / 非转账 / 还款子类型一律直接放行。
     */
    fun shouldEnforceTransferConstraint(
        isAssetFeatureEnabled: Boolean,
        type: Int,
        subType: Int,
    ): Boolean {
        if (!isAssetFeatureEnabled) return false
        if (type != Bill.TYPE_TRANSFER) return false
        if (subType == Bill.SUBTYPE_REPAYMENT) return false
        return true
    }

    /** 从 AI/预填 JSON 提取转出/转入资产名（`asset_name` 为空时回退 `account`，两侧 trim）。 */
    fun transferAssetNames(json: JSONObject): Pair<String, String> {
        val fromName = json.optString("asset_name", json.optString("account", "")).trim()
        val toName = json.optString("to_asset_name", json.optString("to_account", "")).trim()
        return fromName to toName
    }

    /**
     * 转账是否合法（纯判定，与原实现 L4326 一字对齐）：
     * 转出/转入名非空且两侧资产在库中都存在。
     */
    fun isKnownTransferPair(
        fromName: String,
        toName: String,
        fromExists: Boolean,
        toExists: Boolean,
    ): Boolean = fromName.isNotEmpty() && toName.isNotEmpty() && fromExists && toExists

    /**
     * 币种换算核心（纯函数）。
     * 与原实现一字对齐：`fromRate` 为 null 取 1.0，`toRate` 为 null 取 1.0，
     * `fromRate == 0.0` 时原样返回避免除零。
     */
    fun convertAmount(amount: Double, fromRate: Double?, toRate: Double?): Double {
        val from = fromRate ?: 1.0
        val to = toRate ?: 1.0
        if (from == 0.0) return amount
        return (amount / from) * to
    }

    /**
     * 币种间金额换算（纯函数，大小写不敏感判等）。
     * 汇率由调用方按币种提供；原实现经由 `CurrencyManager.getRate` 查汇率。
     */
    fun convertAmountBetweenCurrencies(
        amount: Double,
        fromCurrency: String,
        toCurrency: String,
        getRate: (String) -> Double?,
    ): Double {
        if (fromCurrency.equals(toCurrency, ignoreCase = true)) return amount
        return convertAmount(amount, getRate(fromCurrency), getRate(toCurrency))
    }

    /**
     * 小键盘收起后短窗口内屏蔽 AI 入口（纯函数，便于单测）：
     * 「确定」键与下方露出的 AI 助手按钮位置重合，连点「确定」时第二次触摸会落在
     * 刚露出的 AI 入口上；收起瞬间起 [windowMs] 内忽略 AI 入口点击，停顿后恢复正常。
     */
    const val AI_ENTRY_GUARD_WINDOW_MS = 350L

    fun shouldSuppressAiEntry(
        keypadClosedAtMs: Long,
        clickAtMs: Long,
        windowMs: Long = AI_ENTRY_GUARD_WINDOW_MS,
    ): Boolean {
        if (keypadClosedAtMs <= 0L) return false
        val delta = clickAtMs - keypadClosedAtMs
        return delta in 0 until windowMs
    }

    /**
     * 删除退款单是否需要二次确认（纯函数，便于单测）：
     * 退款单删除会恢复原账单被抵扣的金额，必须先弹窗告知，确认后才执行删除。
     */
    fun requiresRefundDeleteConfirm(subType: Int): Boolean =
        subType == Bill.SUBTYPE_REFUND
}
