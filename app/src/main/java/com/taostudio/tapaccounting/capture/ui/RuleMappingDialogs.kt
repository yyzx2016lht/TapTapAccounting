package com.taostudio.tapaccounting.capture.ui

import android.app.Activity
import androidx.appcompat.app.AlertDialog
import android.graphics.Color
import android.graphics.Typeface
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.taostudio.tapaccounting.Prefs
import com.taostudio.tapaccounting.R
import com.taostudio.tapaccounting.Utils
import com.taostudio.tapaccounting.ui.dialog.OverlayDialogs
import com.taostudio.tapaccounting.capture.CaptureApp
import com.taostudio.tapaccounting.capture.contract.CapturePayload
import com.taostudio.tapaccounting.capture.contract.CaptureSource
import com.taostudio.tapaccounting.capture.contract.LocalBillType
import com.taostudio.tapaccounting.capture.data.AssetMappingRule
import com.taostudio.tapaccounting.capture.data.CapturePrefs
import com.taostudio.tapaccounting.capture.notify.CaptureBubbleManager
import com.taostudio.tapaccounting.capture.parse.CaptureRuleMatcher
import com.taostudio.tapaccounting.capture.rules.AccountingRuleEngine
import com.taostudio.tapaccounting.capture.stats.RuleHitInfo
import com.taostudio.tapaccounting.capture.stats.RuleHitStats
import com.taostudio.tapaccounting.data.local.AppDatabase
import com.taostudio.tapaccounting.data.local.entity.AccountingRule
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.UUID

internal fun RuleMappingViews.showEditAssetMappingDialog(
    existing: AssetMappingRule?,
    fixedTargetAsset: String?,
    appAssets: List<String>,
    onSaved: (List<AssetMappingRule>) -> Unit,
) {
    val layout = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(14), dp(20), dp(8))
    }
    val lockedTarget = fixedTargetAsset?.trim()?.takeIf { it.isNotEmpty() }
    val etPattern = buildDialogInput(
        hint = if (lockedTarget != null) {
            "支付渠道原始名（如：${lockedTarget}储蓄卡(3529)）"
        } else {
            "支付渠道原始名（如：招商银行储蓄卡(4852)）"
        },
        initial = existing?.pattern.orEmpty(),
    )
    layout.addView(etPattern)

    var etTarget: EditText? = null
    if (lockedTarget != null) {
        layout.addView(TextView(activity).apply {
            text = "目标账户：$lockedTarget"
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(CaptureUi.brand(activity))
            setPadding(dp(12), dp(9), dp(12), dp(9))
            background = CaptureUi.roundedBg(
                CaptureUi.brandSoft(activity),
                dp(10),
                dp(1),
                CaptureUi.brandBorder(activity),
            )
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(10) }
        })
    } else {
        val targetInput = buildDialogInput(
            hint = "对应记账账户名（如：招商银行）",
            initial = existing?.targetAssetName.orEmpty(),
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(10) }
        }
        etTarget = targetInput
        layout.addView(targetInput)

        val pickBtn = CaptureUi.button(
            activity = activity,
            text = "从记账账户列表中点选",
            textColor = CaptureUi.brand(activity),
            bgColor = CaptureUi.brandSoft(activity),
            strokeColor = CaptureUi.brandBorder(activity),
            paddingV = 9,
        ) {
            OverlayDialogs.showGridAssetPicker(
                ctx = activity,
                currentSelectionText = targetInput.text?.toString().orEmpty(),
                title = "选择记账账户",
                allowClear = false,
            ) { selected ->
                targetInput.setText(selected)
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(10) }
            CaptureUi.applyTrailingIcon(
                this,
                activity,
                R.drawable.ic_chevron_down,
                CaptureUi.brand(activity),
                11,
            )
        }
        layout.addView(pickBtn)
    }

    val cbRegex = CheckBox(activity).apply {
        text = "使用正则表达式匹配"
        isChecked = existing?.isRegex ?: false
        setPadding(0, dp(8), 0, 0)
    }
    layout.addView(cbRegex)

    val addAssetDialog = dialogBuilder()
        .setTitle(
            when {
                existing != null -> "编辑资产映射"
                lockedTarget != null -> "添加到「$lockedTarget」"
                else -> "新增资产映射"
            }
        )
        .setView(layout)
        .setPositiveButton("保存") { _, _ ->
            val p = etPattern.text?.toString()?.trim().orEmpty()
            val t = lockedTarget ?: etTarget?.text?.toString()?.trim().orEmpty()
            if (p.isEmpty() || t.isEmpty()) {
                toast("支付渠道名与目标账户名不能为空")
                return@setPositiveButton
            }
            scope.launch {
                val (updatedCount, latestRules) = withContext(Dispatchers.IO) {
                    val app = CaptureApp.from(activity)
                    val dao = app.database.assetMappingDao()
                    val matchedExisting = existing ?: dao.findByPattern(p)
                    val rule = AssetMappingRule(
                        id = matchedExisting?.id ?: 0L,
                        pattern = p,
                        targetAssetName = t,
                        isRegex = cbRegex.isChecked,
                        sort = matchedExisting?.sort ?: 0,
                        enabled = matchedExisting?.enabled ?: true,
                    )
                    dao.upsert(rule)
                    val updated = app.repository.reapplyAssetMappingForRule(rule)
                    updated to dao.listAll()
                }
                toast("已更新 ${updatedCount} 笔待记资产")
                onSaved(latestRules)
            }
        }
        .setNegativeButton("取消", null)
        .create()
    OverlayDialogs.showPageCenterDialog(addAssetDialog, activity)
}

internal fun RuleMappingViews.showEditCategoryRuleDialog(
    existing: AccountingRule?,
    categoryPaths: List<String>,
    hitInfo: RuleHitInfo? = null,
    statsLoading: Boolean = false,
    onMutated: ((List<AccountingRule>) -> Unit)? = null,
) {
    val isNew = existing == null || existing.id == 0L
    val layout = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(14), dp(20), dp(8))
    }

    // 关键词输入框
    layout.addView(TextView(activity).apply {
        text = "匹配关键词"
        textSize = 12f
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(CaptureUi.textPrimary(activity))
        setPadding(0, 0, 0, dp(4))
    })
    val etKeyword = buildDialogInput(
        hint = "如：咖啡、星巴克、美宜佳、打车",
        initial = existing?.keyword.orEmpty(),
    )
    layout.addView(etKeyword)

    // 匹配模式单选行
    layout.addView(TextView(activity).apply {
        text = "匹配模式"
        textSize = 12f
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(CaptureUi.textPrimary(activity))
        setPadding(0, dp(10), 0, dp(4))
    })

    var selectedMode = when {
        existing?.isRegex == true -> "REGEX"
        existing?.matchMode == AccountingRule.MatchMode.EXACT -> "EXACT"
        existing?.matchMode == AccountingRule.MatchMode.ALL_TOKENS -> "ALL_TOKENS"
        else -> "SUBSTRING"
    }

    val modeRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
    val modeOptions = listOf(
        Triple("SUBSTRING", "包含", "子串匹配"),
        Triple("EXACT", "精确", "整条备注完全一致"),
        Triple("ALL_TOKENS", "全词", "空格分词全部包含"),
        Triple("REGEX", "正则", "高级正则匹配"),
    )
    val modeViews = ArrayList<TextView>()

    fun updateModeUI() {
        modeOptions.forEachIndexed { index, triple ->
            val tv = modeViews[index]
            val selected = triple.first == selectedMode
            if (selected) {
                tv.setTextColor(CaptureUi.brand(activity))
                tv.setTypeface(null, Typeface.BOLD)
                tv.background = CaptureUi.roundedBg(CaptureUi.bgSurface(activity), dp(8), dp(1), CaptureUi.brandBorder(activity))
            } else {
                tv.setTextColor(CaptureUi.textMuted(activity))
                tv.setTypeface(null, Typeface.NORMAL)
                tv.background = CaptureUi.roundedBg(CaptureUi.bgPage(activity), dp(8))
            }
        }
    }

    modeOptions.forEach { triple ->
        val tv = TextView(activity).apply {
            text = triple.second
            textSize = 12f
            gravity = Gravity.CENTER
            setPadding(dp(6), dp(7), dp(6), dp(7))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(4)
            }
            setOnClickListener {
                selectedMode = triple.first
                updateModeUI()
            }
        }
        modeViews.add(tv)
        modeRow.addView(tv)
    }
    layout.addView(modeRow)
    updateModeUI()

    // 目标分类输入框与悬浮窗大宫格选择按钮
    layout.addView(TextView(activity).apply {
        text = "目标分类"
        textSize = 12f
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(CaptureUi.textPrimary(activity))
        setPadding(0, dp(10), 0, dp(4))
    })
    val etCategory = buildDialogInput(
        hint = "目标分类（如：餐饮 - 咖啡）",
        initial = existing?.targetCategory.orEmpty(),
    )
    layout.addView(etCategory)

    val pickBtn = CaptureUi.button(
        activity = activity,
        text = "点选分类",
        textColor = CaptureUi.success(activity),
        bgColor = CaptureUi.successSoft(activity),
        strokeColor = CaptureUi.successBorder(activity),
        paddingV = 9,
    ) {
        OverlayDialogs.showGridCategoryPicker(
            ctx = activity,
            currentSelectionText = etCategory.text?.toString()?.trim().orEmpty(),
            type = existing?.targetType ?: Prefs.TYPE_EXPENSE,
            allowClear = false,
            title = "选择目标分类",
        ) { selectedCategory ->
            etCategory.setText(selectedCategory)
        }
    }.apply {
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(6) }
        CaptureUi.applyTrailingIcon(
            this,
            activity,
            R.drawable.ic_chevron_down,
            CaptureUi.success(activity),
            11,
        )
    }
    layout.addView(pickBtn)

    // 来源与详细信息提示
    if (existing != null && existing.id != 0L) {
        val sourceLabel = when (existing.source) {
            AccountingRule.Source.USER -> "手动规则（最高优先级）"
            AccountingRule.Source.SEED, AccountingRule.Source.IMPORT -> "系统预置规则"
            AccountingRule.Source.AI -> "AI 学习规则"
            else -> existing.source
        }
        layout.addView(TextView(activity).apply {
            text = "来源：$sourceLabel"
            textSize = 11.5f
            setTextColor(CaptureUi.textMuted(activity))
            setPadding(0, dp(8), 0, 0)
        })
        layout.addView(TextView(activity).apply {
            text = "命中统计：${RuleHitStats.hitSummary(hitInfo, statsLoading)}"
            textSize = 11.5f
            setTextColor(CaptureUi.textMuted(activity))
            setPadding(0, dp(2), 0, 0)
        })
        if (existing.source == AccountingRule.Source.SEED || existing.source == AccountingRule.Source.IMPORT) {
            layout.addView(TextView(activity).apply {
                text = "提示：系统预置规则不可删除；微调后保存将自动升级为你的手动规则。"
                textSize = 11f
                setTextColor(CaptureUi.warning(activity))
                setPadding(0, dp(2), 0, 0)
            })
        }
    }

    val dialogTitle = when {
        isNew && !existing?.targetCategory.isNullOrBlank() -> "为「${existing?.targetCategory}」加词"
        isNew -> "新增分类规则"
        else -> "编辑分类规则"
    }
    val builder = dialogBuilder()
        .setTitle(dialogTitle)
        .setView(layout)
        .setPositiveButton("保存", null)
        .setNegativeButton("取消", null)

    if (existing != null && existing.id != 0L) {
        builder.setNeutralButton("删除规则") { _, _ ->
            if (existing.source == AccountingRule.Source.SEED || existing.source == AccountingRule.Source.IMPORT) {
                dialogBuilder()
                    .setTitle("预置规则不可删除")
                    .setMessage("这是系统预置的基础分类规则，不能彻底删除。你可以直接在卡片上点击停用该规则。")
                    .setPositiveButton("我知道了", null)
                    .setNegativeButton("一键停用") { _, _ ->
                        scope.launch {
                            val latestRules = withContext(Dispatchers.IO) {
                                val dao = AppDatabase.getDatabase(activity).accountingRuleDao()
                                dao.update(
                                    existing.copy(enabled = false, updatedAt = System.currentTimeMillis())
                                )
                                AccountingRuleEngine.invalidateCache()
                                dao.listAll()
                            }
                            toast("已停用「${existing.keyword}」规则")
                            if (onMutated != null) onMutated(latestRules) else onDataChanged()
                        }
                    }
                    .create()
                    .let { seedDialog ->
                        OverlayDialogs.showPageCenterDialog(seedDialog, activity)
                    }
            } else {
                val deleteDialog = dialogBuilder()
                    .setTitle("确认删除")
                    .setMessage("确定要删除「${existing.keyword}」规则吗？")
                    .setPositiveButton("删除") { _, _ ->
                        scope.launch {
                            val latestRules = withContext(Dispatchers.IO) {
                                val dao = AppDatabase.getDatabase(activity).accountingRuleDao()
                                dao.deleteById(existing.id)
                                AccountingRuleEngine.invalidateCache()
                                dao.listAll()
                            }
                            toast("已删除「${existing.keyword}」规则")
                            if (onMutated != null) onMutated(latestRules) else onDataChanged()
                        }
                    }
                    .setNegativeButton("取消", null)
                    .create()
                OverlayDialogs.showPageCenterDialog(deleteDialog, activity, isDanger = true)
            }
        }
    }

    val dialog = builder.create()
    OverlayDialogs.showPageCenterDialog(dialog, activity)
    val positiveBtn = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
    var isSavingRule = false
    positiveBtn?.setOnClickListener {
        if (isSavingRule) return@setOnClickListener
        val kw = etKeyword.text?.toString()?.trim().orEmpty()
        val cat = etCategory.text?.toString()?.trim().orEmpty()
        if (kw.isEmpty() || cat.isEmpty()) {
            toast("关键词与目标分类不能为空")
            return@setOnClickListener
        }

        val isRegex = selectedMode == "REGEX"
        val matchMode = when (selectedMode) {
            "EXACT" -> AccountingRule.MatchMode.EXACT
            "ALL_TOKENS" -> AccountingRule.MatchMode.ALL_TOKENS
            else -> AccountingRule.MatchMode.SUBSTRING
        }

        val ruleToSave = AccountingRule(
            id = existing?.id ?: 0L,
            keyword = kw,
            isRegex = isRegex,
            matchField = existing?.matchField ?: AccountingRule.MatchField.NOTE,
            matchMode = matchMode,
            targetCategory = cat,
            targetType = existing?.targetType,
            targetBook = existing?.targetBook,
            targetAccount1 = existing?.targetAccount1,
            targetAccount2 = existing?.targetAccount2,
            sort = existing?.sort ?: 0,
            enabled = existing?.enabled ?: true,
            source = AccountingRule.Source.USER,
            learnedAt = existing?.learnedAt,
            createdAt = existing?.createdAt ?: System.currentTimeMillis(),
            updatedAt = System.currentTimeMillis(),
        )

        isSavingRule = true
        positiveBtn.isEnabled = false
        scope.launch {
            try {
                val latestRules = withContext(Dispatchers.IO) {
                    val dao = AppDatabase.getDatabase(activity).accountingRuleDao()
                    dao.upsert(ruleToSave)
                    AccountingRuleEngine.invalidateCache()
                    dao.listAll()
                }
                toast("已保存「$kw」规则")
                dialog.dismiss()
                if (onMutated != null) onMutated(latestRules) else onDataChanged()
            } finally {
                isSavingRule = false
                if (dialog.isShowing) {
                    positiveBtn.isEnabled = true
                }
            }
        }
    }
}

internal fun RuleMappingViews.openCustomSimulateDialog(
    onSubmit: ((source: String, amountCents: Long, merchant: String, note: String?, billType: Int, subType: Int) -> Unit)? = null,
    initialBillType: Int = LocalBillType.TYPE_EXPENSE,
    initialSubType: Int = LocalBillType.SUBTYPE_NORMAL,
) {
    val container = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(12), dp(20), dp(8))
    }

    container.addView(TextView(activity).apply {
        text = "类型"
        textSize = 12f
        setTextColor(CaptureUi.textSecondary(activity))
        setPadding(0, 0, 0, dp(4))
    })
    var selectedBillType = initialBillType
    var selectedSubType = initialSubType
    if (selectedBillType == LocalBillType.TYPE_TRANSFER && selectedSubType != LocalBillType.SUBTYPE_REPAYMENT) {
        selectedSubType = LocalBillType.SUBTYPE_NORMAL
    } else if (selectedBillType != LocalBillType.TYPE_TRANSFER) {
        selectedSubType = LocalBillType.SUBTYPE_NORMAL
    }
    val typeRow = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
    }
    val btnExpense = TextView(activity).apply {
        text = "支出"
        textSize = 13f
        gravity = Gravity.CENTER
        setPadding(dp(14), dp(8), dp(14), dp(8))
    }
    val btnIncome = TextView(activity).apply {
        text = "收入"
        textSize = 13f
        gravity = Gravity.CENTER
        setPadding(dp(14), dp(8), dp(14), dp(8))
    }
    val btnTransfer = TextView(activity).apply {
        text = "转账"
        textSize = 13f
        gravity = Gravity.CENTER
        setPadding(dp(14), dp(8), dp(14), dp(8))
    }
    val btnRepayment = TextView(activity).apply {
        text = "还款"
        textSize = 13f
        gravity = Gravity.CENTER
        setPadding(dp(14), dp(8), dp(14), dp(8))
    }
    fun updateTypeUi() {
        fun style(tv: TextView, selected: Boolean, selectedColor: Int, selectedBg: Int, selectedBorder: Int) {
            tv.setTextColor(if (selected) selectedColor else CaptureUi.textSecondary(activity))
            tv.background = CaptureUi.rippleBg(
                fillColor = if (selected) selectedBg else CaptureUi.bgSubtle(activity),
                radiusPx = dp(8),
                strokeWidthPx = dp(1),
                strokeColor = if (selected) selectedBorder else CaptureUi.border(activity),
            )
        }
        val isExpense = selectedBillType == LocalBillType.TYPE_EXPENSE
        val isIncome = selectedBillType == LocalBillType.TYPE_INCOME
        val isTransfer = selectedBillType == LocalBillType.TYPE_TRANSFER && selectedSubType != LocalBillType.SUBTYPE_REPAYMENT
        val isRepayment = selectedBillType == LocalBillType.TYPE_TRANSFER && selectedSubType == LocalBillType.SUBTYPE_REPAYMENT
        style(btnExpense, isExpense, CaptureUi.brand(activity), CaptureUi.brandSoft(activity), CaptureUi.brandBorder(activity))
        style(btnIncome, isIncome, CaptureUi.success(activity), CaptureUi.successSoft(activity), CaptureUi.successBorder(activity))
        style(btnTransfer, isTransfer, CaptureUi.brand(activity), CaptureUi.brandSoft(activity), CaptureUi.brandBorder(activity))
        style(btnRepayment, isRepayment, CaptureUi.brand(activity), CaptureUi.brandSoft(activity), CaptureUi.brandBorder(activity))
    }
    btnExpense.setOnClickListener {
        selectedBillType = LocalBillType.TYPE_EXPENSE
        selectedSubType = LocalBillType.SUBTYPE_NORMAL
        updateTypeUi()
    }
    btnIncome.setOnClickListener {
        selectedBillType = LocalBillType.TYPE_INCOME
        selectedSubType = LocalBillType.SUBTYPE_NORMAL
        updateTypeUi()
    }
    btnTransfer.setOnClickListener {
        selectedBillType = LocalBillType.TYPE_TRANSFER
        selectedSubType = LocalBillType.SUBTYPE_NORMAL
        updateTypeUi()
    }
    btnRepayment.setOnClickListener {
        selectedBillType = LocalBillType.TYPE_TRANSFER
        selectedSubType = LocalBillType.SUBTYPE_REPAYMENT
        updateTypeUi()
    }
    updateTypeUi()
    typeRow.addView(btnExpense, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
    typeRow.addView(btnIncome, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
    typeRow.addView(btnTransfer, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
    typeRow.addView(btnRepayment, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
    container.addView(typeRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(10) })

    container.addView(TextView(activity).apply {
        text = "金额（元）"
        textSize = 12f
        setTextColor(CaptureUi.textSecondary(activity))
        setPadding(0, 0, 0, dp(4))
    })
    val etAmount = EditText(activity).apply {
        hint = "如 88.50"
        setText("88.50")
        inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
        isSingleLine = true
        setPadding(dp(12), dp(10), dp(12), dp(10))
        background = CaptureUi.roundedBg(CaptureUi.bgSubtle(activity), dp(8), dp(1), CaptureUi.border(activity))
    }
    container.addView(etAmount, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(10) })

    container.addView(TextView(activity).apply {
        text = "商户名称"
        textSize = 12f
        setTextColor(CaptureUi.textSecondary(activity))
        setPadding(0, 0, 0, dp(4))
    })
    val etMerchant = EditText(activity).apply {
        hint = "如 自定义星巴克"
        setText("自定义星巴克")
        isSingleLine = true
        setPadding(dp(12), dp(10), dp(12), dp(10))
        background = CaptureUi.roundedBg(CaptureUi.bgSubtle(activity), dp(8), dp(1), CaptureUi.border(activity))
    }
    container.addView(etMerchant, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(10) })

    container.addView(TextView(activity).apply {
        text = "商品说明"
        textSize = 12f
        setTextColor(CaptureUi.textSecondary(activity))
        setPadding(0, 0, 0, dp(4))
    })
    val etDesc = EditText(activity).apply {
        hint = "如 拿铁咖啡（可留空）"
        setText("拿铁咖啡")
        isSingleLine = true
        setPadding(dp(12), dp(10), dp(12), dp(10))
        background = CaptureUi.roundedBg(CaptureUi.bgSubtle(activity), dp(8), dp(1), CaptureUi.border(activity))
    }
    container.addView(etDesc, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(10) })

    container.addView(TextView(activity).apply {
        text = "支付渠道"
        textSize = 12f
        setTextColor(CaptureUi.textSecondary(activity))
        setPadding(0, 0, 0, dp(4))
    })
    var selectedSource = CaptureSource.WECHAT
    val channelRow = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
    }
    val btnWechat = TextView(activity).apply {
        text = "微信支付"
        textSize = 13f
        gravity = Gravity.CENTER
        setPadding(dp(14), dp(8), dp(14), dp(8))
    }
    val btnAlipay = TextView(activity).apply {
        text = "支付宝"
        textSize = 13f
        gravity = Gravity.CENTER
        setPadding(dp(14), dp(8), dp(14), dp(8))
    }
    fun updateChannelUi() {
        val isWechat = selectedSource == CaptureSource.WECHAT
        btnWechat.setTextColor(if (isWechat) CaptureUi.wechat(activity) else CaptureUi.textSecondary(activity))
        btnWechat.background = CaptureUi.rippleBg(
            fillColor = if (isWechat) CaptureUi.wechatSoft(activity) else CaptureUi.bgSubtle(activity),
            radiusPx = dp(8),
            strokeWidthPx = dp(1),
            strokeColor = if (isWechat) CaptureUi.wechat(activity) else CaptureUi.border(activity),
        )
        btnAlipay.setTextColor(if (!isWechat) CaptureUi.alipay(activity) else CaptureUi.textSecondary(activity))
        btnAlipay.background = CaptureUi.rippleBg(
            fillColor = if (!isWechat) CaptureUi.alipaySoft(activity) else CaptureUi.bgSubtle(activity),
            radiusPx = dp(8),
            strokeWidthPx = dp(1),
            strokeColor = if (!isWechat) CaptureUi.alipay(activity) else CaptureUi.border(activity),
        )
    }
    btnWechat.setOnClickListener {
        selectedSource = CaptureSource.WECHAT
        updateChannelUi()
    }
    btnAlipay.setOnClickListener {
        selectedSource = CaptureSource.ALIPAY
        updateChannelUi()
    }
    updateChannelUi()
    channelRow.addView(btnWechat, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
    channelRow.addView(btnAlipay, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
    container.addView(channelRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(6) })

    val simulateDialog = dialogBuilder()
        .setTitle("自定义模拟待记")
        .setView(container)
        .setPositiveButton("生成待记") { _, _ ->
            val amountDouble = etAmount.text?.toString()?.toDoubleOrNull() ?: 88.50
            val amountCents = (amountDouble * 100.0).toLong().coerceAtLeast(1L)
            val merchant = etMerchant.text?.toString()?.trim().takeIf { !it.isNullOrBlank() } ?: "自定义星巴克"
            val note = etDesc.text?.toString()?.trim().takeIf { !it.isNullOrBlank() }
            if (onSubmit != null) {
                onSubmit(selectedSource, amountCents, merchant, note, selectedBillType, selectedSubType)
            } else {
                simulateCustomCapture(selectedSource, amountCents, merchant, note, selectedBillType, selectedSubType)
            }
        }
        .setNegativeButton("取消", null)
        .create()
    OverlayDialogs.showPageCenterDialog(simulateDialog, activity)
}

internal fun RuleMappingViews.simulateCustomCapture(
    source: String,
    amountCents: Long,
    merchant: String,
    note: String?,
    billType: Int = LocalBillType.TYPE_EXPENSE,
    subType: Int = LocalBillType.SUBTYPE_NORMAL,
) {
    val now = System.currentTimeMillis()
    val appContext = activity.applicationContext
    scope.launch {
        try {
            val outcome = withContext(Dispatchers.IO) {
                val rawMethod = if (source == CaptureSource.ALIPAY) "支付宝余额" else "零钱"
                val mappedAsset = CaptureRuleMatcher.resolveAssetName(appContext, rawMethod)
                val payload = CapturePayload(
                    captureId = UUID.randomUUID().toString(),
                    source = source,
                    amountCents = amountCents,
                    currency = "CNY",
                    merchant = merchant,
                    paymentMethodRaw = rawMethod,
                    assetName = mappedAsset,
                    categoryName = null,
                    paidAt = now,
                    capturedAt = now,
                    note = note,
                    billType = billType,
                    subType = subType,
                    rawJson = JSONObject().apply {
                        put("simulated", true)
                        put("amountCents", amountCents)
                        put("merchant", merchant)
                        if (note != null) put("description", note)
                    }.toString(),
                    ruleVersion = "simulated-custom",
                )
                val repo = CaptureApp.from(activity).repository
                repo.insert(
                    payload,
                    transferIncomeDedupEnabled = CapturePrefs.isTransferIncomeDedupEnabled(appContext),
                    transferIncomeDedupWindowMillis = CapturePrefs.getTransferIncomeDedupWindowMillis(appContext),
                )
                val pendingList = repo.listPending(10, true)
                Pair(payload, pendingList)
            }
            val saved = outcome.second.firstOrNull { it.id == outcome.first.captureId }
            if (saved != null && CapturePrefs.isDetectVibrateEnabled(activity)) {
                Utils.vibrate(
                    activity,
                    duration = 35L,
                    reason = "capture-simulate-custom",
                    amplitude = 170,
                )
            }
            if (saved != null && CapturePrefs.getPromptMode(activity) == CapturePrefs.MODE_BUBBLE) {
                CaptureBubbleManager.showBubble(activity, saved, outcome.second.size)
            }
            toast("已生成自定义待记")
            onDataChanged()
        } catch (t: Throwable) {
            toast("生成失败：${t.message ?: t.javaClass.simpleName}")
        }
    }
}

