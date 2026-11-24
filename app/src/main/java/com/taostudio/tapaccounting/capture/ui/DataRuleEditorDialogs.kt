package com.taostudio.tapaccounting.capture.ui

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Typeface
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.taostudio.tapaccounting.capture.bridge.CaptureBridgeClient
import com.taostudio.tapaccounting.capture.data.RuleBundleCodec
import com.taostudio.tapaccounting.capture.data.RuleBundleStore
import com.taostudio.tapaccounting.capture.parse.AutoAccountingRuleEngine
import com.taostudio.tapaccounting.capture.parse.RuleJsBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.Date
import java.util.Locale
import java.util.regex.Pattern

internal fun DataRuleViews.showJsRuleSettings(rule: RuleBundleCodec.Rule, bundle: RuleBundleCodec.Bundle) {
    val titles = RuleJsBuilder.extractWechatTitles(rule.js)
    val layout = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(8), dp(20), dp(8))
    }
    layout.addView(TextView(activity).apply {
        text = "这是 JS 规则。可修改规则名称和 common.parseWechat 的标题列表；复杂逻辑用「原始 JS」。"
        textSize = 11.5f
        setTextColor(CaptureUi.textMuted(activity))
        setPadding(0, 0, 0, dp(6))
    })
    val nameInput = addField(layout, "规则名称", "例如：微信亲属卡退款", rule.name)
    layout.addView(fieldLabel("标题匹配（每行一个；留空不修改）"))
    val titleInput = EditText(activity).apply {
        setText(titles?.joinToString("\n").orEmpty())
        hint = if (titles == null) {
            "这个 JS 没有可识别的标题数组，请用原始 JS 编辑"
        } else {
            "例如：退款到账通知\n亲属卡退款到账通知"
        }
        textSize = 12.5f
        typeface = Typeface.MONOSPACE
        gravity = Gravity.TOP
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        minLines = 3
        maxLines = 6
        isEnabled = titles != null
        setTextColor(CaptureUi.textPrimary(activity))
        setHintTextColor(CaptureUi.textMuted(activity))
        setPadding(dp(12), dp(9), dp(12), dp(9))
        background = CaptureUi.roundedBg(CaptureUi.bgSubtle(activity), dp(9), dp(1), CaptureUi.border(activity))
    }
    layout.addView(titleInput)
    layout.addView(TextView(activity).apply {
        text = "规则名含「退款」「还款」会影响本地账单类型；“到期/到账”等标题变体应加在标题匹配里。"
        textSize = 11f
        setTextColor(CaptureUi.textMuted(activity))
        setPadding(0, dp(4), 0, 0)
    })

    val dialog = AlertDialog.Builder(activity)
        .setTitle("规则设置 · ${rule.name}")
        .setView(ScrollView(activity).apply { addView(layout) })
        .setPositiveButton("保存", null)
        .setNeutralButton("原始 JS", null)
        .setNegativeButton("取消", null)
        .create()
    dialog.setOnShowListener {
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
            dialog.dismiss()
            showRawJsEditor(rule, bundle)
        }
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val name = nameInput.text?.toString()?.trim().orEmpty()
            if (name.isBlank()) {
                toast("规则名称不能为空")
                return@setOnClickListener
            }
            var updatedJs = rule.js
            val newTitles = titleInput.text?.toString()
                ?.lineSequence()
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                ?.toList()
                .orEmpty()
            if (titles != null && newTitles.isNotEmpty() && newTitles != titles) {
                val patched = RuleJsBuilder.replaceWechatTitles(rule.js, newTitles)
                if (patched == null) {
                    toast("没有找到可替换的标题数组，请用「原始 JS」修改")
                    return@setOnClickListener
                }
                updatedJs = patched
            }
            val updated = rule.copy(
                name = name,
                js = updatedJs,
                source = RuleBundleCodec.SOURCE_USER,
                creator = RuleBundleCodec.CREATOR_USER,
                updateAt = System.currentTimeMillis(),
            )
            dialog.dismiss()
            persistRule(updated, "已保存「${updated.name}」")
        }
    }
    dialog.show()
}

// ════════════════════════════════════════════════════════
//  自定义规则表单
// ════════════════════════════════════════════════════════

internal fun DataRuleViews.showRuleFormForSampleImpl(
    sampleJson: String,
    targetApp: String? = null,
    targetType: String? = null,
    targetName: String? = null,
    presetForm: RuleJsBuilder.RuleForm? = null,
    aiNotice: String? = null,
    bundle: RuleBundleCodec.Bundle = RuleBundleStore.load(activity),
) {
    val initial = presetForm ?: RuleJsBuilder.RuleForm(
        app = targetApp.orEmpty(),
        type = if (targetType?.equals(RuleBundleCodec.TYPE_NOTICE, ignoreCase = true) == true) {
            RuleBundleCodec.TYPE_NOTICE
        } else {
            RuleBundleCodec.TYPE_DATA
        },
        name = targetName.orEmpty(),
        enabled = true,
    )
    showRuleForm(existing = null, bundle = bundle, presetForm = initial, sampleJson = sampleJson, aiNotice = aiNotice)
}

internal fun DataRuleViews.showRuleForm(
    existing: RuleBundleCodec.Rule?,
    bundle: RuleBundleCodec.Bundle,
    presetForm: RuleJsBuilder.RuleForm? = null,
    sampleJson: String? = null,
    aiNotice: String? = null,
) {
    val initial = presetForm ?: (existing?.let { rule ->
        RuleJsBuilder.RuleForm.fromMeta(rule.meta)?.copy(
            app = rule.app,
            type = rule.type,
            name = rule.name,
            enabled = rule.enabled,
        )
    } ?: RuleJsBuilder.RuleForm(
        app = "",
        type = RuleBundleCodec.TYPE_DATA,
        name = "",
        enabled = true,
    ))

    var selectedType = RuleJsBuilder.normalizeType(initial.type)
    var selectedBillType = RuleJsBuilder.normalizeBillType(initial.billType)

    val layout = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(8), dp(20), dp(8))
    }
    val scroll = ScrollView(activity).apply { addView(layout) }

    if (!aiNotice.isNullOrBlank()) {
        val isSuccess = aiNotice.startsWith("✓")
        layout.addView(TextView(activity).apply {
            text = aiNotice
            textSize = 12.5f
            setTextColor(if (isSuccess) CaptureUi.success(activity) else CaptureUi.warning(activity))
            background = CaptureUi.roundedBg(
                if (isSuccess) CaptureUi.successSoft(activity) else CaptureUi.warningSoft(activity),
                dp(8),
                dp(1),
                if (isSuccess) CaptureUi.successBorder(activity) else CaptureUi.warningBorder(activity),
            )
            setPadding(dp(12), dp(8), dp(12), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(10) }
        })
    }

    val etApp = addField(layout, "应用包名", "com.tencent.mm / com.eg.android.AlipayGphone", initial.app)
    val etName = addField(layout, "规则名称", "例如：微信零钱付款", initial.name)

    layout.addView(fieldLabel("类型（数据 / 通知）"))
    val typeRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
    val dataChip = choiceChip("数据（DATA）") {}
    val noticeChip = choiceChip("通知（NOTICE）") {}
    typeRow.addView(dataChip, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
    typeRow.addView(noticeChip, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
    layout.addView(typeRow)

    layout.addView(fieldLabel("账单类型"))
    val billRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
    val expendChip = choiceChip("支出") {}
    val incomeChip = choiceChip("收入") {}
    val transferChip = choiceChip("转账") {}
    billRow.addView(expendChip, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
    billRow.addView(incomeChip, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
    billRow.addView(transferChip, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
    layout.addView(billRow)

    val etPattern = addField(
        layout,
        "正则表达式",
        "例如：支付￥(\\d+\\.\\d{2}).*?商户：(.*?)，",
        initial.pattern,
        singleLine = false,
    )
    val etAmount = addField(layout, "金额（捕获组，如 \$1）", "\$1 表示第 1 个括号；也可填固定金额", initial.amountField)
    val etMerchant = addField(layout, "商户（捕获组或固定值）", "如 \$2", initial.merchantField)
    val etItem = addField(layout, "商品（捕获组或固定值）", "如 \$3", initial.itemField)
    val etFrom = addField(layout, "转出账户", "如 \$4 或 微信零钱", initial.accountFromField)
    val etTo = addField(layout, "转入账户", "转账必填；支出/收入可留空", initial.accountToField)
    val etFee = addField(layout, "手续费", "如 \$5；留空为 0", initial.feeField)
    val etCurrency = addField(layout, "币种", "如 \$6；留空默认 CNY", initial.currencyField)
    val etTime = addField(layout, "时间", "如 \$7（支持时间戳或日期文本）；留空用当前时间", initial.timeField)

    val enabledBox = CheckBox(activity).apply {
        text = "保存后立即启用"
        textSize = 13f
        isChecked = initial.enabled
        setTextColor(CaptureUi.textSecondary(activity))
        setPadding(0, dp(8), 0, 0)
    }
    layout.addView(enabledBox)

    val formHint = TextView(activity).apply {
        text = "保存后生成 var rule_x = {...}，付款时优先跑「我的」规则。规则名含「退款」「还款」会影响本地账单类型。"
        textSize = 11.5f
        setTextColor(CaptureUi.textMuted(activity))
        setPadding(0, dp(4), 0, dp(8))
    }
    layout.addView(formHint)

    var formDialog: AlertDialog? = null
    val testRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }

    if (!sampleJson.isNullOrBlank()) {
        testRow.addView(
            CaptureUi.button(
                activity = activity,
                text = "AI 解析",
                textColor = CaptureUi.aiTeal(activity),
                bgColor = CaptureUi.aiTealSoft(activity),
                strokeColor = CaptureUi.aiTealBorder(activity),
                textSizeSp = 12f,
            ) {
                formDialog?.dismiss()
                generateRuleWithAi(
                    sampleJson = sampleJson,
                    targetApp = etApp.text?.toString(),
                    targetType = selectedType,
                    bundle = bundle,
                )
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.9f).apply { marginEnd = dp(6) },
        )
    }

    testRow.addView(
        CaptureUi.button(
            activity = activity,
            text = "测试字段",
            textColor = CaptureUi.success(activity),
            bgColor = CaptureUi.successSoft(activity),
            strokeColor = CaptureUi.successBorder(activity),
            textSizeSp = 12f,
        ) {
            val draft = buildRuleFromForm(
                existing = existing,
                bundle = bundle,
                form = readForm(
                    etApp, etName, selectedType, selectedBillType, etPattern, etAmount,
                    etMerchant, etItem, etFrom, etTo, etFee, etCurrency, etTime,
                    enabledBox.isChecked, initial.ignoreCase,
                ),
            )
            if (draft != null) showRuleTestDialog(draft, bundle.common, sampleJson = sampleJson)
        },
        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) },
    )
    testRow.addView(
        CaptureUi.button(
            activity = activity,
            text = "改原始 JS",
            textColor = CaptureUi.textSecondary(activity),
            bgColor = CaptureUi.bgSubtle(activity),
            strokeColor = CaptureUi.border(activity),
            textSizeSp = 12f,
        ) {
            val draft = buildRuleFromForm(
                existing = existing,
                bundle = bundle,
                form = readForm(
                    etApp, etName, selectedType, selectedBillType, etPattern, etAmount,
                    etMerchant, etItem, etFrom, etTo, etFee, etCurrency, etTime,
                    enabledBox.isChecked, initial.ignoreCase,
                ),
            )
            if (draft != null) {
                // 关掉表单，避免用户改完原始 JS 后又点表单“保存”把修改覆盖掉。
                formDialog?.dismiss()
                showRawJsEditor(draft, bundle)
            }
        },
        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
    )
    layout.addView(testRow)

    if (!sampleJson.isNullOrBlank()) {
        val aiChatBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = CaptureUi.roundedBg(CaptureUi.aiTealSoft(activity), dp(12), dp(1), CaptureUi.aiTealBorder(activity))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(12) }
        }
        aiChatBox.addView(TextView(activity).apply {
            text = "规则不对？跟 AI 对话微调（说人话告诉它哪里错了）："
            textSize = 12f
            setTextColor(CaptureUi.aiTeal(activity))
            setTypeface(typeface, Typeface.BOLD)
        })
        val chatInputRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, 0)
        }
        val etChatFeedback = EditText(activity).apply {
            hint = "如：金额抓错了，应抓第2个括号；商户是星巴克"
            textSize = 12f
            isSingleLine = true
            setTextColor(CaptureUi.textPrimary(activity))
            setHintTextColor(CaptureUi.textMuted(activity))
            background = CaptureUi.roundedBg(CaptureUi.bgSurface(activity), dp(8), dp(1), CaptureUi.border(activity))
            setPadding(dp(8), dp(6), dp(8), dp(6))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) }
        }
        chatInputRow.addView(etChatFeedback)
        chatInputRow.addView(
            CaptureUi.button(
                activity = activity,
                text = "发送纠错",
                textColor = CaptureUi.onBrand(activity),
                bgColor = CaptureUi.aiTeal(activity),
                textSizeSp = 11.5f,
                paddingH = 10,
                paddingV = 6,
            ) {
                val prompt = etChatFeedback.text?.toString()?.trim().orEmpty()
                if (prompt.isBlank()) {
                    toast("请输入修改意见，例如：金额抓错了")
                    return@button
                }
                formDialog?.dismiss()
                generateRuleWithAi(
                    sampleJson = sampleJson,
                    targetApp = etApp.text?.toString(),
                    targetType = selectedType,
                    userInstruction = prompt,
                    currentPattern = etPattern.text?.toString(),
                    bundle = bundle,
                )
            }
        )
        aiChatBox.addView(chatInputRow)
        layout.addView(aiChatBox)
    }

    fun refreshChoices() {
        styleChoice(dataChip, selectedType == RuleBundleCodec.TYPE_DATA)
        styleChoice(noticeChip, selectedType == RuleBundleCodec.TYPE_NOTICE)
        styleChoice(expendChip, selectedBillType == RuleJsBuilder.BILL_EXPEND)
        styleChoice(incomeChip, selectedBillType == RuleJsBuilder.BILL_INCOME)
        styleChoice(transferChip, selectedBillType == RuleJsBuilder.BILL_TRANSFER)
    }
    dataChip.setOnClickListener {
        selectedType = RuleBundleCodec.TYPE_DATA
        refreshChoices()
    }
    noticeChip.setOnClickListener {
        selectedType = RuleBundleCodec.TYPE_NOTICE
        refreshChoices()
    }
    expendChip.setOnClickListener {
        selectedBillType = RuleJsBuilder.BILL_EXPEND
        refreshChoices()
    }
    incomeChip.setOnClickListener {
        selectedBillType = RuleJsBuilder.BILL_INCOME
        refreshChoices()
    }
    transferChip.setOnClickListener {
        selectedBillType = RuleJsBuilder.BILL_TRANSFER
        refreshChoices()
    }
    refreshChoices()

    val dialog = AlertDialog.Builder(activity)
        .setTitle(if (existing == null) "新建数据规则" else "编辑数据规则")
        .setView(scroll)
        .setPositiveButton("保存", null)
        .setNegativeButton("取消", null)
        .create()

    formDialog = dialog
    dialog.setOnShowListener {
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val form = readForm(
                etApp, etName, selectedType, selectedBillType, etPattern, etAmount,
                etMerchant, etItem, etFrom, etTo, etFee, etCurrency, etTime,
                enabledBox.isChecked, initial.ignoreCase,
            )
            val error = validateForm(form)
            if (error != null) {
                toast(error)
                return@setOnClickListener
            }
            val rule = buildRuleFromForm(existing, bundle, form)
            if (rule == null) {
                toast("生成规则失败，请检查字段")
                return@setOnClickListener
            }
            dialog.dismiss()
            persistRule(rule, "已保存「${rule.name}」，付款时立即生效")
        }
    }
    dialog.show()
}

internal fun DataRuleViews.generateRuleWithAiImpl(
    sampleJson: String,
    targetApp: String? = null,
    targetType: String? = null,
    userInstruction: String? = null,
    currentPattern: String? = null,
    bundle: RuleBundleCodec.Bundle = RuleBundleStore.load(activity),
) {
    val titleText = if (userInstruction.isNullOrBlank()) "AI 正在分析数据" else "AI 正在微调规则"
    val msgText = if (userInstruction.isNullOrBlank()) {
        "正在调用大模型分析原始数据，生成泛化正则与字段映射…"
    } else {
        "正在根据您的反馈意见微调正则表达式与捕获组…"
    }
    val progress = AlertDialog.Builder(activity)
        .setTitle(titleText)
        .setMessage(msgText)
        .setCancelable(false)
        .create()
    progress.show()

    scope.launch {
        val bridge = CaptureBridgeClient(activity)
        val appPkg = targetApp?.takeIf { it.isNotBlank() } ?: "com.tencent.mm"
        val type = targetType?.takeIf { it.isNotBlank() } ?: RuleBundleCodec.TYPE_DATA
        val result = withContext(Dispatchers.IO) {
            bridge.generateRule(
                app = appPkg,
                type = type,
                rawJson = sampleJson,
                userInstruction = userInstruction,
                currentPattern = currentPattern,
            )
        }
        progress.dismiss()

        if (!result.ok || result.rule == null) {
            AlertDialog.Builder(activity)
                .setTitle("AI 生成规则失败")
                .setMessage(result.error ?: "AI 未能生成有效规则，请检查网络或 AI 配置。\n\n是否改用手动编写规则？")
                .setPositiveButton("手动编写") { _, _ ->
                    showRuleFormForSample(sampleJson, targetApp, targetType, null, bundle = bundle)
                }
                .setNegativeButton("取消", null)
                .show()
            return@launch
        }

        val r = result.rule
        var form = aiRuleToForm(r, appPkg, type)
        var testResult = testAiForm(form, sampleJson, bundle)

        // 首次生成失败/有生产风险时，带测试反馈自动回炉一次；仍失败再交给用户。
        if (!testResult.valid && userInstruction.isNullOrBlank() && form.pattern.isNotBlank()) {
            val retryInstruction = buildString {
                append("上一版规则在真实样本上未通过生产校验。")
                append("原因：").append(testResult.warning ?: testResult.error ?: "未命中")
                append("\n请修正 pattern 或字段映射；pattern 必须匹配扁平文本，不要使用 \\n。")
            }
            val retry = withContext(Dispatchers.IO) {
                bridge.generateRule(
                    app = appPkg,
                    type = type,
                    rawJson = sampleJson,
                    userInstruction = retryInstruction,
                    currentPattern = form.pattern,
                )
            }
            if (retry.ok && retry.rule != null) {
                form = aiRuleToForm(retry.rule, appPkg, type)
                testResult = testAiForm(form, sampleJson, bundle)
            }
        }

        val notice = when {
            testResult.valid && testResult.warning == null -> {
                val fieldSummary = testResult.fields.take(4).joinToString("，") { "${it.first}: ${it.second}" }
                "✓ AI 规则已在当前样本上验证通过！${if (fieldSummary.isNotEmpty()) fieldSummary else "已成功提取字段"}\n请核对字段后保存。"
            }
            testResult.matched -> {
                "⚠️ AI 规则命中了，但生产链路有风险：${testResult.warning ?: "字段不完整"}\n请修正后再保存。"
            }
            else -> {
                val err = testResult.error?.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
                "⚠️ AI 生成了规则骨架，但在当前样本上尚未成功匹配$err，请检查并微调正则表达式。"
            }
        }

        showRuleFormForSample(
            sampleJson = sampleJson,
            targetApp = appPkg,
            targetType = type,
            targetName = form.name,
            presetForm = form,
            aiNotice = notice,
            bundle = bundle,
        )
    }
}

internal fun DataRuleViews.aiRuleToForm(
    rule: JSONObject,
    appPkg: String,
    type: String,
): RuleJsBuilder.RuleForm = RuleJsBuilder.RuleForm(
    app = appPkg,
    type = type,
    name = rule.optString("name", "AI 生成规则"),
    enabled = true,
    pattern = rule.optString("pattern"),
    billType = RuleJsBuilder.normalizeBillType(rule.optString("billType", RuleJsBuilder.BILL_EXPEND)),
    amountField = rule.optString("amountField", "$1"),
    merchantField = rule.optString("merchantField"),
    itemField = rule.optString("itemField"),
    accountFromField = rule.optString("accountFromField"),
    accountToField = rule.optString("accountToField"),
    feeField = rule.optString("feeField", "0"),
    currencyField = rule.optString("currencyField", "CNY"),
    timeField = rule.optString("timeField"),
    ignoreCase = true,
)

internal fun DataRuleViews.testAiForm(
    form: RuleJsBuilder.RuleForm,
    sampleJson: String,
    bundle: RuleBundleCodec.Bundle,
): AutoAccountingRuleEngine.RuleTestResult {
    if (form.pattern.isBlank()) {
        return AutoAccountingRuleEngine.RuleTestResult(
            matched = false,
            error = "AI 返回的正则为空",
        )
    }
    val draftJs = RuleJsBuilder.buildJs(form, "rule_test_ai")
    return AutoAccountingRuleEngine.testRule(
        common = bundle.common,
        js = draftJs,
        systemRuleName = "rule_test_ai",
        rawJson = sampleJson,
        ruleName = form.name,
        isUser = true,
    )
}

internal fun DataRuleViews.readForm(
    etApp: EditText,
    etName: EditText,
    type: String,
    billType: String,
    etPattern: EditText,
    etAmount: EditText,
    etMerchant: EditText,
    etItem: EditText,
    etFrom: EditText,
    etTo: EditText,
    etFee: EditText,
    etCurrency: EditText,
    etTime: EditText,
    enabled: Boolean,
    ignoreCase: Boolean,
): RuleJsBuilder.RuleForm = RuleJsBuilder.RuleForm(
    app = etApp.text?.toString()?.trim().orEmpty(),
    type = type,
    name = etName.text?.toString()?.trim().orEmpty(),
    enabled = enabled,
    pattern = etPattern.text?.toString()?.trim().orEmpty(),
    billType = billType,
    amountField = etAmount.text?.toString()?.trim().orEmpty(),
    merchantField = etMerchant.text?.toString()?.trim().orEmpty(),
    itemField = etItem.text?.toString()?.trim().orEmpty(),
    accountFromField = etFrom.text?.toString()?.trim().orEmpty(),
    accountToField = etTo.text?.toString()?.trim().orEmpty(),
    feeField = etFee.text?.toString()?.trim().orEmpty(),
    currencyField = etCurrency.text?.toString()?.trim().orEmpty(),
    timeField = etTime.text?.toString()?.trim().orEmpty(),
    ignoreCase = ignoreCase,
)

internal fun DataRuleViews.validateForm(form: RuleJsBuilder.RuleForm): String? {
    if (form.app.isBlank() || !form.app.contains('.')) return "应用包名不能为空，且应包含包名点号"
    if (form.name.isBlank()) return "规则名称不能为空"
    if (form.pattern.isBlank()) return "正则表达式不能为空"
    if (form.amountField.isBlank()) return "金额捕获组不能为空（如 \$1）"
    return try {
        Pattern.compile(form.pattern)
        null
    } catch (t: Throwable) {
        "正则表达式无效：${t.message ?: t.javaClass.simpleName}"
    }
}

internal fun DataRuleViews.buildRuleFromForm(
    existing: RuleBundleCodec.Rule?,
    bundle: RuleBundleCodec.Bundle,
    form: RuleJsBuilder.RuleForm,
): RuleBundleCodec.Rule? {
    val ruleName = existing?.systemRuleName?.takeIf {
        RuleBundleCodec.Rule.isValidRuleName(it)
    } ?: nextRuleName(bundle, RuleJsBuilder.newRuleName())
    val normalized = form.copy(
        app = form.app.trim().lowercase(Locale.US),
        name = form.name.trim(),
        type = RuleJsBuilder.normalizeType(form.type),
        billType = RuleJsBuilder.normalizeBillType(form.billType),
    )
    return try {
        val js = RuleJsBuilder.buildJs(normalized, ruleName)
        RuleBundleCodec.Rule(
            app = normalized.app,
            type = normalized.type,
            name = normalized.name,
            enabled = normalized.enabled,
            js = js,
            systemRuleName = ruleName,
            source = RuleBundleCodec.SOURCE_USER,
            creator = RuleBundleCodec.CREATOR_USER,
            id = existing?.id ?: 0L,
            updateAt = System.currentTimeMillis(),
            meta = normalized.toMeta(),
        )
    } catch (t: Throwable) {
        null
    }
}

// ════════════════════════════════════════════════════════
//  原始 JS 编辑与样本测试
// ════════════════════════════════════════════════════════

internal fun DataRuleViews.showRawJsEditor(rule: RuleBundleCodec.Rule, bundle: RuleBundleCodec.Bundle) {
    val layout = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(8), dp(20), dp(8))
    }
    layout.addView(TextView(activity).apply {
        text = "变量名 ${rule.systemRuleName}。保存后引擎会执行 JSON.stringify(${rule.systemRuleName}.get(data))；请保留 .get(data) 返回对象。"
        textSize = 11.5f
        setTextColor(CaptureUi.textMuted(activity))
        setPadding(0, 0, 0, dp(6))
    })
    val editor = EditText(activity).apply {
        setText(rule.js)
        textSize = 12f
        typeface = Typeface.MONOSPACE
        gravity = Gravity.TOP
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        minLines = 12
        maxLines = 18
        setTextColor(CaptureUi.textPrimary(activity))
        setPadding(dp(12), dp(10), dp(12), dp(10))
        background = CaptureUi.roundedBg(CaptureUi.bgSubtle(activity), dp(10), dp(1), CaptureUi.border(activity))
    }
    layout.addView(editor)
    val testButton = CaptureUi.button(
        activity = activity,
        text = "用样本测试当前 JS",
        textColor = CaptureUi.success(activity),
        bgColor = CaptureUi.successSoft(activity),
        strokeColor = CaptureUi.successBorder(activity),
        textSizeSp = 12.5f,
    ) {
        val draft = rule.copy(js = editor.text?.toString().orEmpty())
        showRuleTestDialog(draft, bundle.common)
    }.apply {
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(8) }
    }
    layout.addView(testButton)

    val dialog = AlertDialog.Builder(activity)
        .setTitle("原始 JS · ${rule.name}")
        .setView(ScrollView(activity).apply { addView(layout) })
        .setPositiveButton("保存", null)
        .setNegativeButton("取消", null)
        .create()
    dialog.setOnShowListener {
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val js = editor.text?.toString()?.trim().orEmpty()
            if (js.isBlank()) {
                toast("JS 不能为空")
                return@setOnClickListener
            }
            val updated = rule.copy(
                js = js,
                source = RuleBundleCodec.SOURCE_USER,
                creator = RuleBundleCodec.CREATOR_USER,
                meta = null,
                updateAt = System.currentTimeMillis(),
            )
            dialog.dismiss()
            persistRule(updated, "已保存「${updated.name}」的原始 JS")
        }
    }
    dialog.show()
}

internal fun DataRuleViews.showRuleTestDialog(rule: RuleBundleCodec.Rule, common: String, sampleJson: String? = null) {
    val layout = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(8), dp(20), dp(8))
    }
    layout.addView(TextView(activity).apply {
        text = "粘贴一笔真实 raw JSON（hook 投递的 data）。测试只读，不影响现有规则。"
        textSize = 11.5f
        setTextColor(CaptureUi.textMuted(activity))
        setPadding(0, 0, 0, dp(6))
    })
    val sampleInput = EditText(activity).apply {
        setText(sampleJson?.takeIf { it.isNotBlank() } ?: defaultSample(rule))
        textSize = 12f
        typeface = Typeface.MONOSPACE
        gravity = Gravity.TOP
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        minLines = 5
        maxLines = 8
        setTextColor(CaptureUi.textPrimary(activity))
        setPadding(dp(12), dp(10), dp(12), dp(10))
        background = CaptureUi.roundedBg(CaptureUi.bgSubtle(activity), dp(10), dp(1), CaptureUi.border(activity))
    }
    layout.addView(sampleInput)
    val sampleHint = TextView(activity).apply {
        text = if (sampleJson.isNullOrBlank()) {
            "当前是合成样本；系统规则/标题变体建议载入最近真实事件。"
        } else {
            "使用当前事件作为真实样本。"
        }
        textSize = 11f
        setTextColor(CaptureUi.textMuted(activity))
        setPadding(0, dp(3), 0, dp(2))
    }
    layout.addView(sampleHint)
    layout.addView(
        CaptureUi.button(
            activity = activity,
            text = "载入最近一条同应用/同类型真实事件",
            textColor = CaptureUi.brand(activity),
            bgColor = CaptureUi.brandSoft(activity),
            strokeColor = CaptureUi.brandBorder(activity),
            textSizeSp = 12f,
        ) {
            sampleHint.text = "正在查找最近事件…"
            scope.launch {
                val event = recentEventForRule(rule)
                if (event == null) {
                    sampleHint.text = "没有找到同应用/同类型的真实事件；请手动粘贴。"
                } else {
                    sampleInput.setText(event.rawJson)
                    sampleHint.text = "已载入 ${dateFormat.format(Date(event.receivedAt))} 的真实事件；标题/来源/报文形状都以它为准。"
                }
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(6) }
        },
    )
    val resultView = TextView(activity).apply {
        text = "点下方按钮运行 QuickJS 测试。"
        textSize = 12f
        setTextColor(CaptureUi.textSecondary(activity))
        setLineSpacing(0f, 1.2f)
        setPadding(0, dp(10), 0, dp(4))
    }
    layout.addView(
        CaptureUi.button(
            activity = activity,
            text = "运行样本测试",
            textColor = CaptureUi.onBrand(activity),
            bgColor = CaptureUi.brand(activity),
            textSizeSp = 12.5f,
        ) {
            val sample = sampleInput.text?.toString().orEmpty()
            if (sample.isBlank()) {
                toast("请先粘贴样本 JSON")
            } else if (rule.js.contains("parseWechat") && !sample.contains("\"mMap\"")) {
                resultView.text = "✗ 这条规则需要微信 mMap 报文（{\"mMap\":{...}}）；当前样本不是。\n请点「载入最近一条同应用/同类型真实事件」，或粘贴真实通知。"
            } else {
                resultView.text = "运行中…"
                scope.launch {
                    val result = withContext(Dispatchers.IO) {
                        AutoAccountingRuleEngine.testRule(
                            common = common,
                            js = rule.js,
                            systemRuleName = rule.systemRuleName,
                            rawJson = sample,
                            ruleName = rule.name,
                            isUser = rule.isUser,
                        )
                    }
                    resultView.text = formatTestResult(result)
                }
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8) }
        },
    )
    layout.addView(resultView)

    AlertDialog.Builder(activity)
        .setTitle("样本测试 · ${rule.name}")
        .setView(ScrollView(activity).apply { addView(layout) })
        .setPositiveButton("关闭", null)
        .show()
}

internal fun DataRuleViews.formatTestResult(result: AutoAccountingRuleEngine.RuleTestResult): String {
    if (result.error != null) return "✗ ${result.error}"
    if (!result.matched) return "未命中：规则返回 null/undefined；如果是用户规则，已尝试原始 JSON 和扁平文本。"
    return buildString {
        append(
            when {
                !result.valid -> "⚠️ 命中，但生产链路不会接受\n"
                result.warning != null -> "⚠️ 命中，有风险\n"
                else -> "✓ 命中，生产链路可接受\n"
            },
        )
        result.matchedInput?.let {
            append("· 匹配输入：").append(
                when (it) {
                    "converted" -> "扁平文本（DataConvert）"
                    "text" -> "正文投影（保留换行）"
                    else -> "原始 JSON"
                },
            ).append('\n')
        }
        result.localTypeLabel?.let { append("· 本地类型：").append(it).append('\n') }
        result.warning?.takeIf { it.isNotBlank() }?.let { append("· 风险：").append(it).append('\n') }
        append("· 解析字段：\n")
        result.fields.forEach { (label, value) ->
            append("  ").append(label).append("：").append(value).append('\n')
        }
        result.output?.let { output ->
            append("\n原始输出：\n").append(output.take(500))
        }
    }
}

internal fun DataRuleViews.defaultSample(rule: RuleBundleCodec.Rule): String {
    val name = rule.name
    val js = rule.js

    // 1. 通知规则（NOTICE）：提取 expectedTitle 与 regex 动态生成精准匹配报文
    if (rule.type == RuleBundleCodec.TYPE_NOTICE) {
        val titleMatch = Regex("""expectedTitle:\s*(?:\["([^"]+)"|"([^"]+)")""").find(js)
        val title = titleMatch?.let { it.groupValues[1].ifEmpty { it.groupValues[2] } }
            ?: name.substringBefore(" ").substringBefore("消费").substringBefore("通知")
        val sampleText = when {
            name.contains("还款") -> "您尾号1234卡于本月还款成功人民币12.34元"
            name.contains("退款") -> "您的退款人民币12.34元已到账"
            name.contains("转账") -> "向张三转账人民币12.34元成功"
            name.contains("红包") -> "收到红包12.34元"
            name.contains("定存") || name.contains("理财") -> "买入理财产品12.34元成功"
            name.contains("扣费") || js.contains("扣费") -> "已扣费¥12.34"
            else -> "已支付¥12.34，向测试商户付款成功"
        }
        return """{"title":"$title","text":"$sampleText","tickerText":"$sampleText","postTime":${System.currentTimeMillis()}}"""
    }

    // 2. 微信数据规则
    if (rule.app == "com.tencent.mm") {
        return when {
            name.contains("转账") ->
                """{"type":"transfer","isSend":1,"hookerUser":"好友","cachedPayTools":"零钱","content":"{\"msg\":{\"appmsg\":{\"wcpayinfo\":{\"feedesc\":\"￥12.34\",\"pay_memo\":\"测试转账\",\"paysubtype\":1}}}}","t":${System.currentTimeMillis()}}"""
            name.contains("红包") ->
                """{"type":"red_package","isSend":1,"hookerUser":"群友","content":"{\"msg\":{\"appmsg\":{\"wcpayinfo\":{\"feedesc\":\"￥6.66\",\"paysubtype\":1}}}}","t":${System.currentTimeMillis()}}"""
            name.contains("群收款") ->
                """{"type":"aa","isSend":1,"hookerUser":"组织者","content":"{\"msg\":{\"appmsg\":{\"wcpayinfo\":{\"feedesc\":\"￥25.00\",\"paysubtype\":1}}}}","t":${System.currentTimeMillis()}}"""
            name.contains("公交") ->
                """{"type":"bus","fee":"12.34","channel":"微信公交","display_name":"乘车码扣费","t":${System.currentTimeMillis()}}"""
            name.contains("退款") ->
                """{"mMap":{"description":"退款金额¥12.34\n商户名称美团平台商户\n退款方式退回支付卡(农业银行3077)\n到账时间2026年11月6日 22:30:43","title":"退款到账通知","display_name":"微信支付","source":"微信支付","t":${System.currentTimeMillis()}}}"""
            name.contains("公众号") ->
                """{"title":"${name.removePrefix("微信公众号")}","digest":"您于近期消费人民币12.34元","content":"您于近期消费人民币12.34元","t":${System.currentTimeMillis()}}"""
            else ->
                """{"mMap":{"description":"使用零钱支付¥12.34","source":"微信支付","title":"已支付¥12.34","display_name":"测试商户","t":${System.currentTimeMillis()}}}"""
        }
    }

    // 3. 支付宝数据规则
    if (rule.app.contains("alipay", ignoreCase = true)) {
        return when {
            name.contains("账单列表") ->
                """[{"money":"-12.34","shopName":"测试商户","consumeTitle":"测试商品","time":"2026-04-12 12:00:00"}]"""
            name.contains("付款码") ->
                """[{"pl":"{\"sdkBizData\":\"{\\\"fee\\\":\\\"12.34\\\",\\\"shopName\\\":\\\"便利店\\\",\\\"payTools\\\":\\\"花呗\\\"}\"}"}]"""
            name.contains("退款") ->
                """{"content":"{\"content\":\"退款成功￥12.34\",\"title\":\"退款通知\",\"shopName\":\"淘宝商户\",\"payTools\":\"花呗\"}"}"""
            name.contains("收款") || name.contains("收钱码") ->
                """{"content":"{\"content\":\"二维码收款到账12.34元\",\"title\":\"收钱码到账通知\",\"money\":\"12.34\",\"payTools\":\"余额\"}"}"""
            name.contains("红包") ->
                """{"content":"{\"content\":\"收到现金红包6.66元\",\"title\":\"红包通知\",\"money\":\"6.66\",\"payTools\":\"余额\"}"}"""
            else ->
                """{"content":"{\"content\":\"付款成功￥12.34\",\"money\":\"12.34\",\"shopName\":\"便利店\",\"payTools\":\"余额宝\",\"title\":\"付款成功\"}"}"""
        }
    }

    // 4. 银行/短信/其他通知
    return """{"title":"交易提醒","text":"您尾号1234卡于近期消费人民币12.34元【测试银行】","sender":"95555"}"""
}
