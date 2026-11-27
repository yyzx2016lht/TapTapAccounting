package com.taostudio.tapaccounting.capture.ui

import android.app.Activity
import androidx.appcompat.app.AlertDialog
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.text.Editable
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.taostudio.tapaccounting.R
import com.taostudio.tapaccounting.capture.CaptureApp
import com.taostudio.tapaccounting.capture.contract.AccountingContext
import com.taostudio.tapaccounting.capture.data.AssetMappingRule
import com.taostudio.tapaccounting.capture.rules.AccountingRuleEngine
import com.taostudio.tapaccounting.capture.rules.DefaultAccountingRuleEngine
import com.taostudio.tapaccounting.capture.stats.RuleHitInfo
import com.taostudio.tapaccounting.capture.stats.RuleHitStats
import com.taostudio.tapaccounting.data.local.AppDatabase
import com.taostudio.tapaccounting.data.local.entity.AccountingRule
import com.taostudio.tapaccounting.ui.dialog.OverlayDialogs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// ════════════════════════════════════════════════════════
//  Tab 1: 资产映射页（按记账账户分组 + 归档/未匹配折叠 + 原地无跳顶更新）
// ════════════════════════════════════════════════════════

internal fun RuleMappingViews.renderAssetMappingTab(
    rules: List<AssetMappingRule>,
    accountingContext: AccountingContext?,
    archivedAssetNames: List<String> = emptyList(),
): View {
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

    val activeAssets = accountingContext?.assets?.map { it.name }.orEmpty()
    val archivedAssets = archivedAssetNames
        .map { it.trim() }
        .filter { it.isNotEmpty() && activeAssets.none { a -> a.equals(it, ignoreCase = true) } }
        .distinctBy { it.lowercase() }
    val allAppAssets = (activeAssets + archivedAssets).distinctBy { it.lowercase() }
    val hasAppAssets = allAppAssets.isNotEmpty()

    val activeRules = rules.toMutableList()
    var currentQuery = ""
    var archivedExpanded = false
    var unmatchedExpanded = false

    val summaryTv = TextView(activity).apply {
        textSize = 12.5f
        setTextColor(CaptureUi.textSecondary(activity))
        setLineSpacing(0f, 1.2f)
        setPadding(0, dp(4), 0, if (hasAppAssets) 0 else dp(12))
    }

    fun updateSummary() {
        summaryTv.text = if (hasAppAssets) {
            buildString {
                append("已同步 ${activeAssets.size} 个在用账户")
                if (archivedAssets.isNotEmpty()) {
                    append("（另有 ${archivedAssets.size} 个已归档）")
                }
                append("，当前共 ${activeRules.size} 条映射规则；点账户旁「+」即可直接添加。")
            }
        } else {
            "暂未连上记账资产列表，仍可手动配置 ${activeRules.size} 条映射规则。"
        }
    }
    updateSummary()

    val infoCard = CaptureUi.card(activity).apply {
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = dp(12) }

        addView(TextView(activity).apply {
            text = "支付渠道 → 记账账户映射"
            textSize = 16f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(CaptureUi.textPrimary(activity))
        })
        addView(summaryTv)

        if (!hasAppAssets) {
            val btnRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
            btnRow.addView(
                CaptureUi.button(
                    activity = activity,
                    text = "+ 新增映射",
                    textColor = CaptureUi.onBrand(activity),
                    bgColor = CaptureUi.brand(activity),
                ) {
                    // 仅在未连上 App 资产列表时作为兜底入口
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
            )
            addView(btnRow)
        }
    }
    container.addView(infoCard)

    val searchBox = buildSearchBox("搜索账户或支付渠道（如：建设银行、3529、零钱）")
    container.addView(searchBox)

    val listHost = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
    }
    container.addView(listHost)

    lateinit var renderFiltered: (String) -> Unit

    fun applyLocalRulesUpdate(updatedRules: List<AssetMappingRule>) {
        activeRules.clear()
        activeRules.addAll(updatedRules)
        updateSummary()
        onAssetRulesMutated?.invoke(updatedRules)
        renderFiltered(currentQuery)
    }

    fun openDialog(existing: AssetMappingRule?, fixedTargetAsset: String?) {
        showEditAssetMappingDialog(
            existing = existing,
            fixedTargetAsset = fixedTargetAsset,
            appAssets = allAppAssets,
        ) { updatedRules ->
            applyLocalRulesUpdate(updatedRules)
        }
    }

    if (!hasAppAssets) {
        val btnRow = infoCard.getChildAt(infoCard.childCount - 1) as? LinearLayout
        btnRow?.getChildAt(0)?.setOnClickListener {
            openDialog(existing = null, fixedTargetAsset = null)
        }
    }

    fun buildRuleRow(
        rule: AssetMappingRule,
        showTargetSubtitle: Boolean,
    ): View {
        return buildAssetRuleRow(
            rule = rule,
            showTargetSubtitle = showTargetSubtitle,
            onToggle = { checked ->
                val idx = activeRules.indexOfFirst { it.id == rule.id }
                if (idx >= 0) {
                    activeRules[idx] = activeRules[idx].copy(enabled = checked)
                    onAssetRulesMutated?.invoke(activeRules.toList())
                }
                scope.launch {
                    withContext(Dispatchers.IO) {
                        CaptureApp.from(activity).database.assetMappingDao()
                            .update(rule.copy(enabled = checked))
                    }
                }
            },
            onEdit = {
                openDialog(existing = rule, fixedTargetAsset = null)
            },
            onDelete = {
                val savedY = scroll.scrollY
                scope.launch {
                    withContext(Dispatchers.IO) {
                        CaptureApp.from(activity).database.assetMappingDao().deleteById(rule.id)
                    }
                    val next = activeRules.filterNot { it.id == rule.id }
                    applyLocalRulesUpdate(next)
                    scroll.post { scroll.scrollTo(0, savedY) }
                }
            },
        )
    }

    fun buildAssetSectionCard(
        section: AssetMappingSection,
        canQuickAdd: Boolean,
        showUnlinkedChip: Boolean = false,
        bottomMarginDp: Int = 10,
    ): View {
        val groupCard = CaptureUi.card(activity, paddingH = 14, paddingV = 12, radiusDp = 14).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(bottomMarginDp) }
        }

        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(8))
        }
        header.addView(TextView(activity).apply {
            text = section.assetName
            textSize = 15f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(CaptureUi.textPrimary(activity))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        if (showUnlinkedChip) {
            header.addView(
                CaptureUi.chip(
                    activity = activity,
                    text = "App中未建此账户",
                    textColor = CaptureUi.warning(activity),
                    bgColor = CaptureUi.warningSoft(activity),
                    strokeColor = CaptureUi.warningBorder(activity),
                ).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { marginEnd = dp(6) }
                },
            )
        }
        header.addView(
            CaptureUi.chip(
                activity = activity,
                text = "${section.rules.size} 个渠道",
                textColor = if (section.rules.isEmpty()) CaptureUi.textMuted(activity) else CaptureUi.brand(activity),
                bgColor = if (section.rules.isEmpty()) CaptureUi.bgSubtle(activity) else CaptureUi.brandSoft(activity),
            ).apply {
                if (canQuickAdd) {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { marginEnd = dp(6) }
                }
            },
        )
        if (canQuickAdd) {
            header.addView(
                CaptureUi.chip(
                    activity = activity,
                    text = "+",
                    textColor = CaptureUi.brand(activity),
                    bgColor = CaptureUi.brandSoft(activity),
                    strokeColor = CaptureUi.brandBorder(activity),
                ) {
                    openDialog(existing = null, fixedTargetAsset = section.assetName)
                }.apply {
                    contentDescription = "为${section.assetName}添加映射"
                    setPadding(dp(11), dp(4), dp(11), dp(4))
                },
            )
        }
        groupCard.addView(header)

        if (section.rules.isEmpty()) {
            groupCard.addView(TextView(activity).apply {
                text = "暂无映射规则，点右侧 + 添加"
                textSize = 12f
                setTextColor(CaptureUi.textMuted(activity))
                setPadding(dp(2), dp(2), dp(2), dp(2))
            })
        } else {
            section.rules.forEachIndexed { idx, rule ->
                if (idx > 0) {
                    groupCard.addView(View(activity).apply {
                        setBackgroundColor(CaptureUi.divider(activity))
                        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
                    })
                }
                groupCard.addView(buildRuleRow(rule, showTargetSubtitle = false))
            }
        }
        return groupCard
    }

    fun buildCollapsibleHeader(
        title: String,
        countText: String,
        countColor: Int,
        countBg: Int,
        countBorder: Int = Color.TRANSPARENT,
        expanded: Boolean,
        onToggle: () -> Unit,
    ): View {
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setOnClickListener { onToggle() }
        }
        header.addView(TextView(activity).apply {
            text = title
            textSize = 14f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(CaptureUi.textSecondary(activity))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        header.addView(
            CaptureUi.chip(
                activity = activity,
                text = countText,
                textColor = countColor,
                bgColor = countBg,
                strokeColor = countBorder,
            ).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { marginEnd = dp(6) }
            },
        )
        header.addView(TextView(activity).apply {
            text = if (expanded) "收起" else "展开"
            textSize = 12f
            setTextColor(CaptureUi.brand(activity))
            setPadding(dp(6), dp(4), 0, dp(4))
            CaptureUi.applyTrailingIcon(
                this,
                activity,
                if (expanded) R.drawable.ic_chevron_up else R.drawable.ic_chevron_down,
                CaptureUi.brand(activity),
                10,
            )
        })
        return header
    }

    renderFiltered = { query ->
        val prevScrollY = scroll.scrollY
        currentQuery = query
        listHost.removeAllViews()
        val layout = buildAssetMappingLayout(
            rules = activeRules,
            activeAssetNames = activeAssets,
            archivedAssetNames = archivedAssets,
            query = query,
        )

        if (!layout.hasAppAssets) {
            if (layout.fallbackSections.isEmpty()) {
                listHost.addView(buildEmptyHint("没有匹配的资产映射规则"))
            } else {
                layout.fallbackSections.forEach { section ->
                    listHost.addView(
                        buildAssetSectionCard(
                            section = section,
                            canQuickAdd = false,
                            showUnlinkedChip = false,
                        )
                    )
                }
            }
            if (prevScrollY > 0) scroll.post { scroll.scrollTo(0, prevScrollY) }
        } else {
            val q = query.trim()
            val nothingMatched = layout.activeSections.isEmpty() &&
                layout.archivedSections.isEmpty() &&
                layout.unmatchedRules.isEmpty()
            if (nothingMatched) {
                listHost.addView(buildEmptyHint("没有匹配的账户或映射规则"))
            } else {
                layout.activeSections.forEach { section ->
                    listHost.addView(buildAssetSectionCard(section, canQuickAdd = true))
                }

                if (layout.archivedSections.isNotEmpty()) {
                    val showArchivedBody = archivedExpanded || q.isNotEmpty()
                    val archivedCard = CaptureUi.card(activity, paddingH = 14, paddingV = 12, radiusDp = 14).apply {
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        ).apply { bottomMargin = dp(10) }
                    }
                    val archivedRuleCount = layout.archivedSections.sumOf { it.rules.size }
                    archivedCard.addView(
                        buildCollapsibleHeader(
                            title = "已归档资产",
                            countText = "${layout.archivedSections.size} 个 · ${archivedRuleCount} 条",
                            countColor = CaptureUi.textMuted(activity),
                            countBg = CaptureUi.bgSubtle(activity),
                            expanded = showArchivedBody,
                        ) {
                            archivedExpanded = !archivedExpanded
                            renderFiltered(currentQuery)
                        }
                    )
                    if (showArchivedBody) {
                        archivedCard.addView(View(activity).apply {
                            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(8))
                        })
                        layout.archivedSections.forEachIndexed { idx, section ->
                            archivedCard.addView(
                                buildAssetSectionCard(
                                    section = section,
                                    canQuickAdd = true,
                                    bottomMarginDp = if (idx == layout.archivedSections.lastIndex) 0 else 8,
                                )
                            )
                        }
                    }
                    listHost.addView(archivedCard)
                }

                if (layout.unmatchedRules.isNotEmpty()) {
                    val showUnmatchedBody = unmatchedExpanded || q.isNotEmpty()
                    val unmatchedCard = CaptureUi.card(
                        activity = activity,
                        paddingH = 14,
                        paddingV = 12,
                        radiusDp = 14,
                        fillColor = CaptureUi.bgSurface(activity),
                        strokeColor = CaptureUi.warningBorder(activity),
                    ).apply {
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        ).apply { bottomMargin = dp(10) }
                    }
                    unmatchedCard.addView(
                        buildCollapsibleHeader(
                            title = "未匹配到 App 账户的规则",
                            countText = "${layout.unmatchedRules.size} 条",
                            countColor = CaptureUi.warning(activity),
                            countBg = CaptureUi.warningSoft(activity),
                            countBorder = CaptureUi.warningBorder(activity),
                            expanded = showUnmatchedBody,
                        ) {
                            unmatchedExpanded = !unmatchedExpanded
                            renderFiltered(currentQuery)
                        }
                    )
                    if (showUnmatchedBody) {
                        unmatchedCard.addView(TextView(activity).apply {
                            text = "这些规则指向的账户在记账中不存在（可能来自历史导入）。点「编辑」可改绑到现有账户，或点「删除」清理。"
                            textSize = 11.5f
                            setTextColor(CaptureUi.textSecondary(activity))
                            setLineSpacing(0f, 1.2f)
                            setPadding(0, dp(8), 0, dp(6))
                        })
                        layout.unmatchedRules.forEachIndexed { idx, rule ->
                            if (idx > 0) {
                                unmatchedCard.addView(View(activity).apply {
                                    setBackgroundColor(CaptureUi.divider(activity))
                                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
                                })
                            }
                            unmatchedCard.addView(buildRuleRow(rule, showTargetSubtitle = true))
                        }
                    }
                    listHost.addView(unmatchedCard)
                }

                if (prevScrollY > 0) {
                    scroll.post { scroll.scrollTo(0, prevScrollY) }
                }
            }
        }
    }

    searchBox.addTextChangedListener(object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
        override fun afterTextChanged(s: Editable?) {
            renderFiltered(s?.toString().orEmpty())
        }
    })
    renderFiltered("")

    return scroll
}

internal fun RuleMappingViews.buildAssetRuleRow(
    rule: AssetMappingRule,
    showTargetSubtitle: Boolean,
    onToggle: (Boolean) -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
): View {
    val row = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(6), dp(8), dp(6), dp(8))
        isClickable = true
        background = CaptureUi.rippleBg(activity, CaptureUi.bgSurface(activity))
    }
    val textCol = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
    }
    val tvPattern = TextView(activity).apply {
        text = rule.pattern
        textSize = 13.5f
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(if (rule.enabled) CaptureUi.textPrimary(activity) else CaptureUi.textMuted(activity))
    }
    textCol.addView(tvPattern)
    val modeLabel = if (rule.isRegex) "正则匹配" else "包含/精确匹配"
    val subLabel = if (showTargetSubtitle) {
        "原目标：${rule.targetAssetName.ifBlank { "未命名账户" }} · $modeLabel"
    } else {
        modeLabel
    }
    textCol.addView(TextView(activity).apply {
        text = subLabel
        textSize = 11f
        setTextColor(CaptureUi.textMuted(activity))
    })
    row.addView(textCol)

    val sw = Switch(activity).apply {
        isChecked = rule.enabled
        styleSwitch(this)
        setOnCheckedChangeListener { _, checked ->
            tvPattern.setTextColor(if (checked) CaptureUi.textPrimary(activity) else CaptureUi.textMuted(activity))
            onToggle(checked)
        }
    }
    row.addView(sw)

    row.addView(TextView(activity).apply {
        text = "编辑"
        textSize = 12f
        setTextColor(CaptureUi.brand(activity))
        setPadding(dp(8), dp(6), dp(6), dp(6))
        setOnClickListener { onEdit() }
    })

    row.addView(TextView(activity).apply {
        text = "删除"
        textSize = 12f
        setTextColor(activity.getColor(R.color.danger_color))
        setPadding(dp(6), dp(6), dp(4), dp(6))
        setOnClickListener { onDelete() }
    })

    row.setOnClickListener { sw.toggle() }
    return row
}

// ════════════════════════════════════════════════════════
//  Tab 2: 分类规则页（按目标分类聚合胶囊矩阵 + 就地即时启停 + 零跳顶）
// ════════════════════════════════════════════════════════

internal fun RuleMappingViews.renderCategoryRuleTab(
    rules: List<AccountingRule>,
    accountingContext: AccountingContext?,
    showInlineAddButton: Boolean = true,
): View {
    val scroll = ScrollView(activity).apply {
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        )
    }
    val container = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(14), dp(12), dp(14), dp(28))
    }
    scroll.addView(container)

    val categoryPaths = buildCategoryDisplayList(accountingContext)
    val activeRules = rules.toMutableList()
    fun computeConflictKeywords(list: List<AccountingRule>): Set<String> =
        list.groupBy { it.keyword.trim().lowercase() }
            .filterValues { grouped ->
                grouped.map { it.targetCategory?.trim().orEmpty() }.distinct().size > 1
            }
            .keys
    var conflictKeywords = computeConflictKeywords(activeRules)

    // 命中统计（只读）：null = 加载中；长按编辑弹窗内展示命中详情。
    var hitStats: Map<Long, RuleHitInfo>? = null

    // 来源筛选："ALL"、"USER"、"SEED"、"AI"
    var currentSourceFilter = "ALL"
    var currentQuery = ""
    lateinit var applyLocalCategoryRulesUpdate: (List<AccountingRule>) -> Unit

    val titleTv = TextView(activity).apply {
        text = "本地分类规则 · ${activeRules.size} 条"
        textSize = 15f
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(CaptureUi.textPrimary(activity))
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
    }

    val diagViews = mutableListOf<View>()
    val diagToggle = TextView(activity).apply {
        text = "测试工具 ▾"
        textSize = 12f
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(CaptureUi.textSecondary(activity))
        setPadding(dp(10), dp(5), dp(10), dp(5))
        background = CaptureUi.rippleBg(
            fillColor = CaptureUi.bgSegment(activity),
            radiusPx = dp(999),
        )
        setOnClickListener {
            val show = diagViews.firstOrNull()?.visibility != View.VISIBLE
            diagViews.forEach { it.visibility = if (show) View.VISIBLE else View.GONE }
            text = if (show) "测试工具 ▴" else "测试工具 ▾"
        }
    }

    val infoCard = CaptureUi.card(activity, paddingH = 14, paddingV = 12, radiusDp = 16).apply {
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = dp(10) }

        val topRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val textCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
        }
        textCol.addView(titleTv)
        textCol.addView(TextView(activity).apply {
            text = "轻点停用，长按编辑"
            textSize = 12f
            setTextColor(CaptureUi.textSecondary(activity))
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(0, dp(2), 0, 0)
        })
        topRow.addView(textCol)
        topRow.addView(diagToggle)

        if (showInlineAddButton) {
            topRow.addView(
                CaptureUi.button(
                    activity = activity,
                    text = "+ 新增",
                    textColor = CaptureUi.onBrand(activity),
                    bgColor = CaptureUi.brand(activity),
                    radiusDp = 999,
                    paddingH = 12,
                    paddingV = 6,
                    textSizeSp = 12.5f,
                ) {
                    showEditCategoryRuleDialog(null, categoryPaths) { updated ->
                        applyLocalCategoryRulesUpdate(updated)
                    }
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { marginStart = dp(6) }
                },
            )
        }
        addView(topRow)
    }
    container.addView(infoCard)

    // 规则测试框：输入备注，看实际命中哪条（同关键词冲突时也能看到优先级）
    val testInput = EditText(activity).apply {
        hint = "输入一条备注，例如：酸奶 / 星巴克 / 停车费"
        textSize = 13f
        isSingleLine = true
        setTextColor(CaptureUi.textPrimary(activity))
        setHintTextColor(CaptureUi.textMuted(activity))
        setPadding(dp(12), dp(9), dp(12), dp(9))
        background = CaptureUi.roundedBg(CaptureUi.bgSurface(activity), dp(10), dp(1), CaptureUi.border(activity))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = dp(8) }
    }
    val testCard = CaptureUi.card(activity, paddingH = 14, paddingV = 12, radiusDp = 14).apply {
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = dp(12) }
        addView(TextView(activity).apply {
            text = "测试一条备注"
            textSize = 15f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(CaptureUi.textPrimary(activity))
        })
        addView(TextView(activity).apply {
            text = "看看这条备注实际会命中哪条规则、被谁覆盖。"
            textSize = 12f
            setTextColor(CaptureUi.textSecondary(activity))
            setPadding(0, dp(2), 0, dp(8))
        })
        addView(testInput)
        addView(
            CaptureUi.button(
                activity = activity,
                text = "测试命中",
                textColor = CaptureUi.onBrand(activity),
                bgColor = CaptureUi.brand(activity),
            ) {
                val note = testInput.text?.toString()?.trim().orEmpty()
                if (note.isEmpty()) {
                    toast("先输入一条备注")
                    return@button
                }
                val matches = DefaultAccountingRuleEngine.matchAllNoteWithRules(activeRules, note)
                val msg = if (matches.isEmpty()) {
                    "没有分类规则命中「$note」，会走 AI 分类或保持待分类。"
                } else {
                    buildString {
                        append("「$note」命中 ${matches.size} 条：\n\n")
                        matches.take(8).forEachIndexed { index, match ->
                            append("${index + 1}. ${match.keyword} → ")
                            append(match.categoryName?.takeIf { it.isNotBlank() } ?: "未分类")
                            append("（${match.source}）\n")
                        }
                        if (matches.size > 8) append("… 还有 ${matches.size - 8} 条")
                    }
                }
                val dialog = dialogBuilder()
                    .setTitle("规则测试")
                    .setMessage(msg)
                    .setPositiveButton("知道了", null)
                    .create()
                OverlayDialogs.showPageCenterDialog(dialog, activity)
            },
        )
    }
    testCard.visibility = View.GONE
    diagViews.add(testCard)
    container.addView(testCard)

    // 最近学习：AI 学到的规则，支持一键撤销
    val recentHost = FrameLayout(activity)
    container.addView(recentHost)

    fun renderRecentCard() {
        recentHost.removeAllViews()
        val recentRules = activeRules
            .filter { it.source == AccountingRule.Source.AI && (it.learnedAt ?: 0L) > 0L }
            .sortedByDescending { it.learnedAt }
            .take(5)
        if (recentRules.isEmpty()) return
        val recentCard = CaptureUi.card(activity, paddingH = 14, paddingV = 10, radiusDp = 16).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(10) }
            val recentHeader = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, 0, 0, dp(4))
            }
            recentHeader.addView(TextView(activity).apply {
                text = "最近学习"
                textSize = 14f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(CaptureUi.textPrimary(activity))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            recentHeader.addView(TextView(activity).apply {
                text = "AI 刚学到的规则"
                textSize = 11.5f
                setTextColor(CaptureUi.textMuted(activity))
            })
            addView(recentHeader)
            recentRules.forEach { rule ->
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(2), 0, dp(2))
                }
                row.addView(TextView(activity).apply {
                    val leaf = rule.targetCategory?.substringAfterLast(" - ")
                        ?.substringAfterLast(" > ")?.trim()
                        ?: rule.targetCategory?.trim().orEmpty()
                    text = "${rule.keyword} → ${leaf.ifBlank { "未分类" }}"
                    textSize = 12.5f
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    setTextColor(CaptureUi.textSecondary(activity))
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = dp(8)
                    }
                })
                row.addView(
                    TextView(activity).apply {
                        text = "撤销"
                        textSize = 11.5f
                        setTypeface(typeface, Typeface.BOLD)
                        setTextColor(CaptureUi.textSecondary(activity))
                        setPadding(dp(10), dp(3), dp(10), dp(3))
                        background = CaptureUi.rippleBg(
                            fillColor = CaptureUi.bgSubtle(activity),
                            radiusPx = dp(999),
                            strokeWidthPx = dp(1),
                            strokeColor = CaptureUi.border(activity),
                        )
                        setOnClickListener {
                            scope.launch {
                                val latestRules = withContext(Dispatchers.IO) {
                                    val dao = CaptureApp.from(activity).database.accountingRuleDao()
                                    runCatching {
                                        dao.deleteById(rule.id)
                                        AccountingRuleEngine.invalidateCache()
                                    }
                                    dao.listAll()
                                }
                                applyLocalCategoryRulesUpdate(latestRules)
                            }
                        }
                    },
                )
                addView(row)
            }
        }
        recentHost.addView(recentCard)
    }
    renderRecentCard()

    // 短关键词体检：1–2 字 AI 规则如果还是“包含匹配”，容易误伤“苹果电脑”这类复合词。
    val shortHealthHost = FrameLayout(activity)
    shortHealthHost.visibility = View.GONE
    diagViews.add(shortHealthHost)
    container.addView(shortHealthHost)

    fun renderShortHealthCard() {
        shortHealthHost.removeAllViews()
        val shortKeywordRules = activeRules.filter {
            it.source == AccountingRule.Source.AI &&
                !it.isRegex &&
                it.keyword.trim().length <= 2 &&
                it.matchMode != AccountingRule.MatchMode.EXACT
        }
        if (shortKeywordRules.isEmpty()) return
        val healthCard = CaptureUi.card(activity, paddingH = 14, paddingV = 12, radiusDp = 14).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(12) }
            addView(TextView(activity).apply {
                text = "短关键词体检"
                textSize = 15f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(CaptureUi.textPrimary(activity))
            })
            addView(TextView(activity).apply {
                text = "这些 1–2 字规则会按“包含”匹配，可能把“苹果电脑”判成水果。"
                textSize = 12f
                setTextColor(CaptureUi.textSecondary(activity))
                setPadding(0, dp(2), 0, dp(8))
            })
            shortKeywordRules.take(6).forEach { rule ->
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(4), 0, dp(4))
                }
                row.addView(TextView(activity).apply {
                    val leaf = rule.targetCategory?.trim().orEmpty()
                    text = "${rule.keyword} → ${leaf.ifBlank { "未分类" }}"
                    textSize = 12.5f
                    setTextColor(CaptureUi.textSecondary(activity))
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                })
                row.addView(
                    CaptureUi.chip(
                        activity = activity,
                        text = "改为完全一致",
                        textColor = CaptureUi.brand(activity),
                        bgColor = CaptureUi.brandSoft(activity),
                    ) {
                        scope.launch {
                            val latestRules = withContext(Dispatchers.IO) {
                                val dao = CaptureApp.from(activity).database.accountingRuleDao()
                                runCatching {
                                    dao.upsert(
                                        rule.copy(
                                            matchMode = AccountingRule.MatchMode.EXACT,
                                            updatedAt = System.currentTimeMillis(),
                                        )
                                    )
                                    AccountingRuleEngine.invalidateCache()
                                }
                                dao.listAll()
                            }
                            toast("已改为完全一致：${rule.keyword}")
                            applyLocalCategoryRulesUpdate(latestRules)
                        }
                    },
                )
                addView(row)
            }
        }
        shortHealthHost.addView(healthCard)
    }
    renderShortHealthCard()

    // 完整「规则体检」（只读统计，不改规则引擎）：
    // 短关键词误伤风险数 / 冲突规则数 / 从未命中过的规则数 / 最近命中过的规则数。
    // 短关键词与冲突数可直接从规则列表算；命中两数等命中统计加载完再填，加载中显示「…」。
    val healthShortTv = TextView(activity).apply {
        textSize = 12.5f
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(CaptureUi.textPrimary(activity))
    }
    val healthConflictTv = TextView(activity).apply {
        textSize = 12.5f
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(CaptureUi.textPrimary(activity))
    }
    val healthNeverTv = TextView(activity).apply {
        textSize = 12.5f
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(CaptureUi.textPrimary(activity))
    }
    val healthRecentTv = TextView(activity).apply {
        textSize = 12.5f
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(CaptureUi.textPrimary(activity))
    }
    fun makeHealthRow(label: String, valueTv: TextView): View {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(3), 0, dp(3))
        }
        row.addView(TextView(activity).apply {
            text = label
            textSize = 12.5f
            setTextColor(CaptureUi.textSecondary(activity))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        row.addView(valueTv)
        return row
    }
    val fullHealthCard = CaptureUi.card(activity, paddingH = 14, paddingV = 12, radiusDp = 14).apply {
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = dp(12) }
        addView(TextView(activity).apply {
            text = "规则体检"
            textSize = 15f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(CaptureUi.textPrimary(activity))
        })
        addView(TextView(activity).apply {
            text = "只读统计：风险与冲突按现有规则列表算；命中数按已记账账单的规则来源聚合（30 天内算最近）。长按规则胶囊可查看单条命中统计。"
            textSize = 12f
            setTextColor(CaptureUi.textSecondary(activity))
            setLineSpacing(0f, 1.2f)
            setPadding(0, dp(2), 0, dp(8))
        })
        addView(makeHealthRow("短关键词误伤风险数", healthShortTv))
        addView(makeHealthRow("冲突规则数", healthConflictTv))
        addView(makeHealthRow("从未命中过的规则数", healthNeverTv))
        addView(makeHealthRow("最近命中过的规则数", healthRecentTv))
    }
    fullHealthCard.visibility = View.GONE
    diagViews.add(fullHealthCard)
    container.addView(fullHealthCard)

    fun updateFullHealth() {
        val stats = hitStats
        if (stats == null) {
            // 短关键词与冲突无需命中数据，立即可算；命中两数等加载完再填。
            val provisional = RuleHitStats.computeHealth(
                rules = activeRules,
                hitStats = emptyMap(),
            )
            healthShortTv.text = provisional.shortKeywordRiskCount.toString()
            healthConflictTv.text = provisional.conflictRuleCount.toString()
            healthNeverTv.text = "…"
            healthRecentTv.text = "…"
        } else {
            val report = RuleHitStats.computeHealth(
                rules = activeRules,
                hitStats = stats,
            )
            healthShortTv.text = report.shortKeywordRiskCount.toString()
            healthConflictTv.text = report.conflictRuleCount.toString()
            healthNeverTv.text = report.neverHitCount.toString()
            healthRecentTv.text = report.recentlyHitCount.toString()
        }
    }
    updateFullHealth()

    // 来源分段筛选胶囊栏
    val segmentRow = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        background = CaptureUi.roundedBg(CaptureUi.bgSegment(activity), dp(999))
        setPadding(dp(3), dp(3), dp(3), dp(3))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            dp(38),
        ).apply { bottomMargin = dp(10) }
    }

    data class FilterOption(val id: String, val title: String, val countProvider: () -> Int)
    val filterOptions = listOf(
        FilterOption("ALL", "全部") { activeRules.size },
        FilterOption("USER", "手动") { activeRules.count { it.source == AccountingRule.Source.USER } },
        FilterOption("SEED", "预置") { activeRules.count { it.source == AccountingRule.Source.SEED || it.source == AccountingRule.Source.IMPORT } },
        FilterOption("AI", "AI 学习") { activeRules.count { it.source == AccountingRule.Source.AI } },
    )

    val filterViews = ArrayList<TextView>()

    val searchBox = buildSearchBox("搜索规则关键词或分类（如：咖啡、餐饮）")
    container.addView(segmentRow)
    container.addView(searchBox)

    val listHost = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
    }
    container.addView(listHost)

    fun renderList() {
        listHost.removeAllViews()
        val q = currentQuery.trim()

        // 1. 过滤来源
        val sourceFiltered = when (currentSourceFilter) {
            "USER" -> activeRules.filter { it.source == AccountingRule.Source.USER }
            "SEED" -> activeRules.filter { it.source == AccountingRule.Source.SEED || it.source == AccountingRule.Source.IMPORT }
            "AI" -> activeRules.filter { it.source == AccountingRule.Source.AI }
            else -> activeRules
        }

        // 2. 过滤关键词 / 分类
        val queryFiltered = if (q.isEmpty()) {
            sourceFiltered
        } else {
            sourceFiltered.filter {
                it.keyword.contains(q, ignoreCase = true) ||
                    (it.targetCategory?.contains(q, ignoreCase = true) == true)
            }
        }

        if (queryFiltered.isEmpty()) {
            val hint = if (q.isNotEmpty()) "没有匹配「$q」的分类规则" else "暂无该来源的规则"
            listHost.addView(buildEmptyHint(hint))
            if (q.isNotEmpty() || currentSourceFilter != "ALL") {
                val resetBtn = TextView(activity).apply {
                    text = "清除筛选"
                    textSize = 13f
                    setTextColor(androidx.core.content.ContextCompat.getColor(activity, com.taostudio.tapaccounting.R.color.brand_primary))
                    setTypeface(typeface, Typeface.BOLD)
                    gravity = Gravity.CENTER
                    setPadding(dp(16), dp(8), dp(16), dp(8))
                    setOnClickListener {
                        currentQuery = ""
                        currentSourceFilter = "ALL"
                        (searchBox as? ViewGroup)?.let { vg ->
                            (0 until vg.childCount).forEach { idx ->
                                (vg.getChildAt(idx) as? EditText)?.setText("")
                            }
                        }
                        renderList()
                    }
                }
                listHost.addView(resetBtn)
            }
            return
        }

        // 3. 按目标分类聚合
        val grouped = queryFiltered.groupBy { it.targetCategory?.ifBlank { "未分类" } ?: "未分类" }

        grouped.forEach { (targetCat, catRules) ->
            val groupCard = CaptureUi.card(activity, paddingH = 14, paddingV = 12, radiusDp = 14).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(10) }
            }

            val header = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, 0, 0, dp(10))
            }
            header.addView(TextView(activity).apply {
                text = "$targetCat"
                textSize = 14.5f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(CaptureUi.textPrimary(activity))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            if (catRules.any { it.keyword.trim().lowercase() in conflictKeywords }) {
                header.addView(
                    CaptureUi.chip(
                        activity = activity,
                        text = "冲突",
                        textColor = CaptureUi.danger(activity),
                        bgColor = CaptureUi.dangerSoft(activity),
                    ).apply {
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        ).apply { marginEnd = dp(6) }
                    },
                )
            }
            header.addView(
                CaptureUi.chip(
                    activity = activity,
                    text = "+ 加词",
                    textColor = CaptureUi.brand(activity),
                    bgColor = CaptureUi.brandSoft(activity),
                ) {
                    showEditCategoryRuleDialog(
                        existing = AccountingRule(
                            keyword = "",
                            targetCategory = targetCat,
                        ),
                        categoryPaths = categoryPaths,
                    ) { updated ->
                        applyLocalCategoryRulesUpdate(updated)
                    }
                }
            )
            groupCard.addView(header)

            val flow = ChipsFlowLayout(activity, horizontalSpacing = dp(8), verticalSpacing = dp(8)).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
            }

            // 规则排序：优先级 USER > SEED/IMPORT > AI，同级按 id
            val sortedCatRules = catRules.sortedWith(DefaultAccountingRuleEngine.ruleComparator)

            sortedCatRules.forEach { rule ->
                val stats = hitStats
                flow.addView(
                    buildRuleCapsule(
                        rule,
                        categoryPaths,
                        activeRules,
                        hitInfo = stats?.get(rule.id),
                        statsLoading = stats == null,
                        onMutated = { updated -> applyLocalCategoryRulesUpdate(updated) },
                    )
                )
            }

            groupCard.addView(flow)
            listHost.addView(groupCard)
        }
    }

    fun updateSegmentUI() {
        filterOptions.forEachIndexed { index, opt ->
            val tv = filterViews.getOrNull(index) ?: return@forEachIndexed
            val selected = opt.id == currentSourceFilter
            tv.text = "${opt.title} ${opt.countProvider()}"
            if (selected) {
                tv.setTextColor(CaptureUi.textPrimary(activity))
                tv.setTypeface(null, Typeface.BOLD)
                tv.background = CaptureUi.roundedBg(CaptureUi.bgSurface(activity), dp(999), dp(1), CaptureUi.border(activity))
            } else {
                tv.setTextColor(CaptureUi.textSecondary(activity))
                tv.setTypeface(null, Typeface.NORMAL)
                tv.background = null
            }
        }
    }

    filterOptions.forEach { opt ->
        val tv = TextView(activity).apply {
            textSize = 12f
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(dp(4), 0, dp(4), 0)
            isClickable = true
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            setOnClickListener {
                if (currentSourceFilter != opt.id) {
                    currentSourceFilter = opt.id
                    updateSegmentUI()
                    renderList()
                }
            }
        }
        filterViews.add(tv)
        segmentRow.addView(tv)
    }

    updateSegmentUI()

    applyLocalCategoryRulesUpdate = { updatedRules ->
        activeRules.clear()
        activeRules.addAll(updatedRules)
        conflictKeywords = computeConflictKeywords(activeRules)
        titleTv.text = "本地分类规则 · ${activeRules.size} 条"
        renderRecentCard()
        renderShortHealthCard()
        updateFullHealth()
        updateSegmentUI()
        onCategoryRulesMutated?.invoke(updatedRules)
        renderList()
    }

    searchBox.addTextChangedListener(object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
        override fun afterTextChanged(s: Editable?) {
            currentQuery = s?.toString().orEmpty()
            renderList()
        }
    })

    renderList()

    // 异步只读加载命中统计：加载完后刷新体检数字与胶囊（取不到则全部显示“从未命中”）。
    scope.launch {
        val loaded = withContext(Dispatchers.IO) {
            runCatching { RuleHitStats.loadHitStats(activity) }.getOrDefault(emptyMap())
        }
        hitStats = loaded
        updateFullHealth()
        renderList()
    }

    return scroll
}

internal fun RuleMappingViews.buildRuleCapsule(
    initialRule: AccountingRule,
    categoryPaths: List<String>,
    activeRules: MutableList<AccountingRule>,
    hitInfo: RuleHitInfo? = null,
    statsLoading: Boolean = false,
    onMutated: ((List<AccountingRule>) -> Unit)? = null,
): View {
    var currentRule = initialRule
    val tv = TextView(activity).apply {
        textSize = 12.5f
        setTypeface(typeface, Typeface.BOLD)
        gravity = Gravity.CENTER
        setPadding(dp(12), dp(6), dp(12), dp(6))
        isClickable = true
        isFocusable = true
        layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
    }

    fun updateVisual(rule: AccountingRule) {
        val label = RuleHitStats.capsuleLabel(rule)
        tv.text = if (rule.source == AccountingRule.Source.AI) {
            // AI 规则只加克制的来源标记，颜色与手动/预置规则保持一致，
            // 避免用户误以为“只有绿色胶囊才生效”。
            val suffix = " · AI"
            SpannableStringBuilder(label).apply {
                val start = length
                append(suffix)
                setSpan(
                    ForegroundColorSpan(CaptureUi.aiTeal(activity)),
                    start,
                    length,
                    Spannable.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
                setSpan(
                    RelativeSizeSpan(0.85f),
                    start,
                    length,
                    Spannable.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
            }
        } else {
            label
        }

        if (rule.enabled) {
            tv.alpha = 1.0f
            tv.paintFlags = tv.paintFlags and Paint.STRIKE_THRU_TEXT_FLAG.inv()
            tv.setTextColor(CaptureUi.textPrimary(activity))
            tv.background = CaptureUi.rippleBg(
                fillColor = CaptureUi.brandSoft(activity),
                radiusPx = dp(999),
                strokeWidthPx = dp(1),
                strokeColor = CaptureUi.brandBorder(activity),
            )
        } else {
            tv.alpha = 0.45f
            tv.paintFlags = tv.paintFlags or Paint.STRIKE_THRU_TEXT_FLAG
            tv.setTextColor(CaptureUi.textMuted(activity))
            tv.background = CaptureUi.rippleBg(
                fillColor = CaptureUi.bgPage(activity),
                radiusPx = dp(999),
                strokeWidthPx = dp(1),
                strokeColor = CaptureUi.border(activity),
            )
        }
    }

    updateVisual(currentRule)

    // 短按关键词胶囊：直接就地切换「启用 / 停用」，立刻变暗置灰，零跳顶保证
    tv.setOnClickListener {
        val nextEnabled = !currentRule.enabled
        currentRule = currentRule.copy(
            enabled = nextEnabled,
            updatedAt = System.currentTimeMillis(),
        )
        val index = activeRules.indexOfFirst { it.id == currentRule.id }
        if (index >= 0) {
            activeRules[index] = currentRule
        }
        updateVisual(currentRule)

        val actionText = if (nextEnabled) "已启用「${currentRule.keyword}」规则" else "已停用「${currentRule.keyword}」规则"
        toast(actionText)

        scope.launch {
            withContext(Dispatchers.IO) {
                AppDatabase.getDatabase(activity).accountingRuleDao().updateEnabled(currentRule.id, nextEnabled)
                AccountingRuleEngine.invalidateCache()
            }
            onCategoryRulesMutated?.invoke(activeRules.toList())
        }
    }

    // 长按关键词胶囊：唤起规则编辑对话框
    tv.setOnLongClickListener {
        showEditCategoryRuleDialog(
            existing = currentRule,
            categoryPaths = categoryPaths,
            hitInfo = hitInfo,
            statsLoading = statsLoading,
        ) { updated ->
            onMutated?.invoke(updated)
        }
        true
    }

    return tv
}

