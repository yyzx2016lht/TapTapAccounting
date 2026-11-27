package com.taostudio.tapaccounting.capture.ui

import android.app.Activity
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.taostudio.tapaccounting.R
import com.taostudio.tapaccounting.capture.contract.AccountingContext
import com.taostudio.tapaccounting.capture.contract.LocalBillType
import com.taostudio.tapaccounting.capture.data.AssetMappingRule
import com.taostudio.tapaccounting.data.local.entity.AccountingRule
import kotlinx.coroutines.CoroutineScope

/**
 * 插件工作台 Tab 1（资产映射）、Tab 2（分类规则）、Tab 3（设置与调试）视图构建器。
 */
internal class RuleMappingViews(
    internal val activity: Activity,
    internal val scope: CoroutineScope,
    internal val onDataChanged: () -> Unit,
) {
    var onSyncDataRules: (() -> Unit)? = null
    var onAssetRulesMutated: ((List<AssetMappingRule>) -> Unit)? = null
    var onCategoryRulesMutated: ((List<AccountingRule>) -> Unit)? = null
    internal val density = activity.resources.displayMetrics.density
    internal fun dp(v: Int): Int = (v * density + 0.5f).toInt()

    /**
     * 兼容 PendingListActivity（CaptureTheme，非 AppCompat）与 AiRuleManageActivity（AppCompat），
     * 避免在非 AppCompat 宿主上直接构造 AppCompat AlertDialog 崩溃。
     */
    internal fun dialogBuilder(): androidx.appcompat.app.AlertDialog.Builder =
        androidx.appcompat.app.AlertDialog.Builder(
            androidx.appcompat.view.ContextThemeWrapper(activity, R.style.Theme_TapAccounting),
        )

    /** 全站统一的开关视觉：强调色轨道 + 高对比滑块，深浅色都清楚。 */
    internal fun styleSwitch(sw: Switch) {
        sw.trackTintList = android.content.res.ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(
                activity.getColor(R.color.switch_track_checked),
                activity.getColor(R.color.switch_track_unchecked),
            ),
        )
        sw.thumbTintList = android.content.res.ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(
                activity.getColor(R.color.switch_thumb_checked),
                activity.getColor(R.color.switch_thumb_unchecked),
            ),
        )
    }

    // ════════════════════════════════════════════════════════
    //  对外入口：实现位于 RuleMappingTabRenderers / RuleMappingSupportViews / RuleMappingDialogs
    // ════════════════════════════════════════════════════════

    fun buildAssetMappingTab(
        rules: List<AssetMappingRule>,
        accountingContext: AccountingContext?,
        archivedAssetNames: List<String> = emptyList(),
    ): View = renderAssetMappingTab(rules, accountingContext, archivedAssetNames)

    fun buildCategoryRuleTab(
        rules: List<AccountingRule>,
        accountingContext: AccountingContext?,
        showInlineAddButton: Boolean = true,
    ): View = renderCategoryRuleTab(rules, accountingContext, showInlineAddButton)

    fun openAddCategoryRuleDialog(
        accountingContext: AccountingContext?,
        onMutated: (List<AccountingRule>) -> Unit,
    ) {
        showEditCategoryRuleDialog(
            existing = null,
            categoryPaths = buildCategoryDisplayList(accountingContext),
            onMutated = onMutated,
        )
    }

    fun buildSettingsTab(
        onSimulateExpense: () -> Unit,
        onSimulateWcdb: () -> Unit,
        onTestRuleSamples: (() -> Unit)? = null,
        onCustomSimulateExpense: ((billType: Int) -> Unit)? = null,
    ): View = renderSettingsTab(onSimulateExpense, onSimulateWcdb, onTestRuleSamples, onCustomSimulateExpense)

    fun showCustomSimulateDialog(
        onSubmit: ((source: String, amountCents: Long, merchant: String, note: String?, billType: Int, subType: Int) -> Unit)? = null,
        initialBillType: Int = LocalBillType.TYPE_EXPENSE,
        initialSubType: Int = LocalBillType.SUBTYPE_NORMAL,
    ) = openCustomSimulateDialog(onSubmit, initialBillType, initialSubType)

    fun buildCategoryDisplayList(ctx: AccountingContext?, billType: Int? = null): List<String> {
        val allCats = ctx?.categories.orEmpty()
        if (allCats.isEmpty()) return emptyList()
        val byId = allCats.associateBy { it.id }
        val filtered = if (billType != null) {
            allCats.filter { it.type == billType }.ifEmpty { allCats }
        } else {
            allCats
        }
        return filtered.map { cat ->
            val parent = cat.parentId?.let { byId[it] }
            if (parent != null) "${parent.name} - ${cat.name}" else cat.name
        }.distinct().sorted()
    }

    internal fun buildSearchBox(hintText: String): EditText = EditText(activity).apply {
        hint = hintText
        textSize = 13f
        isSingleLine = true
        setTextColor(CaptureUi.textPrimary(activity))
        setHintTextColor(CaptureUi.textMuted(activity))
        setPadding(dp(16), dp(10), dp(16), dp(10))
        background = CaptureUi.roundedBg(CaptureUi.bgSurface(activity), dp(999), dp(1), CaptureUi.border(activity))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = dp(10) }
    }

    internal fun buildDialogInput(hint: String, initial: String): EditText = EditText(activity).apply {
        this.hint = hint
        setText(initial)
        isSingleLine = true
        textSize = 14f
        setTextColor(CaptureUi.textPrimary(activity))
        setHintTextColor(CaptureUi.textMuted(activity))
        setPadding(dp(12), dp(10), dp(12), dp(10))
        background = CaptureUi.roundedBg(CaptureUi.bgSubtle(activity), dp(10), dp(1), CaptureUi.border(activity))
    }

    internal fun buildEmptyHint(text: String): View = TextView(activity).apply {
        this.text = text
        textSize = 13f
        gravity = Gravity.CENTER
        setTextColor(CaptureUi.textMuted(activity))
        setPadding(dp(16), dp(24), dp(16), dp(24))
    }

    internal fun toast(msg: String) {
        Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
    }
}
