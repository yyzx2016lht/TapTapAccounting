package com.taostudio.tapaccounting.capture.ui

import android.app.Dialog
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import com.taostudio.tapaccounting.R
import com.taostudio.tapaccounting.capture.bridge.CaptureBridgeClient
import com.taostudio.tapaccounting.capture.data.RuleBundleCodec
import com.taostudio.tapaccounting.capture.data.RuleBundleStore
import com.taostudio.tapaccounting.capture.parse.AutoAccountingRuleEngine
import com.taostudio.tapaccounting.capture.parse.RuleJsBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.Date
import java.util.Locale
import java.util.regex.Pattern

internal fun DataRuleViews.showJsRuleSettings(
    rule: RuleBundleCodec.Rule,
    bundle: RuleBundleCodec.Bundle,
) {
    var sheetDialog: Dialog? = null
    val titles = RuleJsBuilder.extractWechatTitles(rule.js)

    val root = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
    }
    val headerBox = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(18), dp(4), dp(18), dp(10))
    }
    headerBox.addView(CaptureUi.sheetHandle(activity))
    headerBox.addView(
        CaptureUi.sheetHeader(
            activity = activity,
            title = "规则设置",
            subtitle = rule.name,
        ) { sheetDialog?.dismiss() },
    )
    root.addView(headerBox)

    val layout = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(18), dp(4), dp(18), dp(14))
    }
    layout.addView(TextView(activity).apply {
        text = "这是 JS 规则。可修改规则名称和 common.parseWechat 的标题列表；复杂逻辑请用「原始 JS」。"
        textSize = 12f
        setTextColor(CaptureUi.textSecondary(activity))
        setLineSpacing(0f, 1.25f)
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
        background = CaptureUi.roundedBg(CaptureUi.bgSubtle(activity), dp(10), dp(1), CaptureUi.border(activity))
    }
    layout.addView(titleInput)
    layout.addView(TextView(activity).apply {
        text = "规则名含「退款」「还款」会影响本地账单类型；“到期/到账”等标题变体应加在标题匹配里。"
        textSize = 11f
        setTextColor(CaptureUi.textMuted(activity))
        setLineSpacing(0f, 1.2f)
        setPadding(0, dp(6), 0, 0)
    })

    val scroll = ScrollView(activity).apply {
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            0,
            1f,
        )
        addView(layout)
    }
    root.addView(scroll)

    root.addView(View(activity).apply {
        setBackgroundColor(CaptureUi.divider(activity))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
    })
    val footer = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(18), dp(10), dp(18), dp(14))
    }
    footer.addView(
        CaptureUi.button(
            activity = activity,
            text = "原始 JS",
            textColor = CaptureUi.textSecondary(activity),
            bgColor = CaptureUi.bgSubtle(activity),
            strokeColor = CaptureUi.border(activity),
            radiusDp = 11,
            paddingH = 12,
            paddingV = 10,
            textSizeSp = 13f,
        ) {
            sheetDialog?.dismiss()
            showRawJsEditor(rule, bundle)
        },
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginEnd = dp(8)
        },
    )
    footer.addView(
        CaptureUi.button(
            activity = activity,
            text = "取消",
            textColor = CaptureUi.textSecondary(activity),
            bgColor = CaptureUi.bgSubtle(activity),
            strokeColor = CaptureUi.border(activity),
            radiusDp = 11,
            paddingV = 10,
            textSizeSp = 13f,
            bold = false,
        ) { sheetDialog?.dismiss() },
        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = dp(8)
        },
    )
    footer.addView(
        CaptureUi.button(
            activity = activity,
            text = "保存",
            textColor = CaptureUi.onBrand(activity),
            bgColor = CaptureUi.brand(activity),
            radiusDp = 11,
            paddingV = 10,
            textSizeSp = 13.5f,
        ) {
            val name = nameInput.text?.toString()?.trim().orEmpty()
            if (name.isBlank()) {
                toast("规则名称不能为空")
                return@button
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
                    return@button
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
            sheetDialog?.dismiss()
            persistRule(updated, "已保存「${updated.name}」")
        },
        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.2f),
    )
    root.addView(footer)

    sheetDialog = CaptureUi.showBottomSheet(activity, root, cancelable = true)
}

// ════════════════════════════════════════════════════════
//  自定义规则表单 / AI 规则预览底部弹层
// ════════════════════════════════════════════════════════

internal fun DataRuleViews.showRuleFormForSampleImpl(
    sampleJson: String,
    targetApp: String? = null,
    targetType: String? = null,
    targetName: String? = null,
    presetForm: RuleJsBuilder.RuleForm? = null,
    aiNotice: String? = null,
    testResult: AutoAccountingRuleEngine.RuleTestResult? = null,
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
    showRuleForm(
        existing = null,
        bundle = bundle,
        presetForm = initial,
        sampleJson = sampleJson,
        aiNotice = aiNotice,
        testResult = testResult,
    )
}

internal fun DataRuleViews.showRuleForm(
    existing: RuleBundleCodec.Rule?,
    bundle: RuleBundleCodec.Bundle,
    presetForm: RuleJsBuilder.RuleForm? = null,
    sampleJson: String? = null,
    aiNotice: String? = null,
    testResult: AutoAccountingRuleEngine.RuleTestResult? = null,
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
    var formDialog: Dialog? = null

    val root = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
    }

    val sheetTitle = when {
        testResult != null -> "AI 生成规则预览"
        existing == null -> "新建数据规则"
        else -> "编辑数据规则"
    }
    val sheetSubtitle = when {
        testResult != null -> "${CaptureUi.friendlySourceLabel(initial.app)} · 核对提取结果后直接保存"
        initial.app.isNotBlank() -> CaptureUi.friendlySourceLabel(initial.app)
        else -> "付款时优先执行「我的规则」"
    }

    val headerBox = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(18), dp(4), dp(18), dp(10))
    }
    headerBox.addView(CaptureUi.sheetHandle(activity))
    headerBox.addView(
        CaptureUi.sheetHeader(
            activity = activity,
            title = sheetTitle,
            subtitle = sheetSubtitle,
        ) { formDialog?.dismiss() },
    )
    root.addView(headerBox)

    val layout = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(18), dp(4), dp(18), dp(16))
    }
    val scroll = ScrollView(activity).apply {
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            0,
            1f,
        )
        addView(layout)
    }

    // ── 第一区：AI 样本验证预览卡 ─────────────────────────────
    if (testResult != null) {
        layout.addView(buildAiPreviewCard(testResult, selectedBillType))
    } else if (!aiNotice.isNullOrBlank()) {
        val isSuccess = aiNotice.startsWith("✓")
        layout.addView(TextView(activity).apply {
            text = aiNotice
            textSize = 12.5f
            setTextColor(if (isSuccess) CaptureUi.success(activity) else CaptureUi.warning(activity))
            background = CaptureUi.roundedBg(
                if (isSuccess) CaptureUi.successSoft(activity) else CaptureUi.warningSoft(activity),
                dp(10),
                dp(1),
                if (isSuccess) CaptureUi.successBorder(activity) else CaptureUi.warningBorder(activity),
            )
            setPadding(dp(12), dp(9), dp(12), dp(9))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(12) }
        })
    }

    // ── 第二区：AI 一句话纠错微调卡 ─────────────────────────────
    var etPatternRef: EditText? = null
    lateinit var etApp: EditText
    if (!sampleJson.isNullOrBlank()) {
        val aiChatBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(11), dp(12), dp(11))
            background = CaptureUi.roundedBg(
                CaptureUi.aiTealSoft(activity),
                dp(12),
                dp(1),
                CaptureUi.aiTealBorder(activity),
            )
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(14) }
        }
        val aiTitleRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        aiTitleRow.addView(
            CaptureUi.icon(activity, R.drawable.ic_set_ai, 15, CaptureUi.aiTeal(activity)).apply {
                layoutParams = LinearLayout.LayoutParams(dp(15), dp(15)).apply { marginEnd = dp(6) }
            },
        )
        aiTitleRow.addView(TextView(activity).apply {
            text = "一句话让 AI 微调规则"
            textSize = 12.5f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(CaptureUi.aiTeal(activity))
        })
        aiChatBox.addView(aiTitleRow)

        val chatInputRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        val etChatFeedback = EditText(activity).apply {
            hint = "如：金额取人民币 141.02，不要取美元"
            textSize = 12.5f
            maxLines = 2
            imeOptions = EditorInfo.IME_ACTION_SEND
            inputType = InputType.TYPE_CLASS_TEXT
            setTextColor(CaptureUi.textPrimary(activity))
            setHintTextColor(CaptureUi.textMuted(activity))
            background = CaptureUi.roundedBg(
                CaptureUi.bgSurface(activity),
                dp(9),
                dp(1),
                CaptureUi.border(activity),
            )
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
        }
        fun submitAiFeedback() {
            val prompt = etChatFeedback.text?.toString()?.trim().orEmpty()
            if (prompt.isBlank()) {
                toast("请输入调整要求，例如：金额取人民币部分")
                return
            }
            formDialog?.dismiss()
            generateRuleWithAi(
                sampleJson = sampleJson,
                targetApp = etApp.text?.toString(),
                targetType = selectedType,
                userInstruction = prompt,
                currentPattern = etPatternRef?.text?.toString(),
                bundle = bundle,
            )
        }
        etChatFeedback.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                submitAiFeedback()
                true
            } else {
                false
            }
        }
        chatInputRow.addView(etChatFeedback)
        chatInputRow.addView(
            CaptureUi.button(
                activity = activity,
                text = "让 AI 调整",
                textColor = CaptureUi.onBrand(activity),
                bgColor = CaptureUi.aiTeal(activity),
                radiusDp = 9,
                textSizeSp = 12f,
                paddingH = 12,
                paddingV = 8,
            ) { submitAiFeedback() },
        )
        aiChatBox.addView(chatInputRow)
        layout.addView(aiChatBox)
    }

    // ── 第三区：精简核心设置（规则名称 + 账单类型 + 保存后启用） ────
    val etName = addField(layout, "规则名称", "例如：微信零钱付款", initial.name)

    layout.addView(fieldLabel("账单类型"))
    val billTrack = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(dp(4), dp(4), dp(4), dp(4))
        background = CaptureUi.roundedBg(CaptureUi.bgSegment(activity), dp(11))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
    }
    val expendChip = segmentOptionChip("支出")
    val incomeChip = segmentOptionChip("收入")
    val transferChip = segmentOptionChip("转账")
    billTrack.addView(expendChip, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
    billTrack.addView(incomeChip, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
    billTrack.addView(transferChip, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
    layout.addView(billTrack)

    val enabledBox = CheckBox(activity).apply {
        text = "保存后立即启用"
        textSize = 13f
        isChecked = initial.enabled
        buttonTintList = ColorStateList.valueOf(CaptureUi.brand(activity))
        setTextColor(CaptureUi.textSecondary(activity))
        setPadding(0, dp(10), 0, dp(6))
    }
    layout.addView(enabledBox)

    // ── 第四区：可折叠「高级正则与字段映射」 ────────────────────
    val isAiVerifiedClean = testResult?.valid == true && testResult.warning == null
    var advancedExpanded = !isAiVerifiedClean

    val advancedToggle = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(12), dp(10), dp(12), dp(10))
        background = CaptureUi.rippleBg(
            fillColor = CaptureUi.bgSubtle(activity),
            radiusPx = dp(10),
            strokeWidthPx = dp(1),
            strokeColor = CaptureUi.border(activity),
        )
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(8) }
    }
    val advancedToggleTitle = TextView(activity).apply {
        text = "高级正则与字段映射"
        textSize = 13f
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(CaptureUi.textPrimary(activity))
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
    }
    val advancedChevron = CaptureUi.icon(
        context = activity,
        res = if (advancedExpanded) R.drawable.ic_chevron_up else R.drawable.ic_chevron_down,
        sizeDp = 16,
        tint = CaptureUi.textSecondary(activity),
    )
    advancedToggle.addView(advancedToggleTitle)
    advancedToggle.addView(advancedChevron)
    layout.addView(advancedToggle)

    val advancedBody = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        visibility = if (advancedExpanded) View.VISIBLE else View.GONE
        setPadding(0, dp(6), 0, 0)
    }
    etApp = addField(advancedBody, "应用包名", "com.tencent.mm / com.eg.android.AlipayGphone", initial.app)

    advancedBody.addView(fieldLabel("类型（数据 / 通知）"))
    val typeRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
    val dataChip = choiceChip("数据（DATA）") {}
    val noticeChip = choiceChip("通知（NOTICE）") {}
    typeRow.addView(dataChip, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
    typeRow.addView(noticeChip, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
    advancedBody.addView(typeRow)

    val etPattern = addField(
        advancedBody,
        "正则表达式",
        "例如：支付￥(\\d+\\.\\d{2}).*?商户：(.*?)，",
        initial.pattern,
        singleLine = false,
    )
    etPatternRef = etPattern
    val etAmount = addField(advancedBody, "金额（捕获组，如 \$1）", "\$1 表示第 1 个括号；也可填固定金额", initial.amountField)
    val etMerchant = addField(advancedBody, "商户（捕获组或固定值）", "如 \$2", initial.merchantField)
    val etItem = addField(advancedBody, "商品（捕获组或固定值）", "如 \$3", initial.itemField)
    val etFrom = addField(advancedBody, "转出账户", "如 \$4 或 微信零钱", initial.accountFromField)
    val etTo = addField(advancedBody, "转入账户", "转账必填；支出/收入可留空", initial.accountToField)
    val etFee = addField(advancedBody, "手续费", "如 \$5；留空为 0", initial.feeField)
    val etCurrency = addField(advancedBody, "币种", "如 \$6；留空默认 CNY", initial.currencyField)
    val etTime = addField(advancedBody, "时间", "如 \$7（支持时间戳或日期文本）；留空用当前时间", initial.timeField)

    advancedBody.addView(TextView(activity).apply {
        text = "保存后生成 var rule_x = {...}，付款时优先跑「我的」规则。规则名含「退款」「还款」会影响本地账单类型。"
        textSize = 11f
        setTextColor(CaptureUi.textMuted(activity))
        setLineSpacing(0f, 1.2f)
        setPadding(0, dp(8), 0, dp(8))
    })

    val testRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
    if (!sampleJson.isNullOrBlank()) {
        testRow.addView(
            CaptureUi.button(
                activity = activity,
                text = "AI 重新解析",
                textColor = CaptureUi.aiTeal(activity),
                bgColor = CaptureUi.aiTealSoft(activity),
                strokeColor = CaptureUi.aiTealBorder(activity),
                radiusDp = 10,
                paddingV = 8,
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
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.05f).apply { marginEnd = dp(6) },
        )
    }
    testRow.addView(
        CaptureUi.button(
            activity = activity,
            text = "测试字段",
            textColor = CaptureUi.success(activity),
            bgColor = CaptureUi.successSoft(activity),
            strokeColor = CaptureUi.successBorder(activity),
            radiusDp = 10,
            paddingV = 8,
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
            radiusDp = 10,
            paddingV = 8,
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
    advancedBody.addView(testRow)
    layout.addView(advancedBody)

    advancedToggle.setOnClickListener {
        advancedExpanded = !advancedExpanded
        advancedBody.visibility = if (advancedExpanded) View.VISIBLE else View.GONE
        advancedChevron.setImageDrawable(
            CaptureUi.tintedDrawable(
                activity,
                if (advancedExpanded) R.drawable.ic_chevron_up else R.drawable.ic_chevron_down,
                CaptureUi.textSecondary(activity),
            ),
        )
        if (advancedExpanded) {
            CaptureUi.animateFadeSlideIn(advancedBody, durationMs = 160L)
        }
    }

    fun refreshChoices() {
        styleChoice(dataChip, selectedType == RuleBundleCodec.TYPE_DATA)
        styleChoice(noticeChip, selectedType == RuleBundleCodec.TYPE_NOTICE)
        styleSegmentChoice(expendChip, selectedBillType == RuleJsBuilder.BILL_EXPEND)
        styleSegmentChoice(incomeChip, selectedBillType == RuleJsBuilder.BILL_INCOME)
        styleSegmentChoice(transferChip, selectedBillType == RuleJsBuilder.BILL_TRANSFER)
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

    root.addView(scroll)

    // ── 底部固定操作栏 ───────────────────────────────────────
    root.addView(View(activity).apply {
        setBackgroundColor(CaptureUi.divider(activity))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
    })
    val footer = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(18), dp(10), dp(18), dp(14))
    }
    footer.addView(
        CaptureUi.button(
            activity = activity,
            text = "取消",
            textColor = CaptureUi.textSecondary(activity),
            bgColor = CaptureUi.bgSubtle(activity),
            strokeColor = CaptureUi.border(activity),
            radiusDp = 12,
            paddingV = 11,
            textSizeSp = 13.5f,
            bold = false,
        ) { formDialog?.dismiss() },
        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(10) },
    )
    footer.addView(
        CaptureUi.button(
            activity = activity,
            text = "保存并生效",
            textColor = CaptureUi.onBrand(activity),
            bgColor = CaptureUi.brand(activity),
            radiusDp = 12,
            paddingV = 11,
            textSizeSp = 14f,
        ) {
            val form = readForm(
                etApp, etName, selectedType, selectedBillType, etPattern, etAmount,
                etMerchant, etItem, etFrom, etTo, etFee, etCurrency, etTime,
                enabledBox.isChecked, initial.ignoreCase,
            )
            val error = validateForm(form)
            if (error != null) {
                toast(error)
                return@button
            }
            val rule = buildRuleFromForm(existing, bundle, form)
            if (rule == null) {
                toast("生成规则失败，请检查字段")
                return@button
            }
            formDialog?.dismiss()
            persistRule(rule, "已保存「${rule.name}」，付款时立即生效")
        },
        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.8f),
    )
    root.addView(footer)

    formDialog = CaptureUi.showBottomSheet(activity, root, cancelable = true, maxHeightRatio = 0.90f)
}

private fun DataRuleViews.buildAiPreviewCard(
    testResult: AutoAccountingRuleEngine.RuleTestResult,
    billType: String,
): View {
    val passed = testResult.valid && testResult.warning == null
    val statusBg = if (passed) CaptureUi.successSoft(activity) else CaptureUi.warningSoft(activity)
    val statusFg = if (passed) CaptureUi.success(activity) else CaptureUi.warning(activity)
    val statusBorder = if (passed) CaptureUi.successBorder(activity) else CaptureUi.warningBorder(activity)

    val card = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        background = CaptureUi.roundedBg(
            fillColor = CaptureUi.bgSubtle(activity),
            radiusPx = dp(13),
            strokeWidthPx = dp(1),
            strokeColor = statusBorder,
        )
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = dp(12) }
    }

    val statusStrip = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(12), dp(9), dp(12), dp(9))
        background = CaptureUi.roundedBg(statusBg, dp(12), dp(1), statusBorder)
    }
    statusStrip.addView(
        CaptureUi.icon(
            context = activity,
            res = if (passed) R.drawable.ic_check else R.drawable.ic_error,
            sizeDp = 16,
            tint = statusFg,
        ).apply {
            layoutParams = LinearLayout.LayoutParams(dp(16), dp(16)).apply { marginEnd = dp(7) }
        },
    )
    val statusText = when {
        passed -> "已在当前样本上验证通过"
        testResult.matched -> testResult.warning ?: "命中样本，但部分字段可能有风险"
        else -> testResult.error?.takeIf { it.isNotBlank() } ?: "在当前样本上尚未命中，请检查或一句话纠错"
    }
    statusStrip.addView(TextView(activity).apply {
        text = statusText
        textSize = 12.5f
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(statusFg)
        setLineSpacing(0f, 1.2f)
    })
    card.addView(statusStrip)

    val previewEntries = buildList {
        val typeText = testResult.localTypeLabel ?: when (billType) {
            RuleJsBuilder.BILL_INCOME -> "收入"
            RuleJsBuilder.BILL_TRANSFER -> "转账"
            else -> "支出"
        }
        add("账单类型" to typeText)
        testResult.fields.forEach { (k, v) ->
            if (v.isNotBlank() && k != "类型") {
                add(k to v)
            }
        }
    }
    if (previewEntries.isNotEmpty()) {
        val grid = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        previewEntries.chunked(2).forEachIndexed { rowIndex, pair ->
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { if (rowIndex > 0) topMargin = dp(8) }
            }
            pair.forEachIndexed { colIndex, (label, value) ->
                val cell = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (colIndex == 0 && pair.size > 1) marginEnd = dp(10)
                    }
                }
                cell.addView(TextView(activity).apply {
                    text = label
                    textSize = 11f
                    setTextColor(CaptureUi.textMuted(activity))
                })
                cell.addView(TextView(activity).apply {
                    text = value
                    textSize = 13.5f
                    setTypeface(typeface, Typeface.BOLD)
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    if (label.contains("金额") || label.contains("手续费")) {
                        fontFeatureSettings = "tnum"
                    }
                    setTextColor(CaptureUi.textPrimary(activity))
                    setPadding(0, dp(2), 0, 0)
                })
                row.addView(cell)
            }
            if (pair.size == 1) {
                row.addView(View(activity), LinearLayout.LayoutParams(0, 1, 1f))
            }
            grid.addView(row)
        }
        card.addView(grid)
    }

    return card
}

private fun DataRuleViews.segmentOptionChip(label: String): TextView = TextView(activity).apply {
    text = label
    textSize = 13f
    gravity = Gravity.CENTER
    setPadding(dp(6), dp(8), dp(6), dp(8))
}

private fun DataRuleViews.styleSegmentChoice(tv: TextView, selected: Boolean) {
    tv.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
    tv.setTextColor(if (selected) CaptureUi.textPrimary(activity) else CaptureUi.textSecondary(activity))
    tv.background = if (selected) {
        CaptureUi.roundedBg(CaptureUi.bgSurface(activity), dp(8), dp(1), CaptureUi.border(activity))
    } else {
        null
    }
    tv.elevation = if (selected) dp(1).toFloat() else 0f
}

internal fun DataRuleViews.generateRuleWithAiImpl(
    sampleJson: String,
    targetApp: String? = null,
    targetType: String? = null,
    userInstruction: String? = null,
    currentPattern: String? = null,
    bundle: RuleBundleCodec.Bundle = RuleBundleStore.load(activity),
) {
    val isTuning = !userInstruction.isNullOrBlank()
    var aiJob: Job? = null
    var cancelledByUser = false

    val progressContent = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        setPadding(dp(20), dp(4), dp(20), dp(18))
    }
    progressContent.addView(CaptureUi.sheetHandle(activity))
    progressContent.addView(
        ProgressBar(activity).apply {
            isIndeterminate = true
            indeterminateTintList = ColorStateList.valueOf(CaptureUi.aiTeal(activity))
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(36)).apply {
                topMargin = dp(8)
                bottomMargin = dp(12)
            }
        },
    )
    val tvTitle = TextView(activity).apply {
        text = if (isTuning) "AI 正在微调规则" else "AI 正在分析报文"
        textSize = 17f
        setTypeface(typeface, Typeface.BOLD)
        gravity = Gravity.CENTER
        setTextColor(CaptureUi.textPrimary(activity))
    }
    progressContent.addView(tvTitle)

    val tvSub = TextView(activity).apply {
        text = if (isTuning) {
            "正在根据您的反馈微调正则与捕获组，并自动用当前样本自测…"
        } else {
            "正在分析正文结构、生成泛化正则并自动用当前样本自测…"
        }
        textSize = 12.5f
        gravity = Gravity.CENTER
        setTextColor(CaptureUi.textSecondary(activity))
        setLineSpacing(0f, 1.3f)
        setPadding(dp(8), dp(6), dp(8), dp(16))
    }
    progressContent.addView(tvSub)

    val progressDialog = CaptureUi.showBottomSheet(activity, progressContent, cancelable = false)
    progressContent.addView(
        CaptureUi.button(
            activity = activity,
            text = "取消",
            textColor = CaptureUi.textSecondary(activity),
            bgColor = CaptureUi.bgSubtle(activity),
            strokeColor = CaptureUi.border(activity),
            radiusDp = 11,
            paddingH = 24,
            paddingV = 9,
            textSizeSp = 13f,
            bold = false,
        ) {
            cancelledByUser = true
            aiJob?.cancel()
            if (progressDialog.isShowing) progressDialog.dismiss()
        },
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
    )

    aiJob = scope.launch {
        try {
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
            if (cancelledByUser) return@launch

            if (!result.ok || result.rule == null) {
                if (progressDialog.isShowing) progressDialog.dismiss()
                CaptureUi.showConfirmDialog(
                    activity = activity,
                    title = "AI 生成规则失败",
                    message = result.error ?: "AI 未能生成有效规则，请检查网络或 AI 配置。\n\n是否改用手动编写规则？",
                    positiveText = "手动编写",
                    negativeText = "取消",
                ) {
                    showRuleFormForSample(sampleJson, targetApp, targetType, null, bundle = bundle)
                }
                return@launch
            }

            val r = result.rule
            var form = aiRuleToForm(r, appPkg, type)
            var testResult = testAiForm(form, sampleJson, bundle)

            // 首次生成失败/有生产风险时，带测试反馈自动回炉一次；仍失败再交给用户。
            if (!testResult.valid && userInstruction.isNullOrBlank() && form.pattern.isNotBlank()) {
                tvTitle.text = "AI 正在自动修正规则"
                tvSub.text = "首次校验未通过，AI 正在自动修正规则…"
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
                if (cancelledByUser) return@launch
                if (retry.ok && retry.rule != null) {
                    form = aiRuleToForm(retry.rule, appPkg, type)
                    testResult = testAiForm(form, sampleJson, bundle)
                }
            }

            if (progressDialog.isShowing) progressDialog.dismiss()

            val notice = when {
                testResult.valid && testResult.warning == null -> {
                    val fieldSummary = testResult.fields.take(4).joinToString("，") { "${it.first}: ${it.second}" }
                    "✓ AI 规则已在当前样本上验证通过！${if (fieldSummary.isNotEmpty()) fieldSummary else "已成功提取字段"}"
                }
                testResult.matched -> {
                    "AI 规则命中了，但生产链路有风险：${testResult.warning ?: "字段不完整"}"
                }
                else -> {
                    val err = testResult.error?.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
                    "AI 生成了规则骨架，但在当前样本上尚未成功匹配$err，请微调"
                }
            }

            showRuleFormForSample(
                sampleJson = sampleJson,
                targetApp = appPkg,
                targetType = type,
                targetName = form.name,
                presetForm = form,
                aiNotice = notice,
                testResult = testResult,
                bundle = bundle,
            )
        } catch (t: Throwable) {
            if (t is CancellationException || cancelledByUser) return@launch
            if (progressDialog.isShowing) progressDialog.dismiss()
            CaptureUi.showConfirmDialog(
                activity = activity,
                title = "AI 生成规则失败",
                message = t.message ?: "请求异常，请检查网络或 AI 配置。",
                positiveText = "手动编写",
                negativeText = "取消",
            ) {
                showRuleFormForSample(sampleJson, targetApp, targetType, null, bundle = bundle)
            }
        } finally {
            if (progressDialog.isShowing) progressDialog.dismiss()
        }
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
    var sheetDialog: Dialog? = null
    val root = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
    }
    val headerBox = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(18), dp(4), dp(18), dp(10))
    }
    headerBox.addView(CaptureUi.sheetHandle(activity))
    headerBox.addView(
        CaptureUi.sheetHeader(
            activity = activity,
            title = "原始 JS",
            subtitle = rule.name,
        ) { sheetDialog?.dismiss() },
    )
    root.addView(headerBox)

    val layout = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(18), dp(4), dp(18), dp(14))
    }
    layout.addView(TextView(activity).apply {
        text = "变量名 ${rule.systemRuleName}。保存后引擎会执行 JSON.stringify(${rule.systemRuleName}.get(data))；请保留 .get(data) 返回对象。"
        textSize = 11.5f
        setTextColor(CaptureUi.textMuted(activity))
        setLineSpacing(0f, 1.2f)
        setPadding(0, 0, 0, dp(8))
    })
    val editor = EditText(activity).apply {
        setText(rule.js)
        textSize = 12f
        typeface = Typeface.MONOSPACE
        gravity = Gravity.TOP
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        minLines = 10
        maxLines = 16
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
        radiusDp = 10,
        paddingV = 9,
        textSizeSp = 12.5f,
    ) {
        val draft = rule.copy(js = editor.text?.toString().orEmpty())
        showRuleTestDialog(draft, bundle.common)
    }.apply {
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(10) }
    }
    layout.addView(testButton)

    val scroll = ScrollView(activity).apply {
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            0,
            1f,
        )
        addView(layout)
    }
    root.addView(scroll)

    root.addView(View(activity).apply {
        setBackgroundColor(CaptureUi.divider(activity))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
    })
    val footer = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(dp(18), dp(10), dp(18), dp(14))
    }
    footer.addView(
        CaptureUi.button(
            activity = activity,
            text = "取消",
            textColor = CaptureUi.textSecondary(activity),
            bgColor = CaptureUi.bgSubtle(activity),
            strokeColor = CaptureUi.border(activity),
            radiusDp = 11,
            paddingV = 10,
            textSizeSp = 13f,
            bold = false,
        ) { sheetDialog?.dismiss() },
        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) },
    )
    footer.addView(
        CaptureUi.button(
            activity = activity,
            text = "保存",
            textColor = CaptureUi.onBrand(activity),
            bgColor = CaptureUi.brand(activity),
            radiusDp = 11,
            paddingV = 10,
            textSizeSp = 13.5f,
        ) {
            val js = editor.text?.toString()?.trim().orEmpty()
            if (js.isBlank()) {
                toast("JS 不能为空")
                return@button
            }
            val updated = rule.copy(
                js = js,
                source = RuleBundleCodec.SOURCE_USER,
                creator = RuleBundleCodec.CREATOR_USER,
                meta = null,
                updateAt = System.currentTimeMillis(),
            )
            sheetDialog?.dismiss()
            persistRule(updated, "已保存「${updated.name}」的原始 JS")
        },
        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.5f),
    )
    root.addView(footer)

    sheetDialog = CaptureUi.showBottomSheet(activity, root, cancelable = true)
}

internal fun DataRuleViews.showRuleTestDialog(
    rule: RuleBundleCodec.Rule,
    common: String,
    sampleJson: String? = null,
) {
    var sheetDialog: Dialog? = null
    val root = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
    }
    val headerBox = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(18), dp(4), dp(18), dp(10))
    }
    headerBox.addView(CaptureUi.sheetHandle(activity))
    headerBox.addView(
        CaptureUi.sheetHeader(
            activity = activity,
            title = "样本测试",
            subtitle = rule.name,
        ) { sheetDialog?.dismiss() },
    )
    root.addView(headerBox)

    val layout = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(18), dp(4), dp(18), dp(14))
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
        setPadding(0, dp(4), 0, dp(2))
    }
    layout.addView(sampleHint)
    layout.addView(
        CaptureUi.button(
            activity = activity,
            text = "载入最近一条同应用/同类型真实事件",
            textColor = CaptureUi.brand(activity),
            bgColor = CaptureUi.brandSoft(activity),
            strokeColor = CaptureUi.brandBorder(activity),
            radiusDp = 10,
            paddingV = 9,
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
            ).apply { topMargin = dp(8) }
        },
    )
    val resultView = TextView(activity).apply {
        text = "点下方按钮运行 QuickJS 测试。"
        textSize = 12f
        setTextColor(CaptureUi.textSecondary(activity))
        setLineSpacing(0f, 1.25f)
        setPadding(dp(12), dp(10), dp(12), dp(10))
        background = CaptureUi.roundedBg(CaptureUi.bgSubtle(activity), dp(10), dp(1), CaptureUi.border(activity))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(10) }
    }
    layout.addView(
        CaptureUi.button(
            activity = activity,
            text = "运行样本测试",
            textColor = CaptureUi.onBrand(activity),
            bgColor = CaptureUi.brand(activity),
            radiusDp = 10,
            paddingV = 9,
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

    val scroll = ScrollView(activity).apply {
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            0,
            1f,
        )
        addView(layout)
    }
    root.addView(scroll)

    root.addView(View(activity).apply {
        setBackgroundColor(CaptureUi.divider(activity))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
    })
    val footer = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(dp(18), dp(10), dp(18), dp(14))
    }
    footer.addView(
        CaptureUi.button(
            activity = activity,
            text = "关闭",
            textColor = CaptureUi.textSecondary(activity),
            bgColor = CaptureUi.bgSubtle(activity),
            strokeColor = CaptureUi.border(activity),
            radiusDp = 11,
            paddingV = 10,
            textSizeSp = 13f,
        ) { sheetDialog?.dismiss() },
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
    )
    root.addView(footer)

    sheetDialog = CaptureUi.showBottomSheet(activity, root, cancelable = true)
}

internal fun DataRuleViews.formatTestResult(result: AutoAccountingRuleEngine.RuleTestResult): String {
    if (result.error != null) return "✗ ${result.error}"
    if (!result.matched) return "未命中：规则返回 null/undefined；如果是用户规则，已尝试原始 JSON 和扁平文本。"
    return buildString {
        append(
            when {
                !result.valid -> "命中，但生产链路不会接受\n"
                result.warning != null -> "命中，存在风险\n"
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
