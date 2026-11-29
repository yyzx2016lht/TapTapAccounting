package com.taostudio.tapaccounting.logic

import android.content.Context
import android.graphics.Color
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.widget.AdapterView
import android.widget.LinearLayout
import android.widget.ArrayAdapter
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.view.ContextThemeWrapper
import androidx.core.content.ContextCompat
import com.google.android.material.textfield.TextInputEditText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.taostudio.tapaccounting.AIService
import com.taostudio.tapaccounting.Prefs
import com.taostudio.tapaccounting.R
import com.taostudio.tapaccounting.data.local.AppDatabase
import com.taostudio.tapaccounting.data.local.entity.AccountingRule
import com.taostudio.tapaccounting.data.local.entity.AiRule
import com.taostudio.tapaccounting.ui.dialog.OverlayDialogs

object RuleDialogHelper {

    const val DEFAULT_RULE_PROMPT = """你是关键词提取助手。从一段记账文本（账单备注或用户的原始输入）中提取用于自动匹配的关键词。

文本：{{REMARK}}
用户归类：{{CATEGORY}}

规则：
1. 提取能代表这笔交易核心内容的名词：商品名、服务名、商家名、事项名
2. 不要提取：支付方式（微信、支付宝、银行卡等）、金额、时间、数量词、同行人（和同事、和朋友等）、事由修饰
3. 如果有多个独立商品，全部提取，逗号分隔。如"买了苹果和牛奶"→苹果,牛奶
4. 【重要】文本常常是「场景 + 品名」的形式，必须只取核心品名，严禁整条照搬：
   - 吴阿姨店里豆浆 → 豆浆
   - 公司楼下便利店咖啡（和同事） → 咖啡
   - 沃尔玛伊利牛奶 x2 → 伊利牛奶
   - 早上在吴阿姨的店里喝了一杯豆浆五块 → 豆浆
   关键词是做包含匹配的，整条照搬会导致下次换个说法就匹配不上。
5. 商家名只在本身就能独立标识这笔交易时才额外提取（如"星巴克拿铁"→拿铁,星巴克）；
   个人店铺名、地点描述（楼下、公司附近、菜市场）一律不提取。
6. 文本很短也要尽量提取。如"理发"→理发；"午饭"→午饭
7. 文本太模糊无法提取时（如"消费""支出"），返回原文本身
8. 转账/还款场景提取对象名。如"还花呗"→花呗；"转给张三"→张三
9. 只返回关键词，不要解释，不要标点"""

    fun showDialog(
        ctx: Context,
        rule: AiRule?,
        referenceText: String?,
        defaultKeyword: String? = null,
        defaultType: Int? = null,
        defaultCat: String? = null,
        defaultAcc1: String? = null,
        defaultAcc2: String? = null,
        isOverlay: Boolean = false,
        categoryOnlyLearnMode: Boolean = false,
        onSave: (AiRule) -> Unit,
        onDelete: ((AiRule) -> Unit)? = null,
        onCancel: (() -> Unit)? = null
    ) {
        val themeCtx = ContextThemeWrapper(ctx, R.style.Theme_TapAccounting)
        val view = LayoutInflater.from(themeCtx).inflate(R.layout.dialog_edit_ai_rule, null)
        
        val tvReferenceText = view.findViewById<TextView>(R.id.tv_reference_text)
        val btnAiExtract = view.findViewById<View>(R.id.btn_ai_extract_rule)
        val btnDeleteRule = view.findViewById<View>(R.id.btn_delete_rule)
        val btnCancelRule = view.findViewById<View>(R.id.btn_cancel_rule)
        val btnSaveRule = view.findViewById<View>(R.id.btn_save_rule)
        val etKeyword = view.findViewById<TextInputEditText>(R.id.et_keyword)
        val spType = view.findViewById<Spinner>(R.id.sp_type)
        val tvCategory = view.findViewById<TextView>(R.id.tv_category)
        val spAccount1 = view.findViewById<Spinner>(R.id.sp_account1)
        val spAccount2 = view.findViewById<Spinner>(R.id.sp_account2)
        val layoutAccount2 = view.findViewById<View>(R.id.layout_account2)
        val tvAccount1Label = view.findViewById<TextView>(R.id.tv_account1_label)
        val switchEnabled = view.findViewById<Switch>(R.id.switch_enabled)

        if (categoryOnlyLearnMode) {
            tvAccount1Label.visibility = View.GONE
            spAccount1.visibility = View.GONE
            layoutAccount2.visibility = View.GONE
        }

        if (!referenceText.isNullOrEmpty()) {
            view.findViewById<View>(R.id.layout_reference_card).visibility = View.VISIBLE
            tvReferenceText.text = referenceText
        } else {
            view.findViewById<View>(R.id.layout_reference_card).visibility = View.GONE
        }

        btnAiExtract.setOnClickListener {
            Toast.makeText(ctx, ctx.getString(R.string.extracting_rules), Toast.LENGTH_SHORT).show()
            CoroutineScope(Dispatchers.IO).launch {
                val remark = referenceText ?: ""
                val currentCategory = tvCategory.text.toString().takeIf { it != ctx.getString(R.string.tap_select_category) }.orEmpty()
                val currentType = spType.selectedItemPosition
                try {
                    val keywords = AIService.suggestRuleKeywords(
                        ctx = ctx,
                        items = listOf(
                            AIService.RuleKeywordInput(
                                note = remark,
                                categoryName = currentCategory,
                                billType = currentType
                            )
                        )
                    )
                    val result = keywords.firstOrNull()?.trim().orEmpty()
                    withContext(Dispatchers.Main) {
                        if (result.isNotEmpty()) {
                            etKeyword.setText(result)
                        } else {
                            Toast.makeText(ctx, ctx.getString(R.string.extract_failed), Toast.LENGTH_SHORT).show()
                        }
                    }
                } catch (e: Exception) {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(ctx, ctx.getString(R.string.extract_failed), Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
        // type
        val types = ctx.resources.getStringArray(R.array.bill_types)
        spType.adapter = ArrayAdapter<String>(ctx, android.R.layout.simple_spinner_item, types)
        (spType.adapter as ArrayAdapter<*>).setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        
        spType.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p0: AdapterView<*>?, p1: View?, position: Int, p3: Long) {
                if (categoryOnlyLearnMode) {
                    layoutAccount2.visibility = View.GONE
                    return
                }
                if (position == 2 || position == 3) {
                    layoutAccount2.visibility = View.VISIBLE
                } else {
                    layoutAccount2.visibility = View.GONE
                }
            }
            override fun onNothingSelected(p0: AdapterView<*>?) {}
        }

        // Accounts
        CoroutineScope(Dispatchers.IO).launch {
            val db = AppDatabase.getDatabase(ctx)
            val accounts = db.assetDao().getAllAssetsList()
                .filterNot { it.isArchived }
                .map { it.name }
            withContext(Dispatchers.Main) {
                val accAdapter = ArrayAdapter<String>(ctx, android.R.layout.simple_spinner_item, (listOf(ctx.getString(R.string.none)) + accounts).toTypedArray()).apply {
                    setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
                }
                spAccount1.adapter = accAdapter
                spAccount2.adapter = accAdapter

                var initType = rule?.targetType ?: defaultType ?: 0
                if (initType !in 0..5) initType = 0
                spType.setSelection(initType)

                val initCat = rule?.targetCategory ?: defaultCat ?: ""
                if (initCat.isNotEmpty()) tvCategory.text = initCat

                val initAcc1 = rule?.targetAccount1 ?: defaultAcc1 ?: ""
                var pos1 = accounts.indexOf(initAcc1) + 1
                if (pos1 > 0) spAccount1.setSelection(pos1)

                val initAcc2 = rule?.targetAccount2 ?: defaultAcc2 ?: ""
                var pos2 = accounts.indexOf(initAcc2) + 1
                if (pos2 > 0) spAccount2.setSelection(pos2)
            }
        }

        tvCategory.setOnClickListener {
            val currentType = if (spType.selectedItemPosition == 1) 1 else 0
            OverlayDialogs.showGridCategoryPicker(ctx, tvCategory.text.toString(), currentType) { selected ->
                tvCategory.text = selected.ifBlank { ctx.getString(R.string.tap_select_category) }
            }
        }

        switchEnabled.isChecked = rule?.isEnabled ?: true
        if (rule != null) {
            etKeyword.setText(rule.keyword)
        } else if (!defaultKeyword.isNullOrBlank()) {
            etKeyword.setText(defaultKeyword)
        }

        view.findViewById<TextView>(R.id.tv_dialog_title).text = if (rule == null) ctx.getString(R.string.add_rule_title) else ctx.getString(R.string.edit_rule_title)
        view.findViewById<TextView>(R.id.tv_dialog_subtitle).text = when {
            rule != null -> ctx.getString(R.string.edit_rule_subtitle)
            categoryOnlyLearnMode -> ctx.getString(R.string.add_rule_subtitle_learn)
            else -> ctx.getString(R.string.add_rule_subtitle)
        }

        val dialog = AlertDialog.Builder(themeCtx)
            .setView(view)
            .create()

        btnCancelRule.setOnClickListener {
            dialog.dismiss()
            onCancel?.invoke()
        }

        btnDeleteRule.visibility = if (rule != null && onDelete != null) View.VISIBLE else View.GONE
        btnDeleteRule.setOnClickListener {
            if (rule != null && onDelete != null) {
                val confirmDialog = AlertDialog.Builder(ctx)
                    .setTitle("确认删除规则")
                    .setMessage("确定要删除「${rule.keyword}」规则吗？")
                    .setPositiveButton(R.string.delete) { _, _ ->
                        onDelete(rule)
                        dialog.dismiss()
                    }
                    .setNegativeButton(R.string.cancel, null)
                    .create()
                OverlayDialogs.showPageCenterDialog(dialog = confirmDialog, ctx = ctx, isDanger = true)
            }
        }

        btnSaveRule.setOnClickListener {
            val keyword = etKeyword.text.toString().trim()
            if (keyword.isEmpty()) {
                Toast.makeText(ctx, ctx.getString(R.string.keyword_empty), Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }

            val finalType = spType.selectedItemPosition
            val finalCat = tvCategory.text.toString()
                .takeIf { it != ctx.getString(R.string.tap_select_category) && it.isNotBlank() }
                // 归一化到存储格式，顺带治愈历史遗留的 " > " / "/::/" 规则分类
                ?.let { CategoryNameNormalizer.normalizeForStorage(it) }
            val finalAcc1Str = spAccount1.selectedItem?.toString()
            val finalAcc1 = if (categoryOnlyLearnMode) {
                null
            } else if (finalAcc1Str == ctx.getString(R.string.none) || finalAcc1Str == null) {
                null
            } else {
                finalAcc1Str
            }
            val finalAcc2Str = spAccount2.selectedItem?.toString()
            val finalAcc2 = if (categoryOnlyLearnMode) {
                null
            } else if (finalAcc2Str == ctx.getString(R.string.none) || finalAcc2Str == null || (finalType != 2 && finalType != 3)) {
                null
            } else {
                finalAcc2Str
            }

            val keywords = keyword.split("，", ",").map { it.trim() }.filter { it.isNotEmpty() }
            for (kw in keywords) {
                val newRule = AiRule(
                    id = if (keywords.size == 1) (rule?.id ?: 0) else 0,
                    keyword = kw,
                    targetType = finalType,
                    targetCategory = finalCat,
                    targetAccount1 = finalAcc1,
                    targetAccount2 = finalAcc2,
                    isEnabled = switchEnabled.isChecked
                )
                onSave(newRule)
            }
            dialog.dismiss()
        }

        dialog.setOnCancelListener { onCancel?.invoke() }
        if (isOverlay) {
            OverlayDialogs.showOverlayCenterDialog(
                dialog = dialog,
                ctx = ctx,
                widthRatio = 0.92f,
                cancelOnTouchOutside = true,
                useSolidPanelBackground = true
            )
        } else {
            OverlayDialogs.showPageCenterDialog(
                dialog = dialog,
                ctx = ctx,
                widthRatio = 0.92f,
                cancelOnTouchOutside = true,
                useSolidPanelBackground = true
            )
        }
    }

    /**
     * 以 AccountingRule 统一契约展示规则详情与调整弹窗。
     */
    fun showRuleDialog(
        ctx: Context,
        rule: AccountingRule?,
        referenceText: String?,
        defaultKeyword: String? = null,
        defaultType: Int? = null,
        defaultCat: String? = null,
        defaultAcc1: String? = null,
        defaultAcc2: String? = null,
        isOverlay: Boolean = false,
        categoryOnlyLearnMode: Boolean = false,
        onSave: (AccountingRule) -> Unit,
        onDelete: ((AccountingRule) -> Unit)? = null,
        onCancel: (() -> Unit)? = null
    ) {
        val aiRule = rule?.let {
            AiRule(
                id = it.id.toInt(),
                keyword = it.keyword,
                targetType = it.targetType,
                targetCategory = it.targetCategory,
                targetAccount1 = it.targetAccount1,
                targetAccount2 = it.targetAccount2,
                isEnabled = it.enabled
            )
        }
        showDialog(
            ctx = ctx,
            rule = aiRule,
            referenceText = referenceText,
            defaultKeyword = defaultKeyword ?: rule?.keyword,
            defaultType = defaultType ?: rule?.targetType,
            defaultCat = defaultCat ?: rule?.targetCategory,
            defaultAcc1 = defaultAcc1 ?: rule?.targetAccount1,
            defaultAcc2 = defaultAcc2 ?: rule?.targetAccount2,
            isOverlay = isOverlay,
            categoryOnlyLearnMode = categoryOnlyLearnMode,
            onSave = { savedAiRule ->
                val now = System.currentTimeMillis()
                val updatedRule = (rule ?: AccountingRule(
                    id = 0L,
                    keyword = savedAiRule.keyword,
                    targetCategory = savedAiRule.targetCategory,
                    targetType = savedAiRule.targetType,
                    targetAccount1 = savedAiRule.targetAccount1,
                    targetAccount2 = savedAiRule.targetAccount2,
                    enabled = savedAiRule.isEnabled,
                    source = AccountingRule.Source.USER,
                    createdAt = now,
                    updatedAt = now
                )).copy(
                    keyword = savedAiRule.keyword,
                    targetCategory = savedAiRule.targetCategory,
                    targetType = savedAiRule.targetType,
                    targetAccount1 = savedAiRule.targetAccount1,
                    targetAccount2 = savedAiRule.targetAccount2,
                    enabled = savedAiRule.isEnabled,
                    updatedAt = now
                )
                onSave(updatedRule)
            },
            onDelete = if (onDelete != null && rule != null) {
                { onDelete(rule) }
            } else null,
            onCancel = onCancel
        )
    }

    /**
     * 规则修正操作单：更新/记住、删除旧规则、只改这次、撤销这次自动分类。
     */
    fun showCorrectionActionSheet(
        ctx: Context,
        message: String,
        hasExistingRule: Boolean,
        isOverlay: Boolean = false,
        onUpdate: () -> Unit,
        onDeleteRule: () -> Unit,
        onOnlyThisTime: () -> Unit,
        onUndo: () -> Unit,
        onCancel: () -> Unit = {},
    ) {
        val items = buildList {
            add(if (hasExistingRule) "更新规则" else "记住这次")
            if (hasExistingRule) add("删除旧规则")
            add("只改这次")
            add("撤销这次自动分类")
        }
        val themeCtx = ContextThemeWrapper(ctx, R.style.Theme_TapAccounting)
        val density = themeCtx.resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density + 0.5f).toInt()
        val selectable = TypedValue().also {
            themeCtx.theme.resolveAttribute(android.R.attr.selectableItemBackground, it, true)
        }.resourceId

        val container = LinearLayout(themeCtx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(8))
        }
        container.addView(TextView(themeCtx).apply {
            text = "处理这笔分类"
            textSize = 17f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(ContextCompat.getColor(themeCtx, R.color.text_primary))
        })
        container.addView(TextView(themeCtx).apply {
            text = message
            textSize = 13f
            setTextColor(ContextCompat.getColor(themeCtx, R.color.text_secondary))
            setLineSpacing(0f, 1.25f)
            setPadding(0, dp(8), 0, dp(10))
        })

        lateinit var dialog: AlertDialog
        items.forEach { label ->
            container.addView(TextView(themeCtx).apply {
                text = label
                textSize = 15f
                gravity = Gravity.CENTER_VERTICAL
                setTextColor(
                    if (label == "删除旧规则" || label == "撤销这次自动分类")
                        ContextCompat.getColor(themeCtx, R.color.danger_color)
                    else ContextCompat.getColor(themeCtx, R.color.text_primary)
                )
                setPadding(dp(4), dp(14), dp(4), dp(14))
                setBackgroundResource(selectable)
                isClickable = true
                setOnClickListener {
                    dialog.dismiss()
                    when (label) {
                        "更新规则", "记住这次" -> onUpdate()
                        "删除旧规则" -> onDeleteRule()
                        "只改这次" -> onOnlyThisTime()
                        "撤销这次自动分类" -> onUndo()
                    }
                }
            })
        }
        container.addView(TextView(themeCtx).apply {
            text = "取消"
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(ContextCompat.getColor(themeCtx, R.color.text_tertiary))
            setPadding(dp(4), dp(12), dp(4), dp(12))
            setBackgroundResource(selectable)
            isClickable = true
            setOnClickListener {
                dialog.dismiss()
                onCancel()
            }
        })

        dialog = AlertDialog.Builder(themeCtx)
            .setView(container)
            .setOnCancelListener { onCancel() }
            .create()

        if (isOverlay) {
            OverlayDialogs.showOverlayCenterDialog(
                dialog = dialog,
                ctx = ctx,
                widthRatio = 0.88f,
                cancelOnTouchOutside = true,
                useSolidPanelBackground = true,
            )
        } else {
            OverlayDialogs.showPageCenterDialog(
                dialog = dialog,
                ctx = ctx,
                widthRatio = 0.88f,
                cancelOnTouchOutside = true,
                useSolidPanelBackground = true,
            )
        }
    }

    /**
     * 规则修正冲突裁决确认弹窗。
     * 支持一键确定覆盖/新建，亦支持点击调整规则深入定制。
     */
    fun showCorrectionConfirmDialog(
        ctx: Context,
        message: String,
        keyword: String,
        targetCategory: String,
        existingRule: AccountingRule? = null,
        isOverlay: Boolean = false,
        onConfirmSave: () -> Unit,
        onCustomize: () -> Unit,
        onCancel: () -> Unit = {}
    ) {
        val themeCtx = ContextThemeWrapper(ctx, R.style.Theme_TapAccounting)
        val dialog = AlertDialog.Builder(themeCtx)
            .setTitle("分类规则")
            .setMessage(message)
            .setPositiveButton("确定") { d, _ ->
                d.dismiss()
                onConfirmSave()
            }
            .setNeutralButton("调整规则") { d, _ ->
                d.dismiss()
                onCustomize()
            }
            .setNegativeButton("取消") { d, _ ->
                d.dismiss()
                onCancel()
            }
            .setOnCancelListener { onCancel() }
            .create()

        if (isOverlay) {
            OverlayDialogs.showOverlayCenterDialog(
                dialog = dialog,
                ctx = ctx,
                widthRatio = 0.88f,
                cancelOnTouchOutside = true,
                useSolidPanelBackground = true
            )
        } else {
            OverlayDialogs.showPageCenterDialog(
                dialog = dialog,
                ctx = ctx,
                widthRatio = 0.88f,
                cancelOnTouchOutside = true,
                useSolidPanelBackground = true
            )
        }
    }
}

