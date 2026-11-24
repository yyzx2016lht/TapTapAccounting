package com.taostudio.tapaccounting.capture.ui

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.taostudio.tapaccounting.capture.data.CapturePrefs
import com.taostudio.tapaccounting.capture.data.RuleBundleCodec
import com.taostudio.tapaccounting.capture.data.RuleBundleStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private typealias RuleCategory = DataRuleViews.RuleCategory

internal fun DataRuleViews.renderDataRuleTab(bundle: RuleBundleCodec.Bundle): View {
    val scroll = ScrollView(activity).apply {
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        )
    }
    val container = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(14), dp(14), dp(14), dp(28))
    }
    scroll.addView(container)
    currentBundle = bundle

    val headerHost = FrameLayout(activity)
    headerHost.addView(buildHeaderCard(bundle))
    container.addView(headerHost)

    fun refreshHeader() {
        headerHost.removeAllViews()
        headerHost.addView(buildHeaderCard(currentBundle ?: bundle))
    }

    container.addView(buildMasterSwitchCard { enabled ->
        CapturePrefs.setDataRulesEnabled(activity, enabled)
    })

    val searchBox = EditText(activity).apply {
        hint = "搜索规则、应用或来源"
        textSize = 13f
        isSingleLine = true
        setTextColor(CaptureUi.textPrimary(activity))
        setHintTextColor(CaptureUi.textMuted(activity))
        setPadding(dp(14), dp(10), dp(14), dp(10))
        background = CaptureUi.roundedBg(CaptureUi.bgSurface(activity), dp(12), dp(1), CaptureUi.border(activity))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = dp(8) }
    }
    container.addView(searchBox)

    var selectedCategory = RuleCategory.ALL

    val chipScroll = HorizontalScrollView(activity).apply {
        isHorizontalScrollBarEnabled = false
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = dp(10) }
    }
    val chipContainer = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
    }
    chipScroll.addView(chipContainer)
    container.addView(chipScroll)

    val listHost = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    container.addView(listHost)

    lateinit var updateChips: () -> Unit

    fun renderList(query: String) {
        listHost.removeAllViews()
        val q = query.trim()
        val filtered = RuleBundleCodec.orderedForEngine(
            (currentBundle ?: bundle).rules.filter { rule ->
                selectedCategory.matches(rule) && (
                    q.isEmpty() ||
                        rule.name.contains(q, ignoreCase = true) ||
                        rule.app.contains(q, ignoreCase = true) ||
                        rule.systemRuleName.contains(q, ignoreCase = true) ||
                        rule.typeLabel.contains(q, ignoreCase = true) ||
                        rule.sourceLabel.contains(q, ignoreCase = true)
                )
            },
        )
        if (filtered.isEmpty()) {
            listHost.addView(buildEmptyHint("没有匹配的数据规则"))
            return
        }

        val categoryTotal = filtered.size
        val categoryEnabled = filtered.count { it.enabled }
        val batchBar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = CaptureUi.roundedBg(CaptureUi.bgSurface(activity), dp(12), dp(1), CaptureUi.border(activity))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(10) }
        }
        val titleCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(activity).apply {
            text = "${selectedCategory.title}规则总控"
            textSize = 13.5f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(CaptureUi.textPrimary(activity))
        })
        titleCol.addView(TextView(activity).apply {
            text = "共 $categoryTotal 条 · 已启用 $categoryEnabled 条"
            textSize = 11.5f
            setTextColor(CaptureUi.textMuted(activity))
            setPadding(0, dp(2), 0, 0)
        })
        batchBar.addView(titleCol)

        val isAllEnabled = categoryEnabled == categoryTotal && categoryTotal > 0
        batchBar.addView(
            CaptureUi.button(
                activity = activity,
                text = if (isAllEnabled) "全部停用" else "全部启用",
                textColor = if (isAllEnabled) CaptureUi.danger(activity) else CaptureUi.brand(activity),
                bgColor = if (isAllEnabled) CaptureUi.dangerSoft(activity) else CaptureUi.brandSoft(activity),
                strokeColor = if (isAllEnabled) CaptureUi.dangerBorder(activity) else CaptureUi.brandBorder(activity),
                paddingH = 10,
                paddingV = 6,
                textSizeSp = 12f,
            ) {
                val targetEnabled = !isAllEnabled
                val targets = filtered
                scope.launch {
                    try {
                        withContext(Dispatchers.IO) {
                            RuleBundleStore.setEnabledBatch(activity, targets, targetEnabled)
                        }
                        val identities = targets.map { it.systemRuleName }.toSet()
                        currentBundle = (currentBundle ?: bundle).copy(
                            rules = (currentBundle ?: bundle).rules.map { rule ->
                                if (rule.systemRuleName in identities) rule.copy(enabled = targetEnabled) else rule
                            },
                        )
                        refreshHeader()
                        updateChips()
                        renderList(searchBox.text?.toString().orEmpty())
                        toast("已${if (targetEnabled) "全部启用" else "全部停用"} ${selectedCategory.title}下的 $categoryTotal 条规则")
                    } catch (t: Throwable) {
                        toast("保存启停失败：${t.message ?: t.javaClass.simpleName}")
                    }
                }
            }
        )
        listHost.addView(batchBar)
        val shown = filtered.take(visibleLimit)
        val userRules = shown.filter { it.isUser }
        val systemRules = shown.filterNot { it.isUser }
        if (userRules.isNotEmpty()) {
            val userCount = if (selectedCategory == RuleCategory.USER) filtered.size else userRules.size
            listHost.addView(sectionTitle("我的规则 ($userCount)", "优先执行 · 可编辑/删除"))
            userRules.forEach { listHost.addView(buildRuleCard(it, currentBundle ?: bundle)) }
        }
        if (systemRules.isNotEmpty()) {
            val catLabel = if (selectedCategory == RuleCategory.ALL) "系统规则" else "${selectedCategory.title}规则"
            listHost.addView(sectionTitle("$catLabel (${filtered.size - userRules.size})", "只读 · 可测试/复制并编辑/启停"))
            systemRules.forEach { listHost.addView(buildRuleCard(it, currentBundle ?: bundle)) }
        }
        if (filtered.size > shown.size) {
            listHost.addView(
                CaptureUi.button(
                    activity = activity,
                    text = "显示更多（还有 ${filtered.size - shown.size} 条）",
                    textColor = CaptureUi.textSecondary(activity),
                    bgColor = CaptureUi.bgSubtle(activity),
                    strokeColor = CaptureUi.border(activity),
                    textSizeSp = 12.5f,
                ) {
                    visibleLimit += 100
                    renderList(searchBox.text?.toString().orEmpty())
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { topMargin = dp(4) }
                },
            )
        }
    }

    updateChips = {
        chipContainer.removeAllViews()
        val rules = (currentBundle ?: bundle).rules
        RuleCategory.values().forEach { cat ->
            val count = when (cat) {
                RuleCategory.ALL -> rules.size
                RuleCategory.USER -> rules.count { it.isUser }
                else -> rules.count { cat.matches(it) }
            }
            if (count == 0 && cat != RuleCategory.ALL && cat != RuleCategory.USER) return@forEach

            val isSelected = cat == selectedCategory
            val chip = TextView(activity).apply {
                text = "${cat.title} ($count)"
                textSize = 12f
                setTypeface(typeface, if (isSelected) Typeface.BOLD else Typeface.NORMAL)
                setTextColor(if (isSelected) CaptureUi.onBrand(activity) else CaptureUi.textPrimary(activity))
                val bgColor = if (isSelected) CaptureUi.brand(activity) else CaptureUi.bgSegment(activity)
                background = CaptureUi.roundedBg(bgColor, dp(14), 0, 0)
                setPadding(dp(11), dp(5), dp(11), dp(5))
                setOnClickListener {
                    selectedCategory = cat
                    updateChips()
                    visibleLimit = 50
                    renderList(searchBox.text?.toString().orEmpty())
                }
            }
            chipContainer.addView(chip, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = dp(6) })
        }
    }
    updateChips()
    isBundleViewAttached = { scroll.isAttachedToWindow }
    onLocalBundleChanged = {
        refreshHeader()
        updateChips()
    }
    onLocalBundleStructureChanged = {
        refreshHeader()
        updateChips()
        renderList(searchBox.text?.toString().orEmpty())
    }

    searchBox.addTextChangedListener(object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
        override fun afterTextChanged(s: Editable?) {
            visibleLimit = 50
            renderList(s?.toString().orEmpty())
        }
    })
    renderList("")
    return scroll
}

// ════════════════════════════════════════════════════════
//  页头与操作
// ════════════════════════════════════════════════════════

internal fun DataRuleViews.buildHeaderCard(bundle: RuleBundleCodec.Bundle): View {
    val card = CaptureUi.card(activity).apply {
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = dp(12) }
    }
    card.addView(TextView(activity).apply {
        text = if (bundle.rules.size == 0) "还没有数据规则" else "数据规则 · ${bundle.rules.size} 条"
        textSize = 16f
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(CaptureUi.textPrimary(activity))
    })
    card.addView(TextView(activity).apply {
        text = "我的 ${bundle.userCount} · 系统 ${bundle.systemCount} · 启用 ${bundle.enabledCount}。" +
            "付款解析先跑「我的」规则，再跑系统/导入规则。"
        textSize = 12.5f
        setTextColor(CaptureUi.textSecondary(activity))
        setLineSpacing(0f, 1.2f)
        setPadding(0, dp(4), 0, dp(2))
    })
    card.addView(TextView(activity).apply {
        text = bundleSourceLine(bundle)
        textSize = 11.5f
        setTextColor(CaptureUi.textMuted(activity))
        setPadding(0, 0, 0, dp(12))
    })

    val row1 = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
    row1.addView(
        CaptureUi.button(
            activity = activity,
            text = "+ 新建规则",
            textColor = CaptureUi.onBrand(activity),
            bgColor = CaptureUi.brand(activity),
        ) { showRuleForm(null, bundle) },
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
    )
    card.addView(row1)

    val row2 = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(0, dp(8), 0, 0)
    }
    row2.addView(
        CaptureUi.button(
            activity = activity,
            text = "从文件导入",
            textColor = CaptureUi.textSecondary(activity),
            bgColor = CaptureUi.bgSubtle(activity),
            strokeColor = CaptureUi.border(activity),
        ) { onImport() },
        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) },
    )
    row2.addView(
        CaptureUi.button(
            activity = activity,
            text = "导出当前规则",
            textColor = CaptureUi.textSecondary(activity),
            bgColor = CaptureUi.bgSubtle(activity),
            strokeColor = CaptureUi.border(activity),
        ) { onExport() },
        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
    )
    card.addView(row2)
    return card
}

/**
 * 数据规则总开关：只写一个 SharedPreferences 布尔值，不写规则文件、不重建页面。
 */
internal fun DataRuleViews.buildMasterSwitchCard(onToggle: (Boolean) -> Unit): View {
    var enabled = CapturePrefs.isDataRulesEnabled(activity)
    val card = CaptureUi.card(activity).apply {
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = dp(12) }
    }

    val row = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        isClickable = true
        background = CaptureUi.rippleBg(activity, CaptureUi.bgSurface(activity))
    }
    val textCol = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
    }
    textCol.addView(TextView(activity).apply {
        text = "启用数据规则"
        textSize = 15f
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(CaptureUi.textPrimary(activity))
    })
    val tvStatus = TextView(activity).apply {
        textSize = 12f
        setTextColor(CaptureUi.textSecondary(activity))
        setPadding(0, dp(2), dp(8), 0)
    }
    textCol.addView(tvStatus)
    row.addView(textCol)

    val sw = Switch(activity).apply { isChecked = enabled }
    row.addView(sw)

    fun renderStatus() {
        tvStatus.text = if (enabled) {
            "付款时按下面的规则解析"
        } else {
            "关闭后不解析，本地备注仍然生效"
        }
        tvStatus.setTextColor(if (enabled) CaptureUi.textSecondary(activity) else CaptureUi.warning(activity))
    }
    renderStatus()

    sw.setOnCheckedChangeListener { _, checked ->
        if (enabled == checked) return@setOnCheckedChangeListener
        enabled = checked
        renderStatus()
        onToggle(checked)
    }
    row.setOnClickListener { sw.toggle() }

    card.addView(row)
    return card
}

internal fun DataRuleViews.sectionTitle(title: String, subtitle: String): View =
    LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(2), dp(12), dp(2), dp(6))
        addView(TextView(activity).apply {
            text = title
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(CaptureUi.textSecondary(activity))
        })
        addView(TextView(activity).apply {
            text = "  $subtitle"
            textSize = 11f
            setTextColor(CaptureUi.textMuted(activity))
        })
    }

// ════════════════════════════════════════════════════════
//  规则卡片
// ════════════════════════════════════════════════════════

internal fun DataRuleViews.buildRuleCard(rule: RuleBundleCodec.Rule, bundle: RuleBundleCodec.Bundle): View {
    val card = CaptureUi.card(activity, paddingH = 14, paddingV = 12, radiusDp = 14).apply {
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = dp(9) }
        background = CaptureUi.rippleBg(CaptureUi.bgSurface(activity), dp(14), dp(1), CaptureUi.border(activity))
    }

    var currentRule = rule
    val topRow = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        isClickable = true
        isFocusable = true
        background = CaptureUi.rippleBg(Color.TRANSPARENT, dp(8))
    }
    val titleCol = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
    }
    val titleTv = TextView(activity).apply {
        text = currentRule.name
        textSize = 14f
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(if (currentRule.enabled) CaptureUi.textPrimary(activity) else CaptureUi.textMuted(activity))
    }
    titleCol.addView(titleTv)
    titleCol.addView(TextView(activity).apply {
        text = "${currentRule.app} · ${currentRule.typeLabel} · ${currentRule.systemRuleName}"
        textSize = 11f
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        setTextColor(CaptureUi.textMuted(activity))
        setPadding(0, dp(2), 0, 0)
    })
    topRow.addView(titleCol)

    lateinit var statusChip: TextView
    val sw = Switch(activity).apply {
        isChecked = currentRule.enabled
    }
    topRow.addView(sw)
    topRow.setOnClickListener { sw.toggle() }
    card.setOnClickListener { sw.toggle() }
    card.addView(topRow)

    val chipRow = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(0, dp(8), 0, dp(2))
    }
    chipRow.addView(
        CaptureUi.chip(
            activity = activity,
            text = currentRule.sourceLabel,
            textColor = sourceTextColor(currentRule.source),
            bgColor = sourceBgColor(currentRule.source),
            strokeColor = sourceBorderColor(currentRule.source),
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = dp(6) }
        },
    )
    fun styleStatusChip(tv: TextView, enabled: Boolean) {
        tv.text = if (enabled) "已启用" else "已停用"
        tv.setTextColor(if (enabled) CaptureUi.success(activity) else CaptureUi.textMuted(activity))
        tv.background = CaptureUi.roundedBg(
            fillColor = if (enabled) CaptureUi.successSoft(activity) else CaptureUi.bgSubtle(activity),
            radiusPx = dp(8),
            strokeWidthPx = dp(1),
            strokeColor = if (enabled) CaptureUi.successBorder(activity) else CaptureUi.border(activity),
        )
    }
    statusChip = CaptureUi.chip(
        activity = activity,
        text = if (currentRule.enabled) "已启用" else "已停用",
        textColor = if (currentRule.enabled) CaptureUi.success(activity) else CaptureUi.textMuted(activity),
        bgColor = if (currentRule.enabled) CaptureUi.successSoft(activity) else CaptureUi.bgSubtle(activity),
        strokeColor = if (currentRule.enabled) CaptureUi.successBorder(activity) else CaptureUi.border(activity),
    )
    chipRow.addView(statusChip)
    card.addView(chipRow)

    sw.setOnCheckedChangeListener { _, checked ->
        if (checked != currentRule.enabled) {
            val old = currentRule.enabled
            currentRule = currentRule.copy(enabled = checked)
            titleTv.setTextColor(if (checked) CaptureUi.textPrimary(activity) else CaptureUi.textMuted(activity))
            styleStatusChip(statusChip, checked)
            scope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        RuleBundleStore.setEnabled(activity, currentRule, checked)
                    }
                    updateLocalRuleEnabled(currentRule, checked)
                    toast(if (checked) "已启用「${currentRule.name}」" else "已停用「${currentRule.name}」")
                } catch (t: Throwable) {
                    currentRule = currentRule.copy(enabled = old)
                    sw.isChecked = old
                    titleTv.setTextColor(if (old) CaptureUi.textPrimary(activity) else CaptureUi.textMuted(activity))
                    styleStatusChip(statusChip, old)
                    updateLocalRuleEnabled(currentRule, old)
                    toast("保存启停失败：${t.message ?: t.javaClass.simpleName}")
                }
            }
        }
    }

    val actionRow = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(0, dp(9), 0, 0)
    }
    if (rule.isUser) {
        addAction(actionRow, "编辑", CaptureUi.brand(activity), CaptureUi.brandSoft(activity), CaptureUi.brandBorder(activity)) {
            openRuleEditor(rule, bundle)
        }
        addAction(actionRow, "原始 JS", CaptureUi.textSecondary(activity), CaptureUi.bgSubtle(activity), CaptureUi.border(activity)) {
            showRawJsEditor(rule, bundle)
        }
    }
    addAction(actionRow, "测试", CaptureUi.textSecondary(activity), CaptureUi.bgSubtle(activity), CaptureUi.border(activity)) {
        showRuleTestDialog(rule, bundle.common)
    }
    if (!rule.isUser) {
        addAction(actionRow, "复制并编辑", CaptureUi.success(activity), CaptureUi.successSoft(activity), CaptureUi.successBorder(activity)) {
            copyAsMine(rule, bundle, editAfter = true)
        }
    } else {
        addAction(actionRow, "删除", CaptureUi.danger(activity), CaptureUi.dangerSoft(activity), CaptureUi.dangerBorder(activity)) {
            confirmDelete(rule)
        }
    }
    card.addView(actionRow)
    return card
}

internal fun DataRuleViews.addAction(
    row: LinearLayout,
    text: String,
    textColor: Int,
    bgColor: Int,
    strokeColor: Int,
    onClick: () -> Unit,
) {
    row.addView(
        CaptureUi.chip(
            activity = activity,
            text = text,
            textColor = textColor,
            bgColor = bgColor,
            strokeColor = strokeColor,
            onClick = onClick,
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = dp(6) }
        },
    )
}

internal fun DataRuleViews.sourceTextColor(source: String): Int = when (source) {
    RuleBundleCodec.SOURCE_USER -> CaptureUi.brand(activity)
    RuleBundleCodec.SOURCE_AI -> CaptureUi.warning(activity)
    RuleBundleCodec.SOURCE_IMPORT -> CaptureUi.success(activity)
    else -> CaptureUi.textSecondary(activity)
}

internal fun DataRuleViews.sourceBgColor(source: String): Int = when (source) {
    RuleBundleCodec.SOURCE_USER -> CaptureUi.brandSoft(activity)
    RuleBundleCodec.SOURCE_AI -> CaptureUi.warningSoft(activity)
    RuleBundleCodec.SOURCE_IMPORT -> CaptureUi.successSoft(activity)
    else -> CaptureUi.bgSubtle(activity)
}

internal fun DataRuleViews.sourceBorderColor(source: String): Int = when (source) {
    RuleBundleCodec.SOURCE_USER -> CaptureUi.brandBorder(activity)
    RuleBundleCodec.SOURCE_AI -> CaptureUi.warningBorder(activity)
    RuleBundleCodec.SOURCE_IMPORT -> CaptureUi.successBorder(activity)
    else -> CaptureUi.border(activity)
}
