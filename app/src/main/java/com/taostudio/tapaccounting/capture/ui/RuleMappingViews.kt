package com.taostudio.tapaccounting.capture.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.taostudio.tapaccounting.Prefs
import com.taostudio.tapaccounting.R
import com.taostudio.tapaccounting.Utils
import com.taostudio.tapaccounting.ui.dialog.OverlayDialogs
import com.taostudio.tapaccounting.capture.CaptureApp
import com.taostudio.tapaccounting.capture.contract.AccountingContext
import com.taostudio.tapaccounting.capture.contract.CapturePayload
import com.taostudio.tapaccounting.capture.contract.CaptureSource
import com.taostudio.tapaccounting.capture.contract.CaptureSources
import com.taostudio.tapaccounting.capture.contract.LocalBillType
import com.taostudio.tapaccounting.capture.data.AssetMappingRule
import com.taostudio.tapaccounting.capture.data.CapturePrefs
import com.taostudio.tapaccounting.capture.CaptureInboxEvents
import com.taostudio.tapaccounting.capture.history.AutoAccountingRuleImporter
import com.taostudio.tapaccounting.capture.notify.CaptureBubbleManager
import com.taostudio.tapaccounting.capture.notify.CaptureNotifier
import com.taostudio.tapaccounting.capture.parse.CaptureRuleMatcher
import com.taostudio.tapaccounting.capture.rules.AccountingRuleEngine
import com.taostudio.tapaccounting.capture.rules.DefaultAccountingRuleEngine
import com.taostudio.tapaccounting.capture.stats.RuleHitInfo
import com.taostudio.tapaccounting.capture.stats.RuleHitStats
import com.taostudio.tapaccounting.data.local.AppDatabase
import com.taostudio.tapaccounting.data.local.entity.AccountingRule
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

internal data class AssetMappingSection(
    val assetName: String,
    val rules: List<AssetMappingRule>,
)

internal data class AssetMappingLayout(
    val hasAppAssets: Boolean,
    val activeSections: List<AssetMappingSection>,
    val archivedSections: List<AssetMappingSection>,
    val unmatchedRules: List<AssetMappingRule>,
    val fallbackSections: List<AssetMappingSection>,
)

internal fun buildAssetMappingLayout(
    rules: List<AssetMappingRule>,
    activeAssetNames: List<String>,
    archivedAssetNames: List<String>,
    query: String,
): AssetMappingLayout {
    val activeAssets = ArrayList<String>()
    val seenLower = HashSet<String>()
    activeAssetNames.forEach { raw ->
        val name = raw.trim()
        if (name.isNotEmpty() && seenLower.add(name.lowercase())) {
            activeAssets.add(name)
        }
    }
    val archivedAssets = ArrayList<String>()
    archivedAssetNames.forEach { raw ->
        val name = raw.trim()
        if (name.isNotEmpty() && seenLower.add(name.lowercase())) {
            archivedAssets.add(name)
        }
    }

    val hasAppAssets = activeAssets.isNotEmpty() || archivedAssets.isNotEmpty()
    val q = query.trim()

    if (!hasAppAssets) {
        val filtered = if (q.isEmpty()) {
            rules
        } else {
            rules.filter {
                it.pattern.contains(q, ignoreCase = true) ||
                    it.targetAssetName.contains(q, ignoreCase = true)
            }
        }
        val fallback = filtered
            .groupBy { it.targetAssetName.trim().ifBlank { "未命名账户" } }
            .map { (name, groupRules) -> AssetMappingSection(name, groupRules) }
        return AssetMappingLayout(
            hasAppAssets = false,
            activeSections = emptyList(),
            archivedSections = emptyList(),
            unmatchedRules = emptyList(),
            fallbackSections = fallback,
        )
    }

    val activeLookup = activeAssets.associateBy { it.lowercase() }
    val archivedLookup = archivedAssets.associateBy { it.lowercase() }
    val activeBuckets = LinkedHashMap<String, MutableList<AssetMappingRule>>()
    activeAssets.forEach { activeBuckets[it] = ArrayList() }
    val archivedBuckets = LinkedHashMap<String, MutableList<AssetMappingRule>>()
    archivedAssets.forEach { archivedBuckets[it] = ArrayList() }
    val unmatched = ArrayList<AssetMappingRule>()

    rules.forEach { rule ->
        val key = rule.targetAssetName.trim().lowercase()
        val activeCanonical = activeLookup[key]
        if (activeCanonical != null) {
            activeBuckets.getValue(activeCanonical).add(rule)
            return@forEach
        }
        val archivedCanonical = archivedLookup[key]
        if (archivedCanonical != null) {
            archivedBuckets.getValue(archivedCanonical).add(rule)
            return@forEach
        }
        unmatched.add(rule)
    }

    fun filterSections(
        orderedNames: List<String>,
        buckets: Map<String, List<AssetMappingRule>>,
    ): List<AssetMappingSection> {
        val result = ArrayList<AssetMappingSection>()
        orderedNames.forEach { name ->
            val groupRules = buckets[name].orEmpty()
            if (q.isEmpty()) {
                result.add(AssetMappingSection(name, groupRules))
            } else if (name.contains(q, ignoreCase = true)) {
                result.add(AssetMappingSection(name, groupRules))
            } else {
                val matchedRules = groupRules.filter {
                    it.pattern.contains(q, ignoreCase = true) ||
                        it.targetAssetName.contains(q, ignoreCase = true)
                }
                if (matchedRules.isNotEmpty()) {
                    result.add(AssetMappingSection(name, matchedRules))
                }
            }
        }
        return result
    }

    val filteredUnmatched = if (q.isEmpty()) {
        unmatched
    } else {
        unmatched.filter {
            it.pattern.contains(q, ignoreCase = true) ||
                it.targetAssetName.contains(q, ignoreCase = true)
        }
    }

    return AssetMappingLayout(
        hasAppAssets = true,
        activeSections = filterSections(activeAssets, activeBuckets),
        archivedSections = filterSections(archivedAssets, archivedBuckets),
        unmatchedRules = filteredUnmatched,
        fallbackSections = emptyList(),
    )
}

/**
 * 插件工作台 Tab 1（资产映射）、Tab 2（分类规则）、Tab 3（设置与调试）视图构建器。
 */
internal class RuleMappingViews(
    private val activity: Activity,
    private val scope: CoroutineScope,
    private val onDataChanged: () -> Unit,
) {
    var onSyncDataRules: (() -> Unit)? = null
    var onAssetRulesMutated: ((List<AssetMappingRule>) -> Unit)? = null
    var onCategoryRulesMutated: ((List<AccountingRule>) -> Unit)? = null
    private val density = activity.resources.displayMetrics.density
    private fun dp(v: Int): Int = (v * density + 0.5f).toInt()

    /** 全站统一的开关视觉：强调色轨道 + 高对比滑块，深浅色都清楚。 */
    private fun styleSwitch(sw: Switch) {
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
    //  Tab 1: 资产映射页（按记账账户分组 + 归档/未匹配折叠 + 原地无跳顶更新）
    // ════════════════════════════════════════════════════════

    fun buildAssetMappingTab(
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

    private fun buildAssetRuleRow(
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

    private fun showEditAssetMappingDialog(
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

        AlertDialog.Builder(activity)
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
            .show()
    }

    // ════════════════════════════════════════════════════════
    //  Tab 2: 分类规则页（按目标分类聚合胶囊矩阵 + 就地即时启停 + 零跳顶）
    // ════════════════════════════════════════════════════════

    fun buildCategoryRuleTab(
        rules: List<AccountingRule>,
        accountingContext: AccountingContext?,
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

        val categoryPaths = buildCategoryDisplayList(accountingContext)
        val activeRules = rules.toMutableList()
        fun computeConflictKeywords(list: List<AccountingRule>): Set<String> =
            list.groupBy { it.keyword.trim().lowercase() }
                .filterValues { grouped ->
                    grouped.map { it.targetCategory?.trim().orEmpty() }.distinct().size > 1
                }
                .keys
        var conflictKeywords = computeConflictKeywords(activeRules)

        // 命中统计（只读）：null = 加载中；加载完后按 ruleId 取数，取不到按“从未命中”。
        var hitStats: Map<Long, RuleHitInfo>? = null

        // 来源筛选："ALL"、"USER"、"SEED"、"AI"
        var currentSourceFilter = "ALL"
        var currentQuery = ""
        lateinit var applyLocalCategoryRulesUpdate: (List<AccountingRule>) -> Unit

        val titleTv = TextView(activity).apply {
            text = "本地分类规则（${activeRules.size} 条）"
            textSize = 16f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(CaptureUi.textPrimary(activity))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        val infoCard = CaptureUi.card(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(12) }

            val titleRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            titleRow.addView(titleTv)
            addView(titleRow)

            addView(TextView(activity).apply {
                text = "按目标分类聚合展示。短按关键词胶囊就地启用/停用（停用后变暗置灰）；长按关键词胶囊可编辑关键词与分类。"
                textSize = 12f
                setTextColor(CaptureUi.textSecondary(activity))
                setLineSpacing(0f, 1.2f)
                setPadding(0, dp(4), 0, dp(12))
            })

            val actionRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            actionRow.addView(
                CaptureUi.button(
                    activity = activity,
                    text = "+ 新增分类规则",
                    textColor = CaptureUi.onBrand(activity),
                    bgColor = CaptureUi.brand(activity),
                ) {
                    showEditCategoryRuleDialog(null, categoryPaths) { updated ->
                        applyLocalCategoryRulesUpdate(updated)
                    }
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
            )
            addView(actionRow)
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
                    val dialog = AlertDialog.Builder(activity)
                        .setTitle("规则测试")
                        .setMessage(msg)
                        .setPositiveButton("知道了", null)
                        .create()
                    dialog.show()
                },
            )
        }
        val diagViews = mutableListOf<View>()
        val diagToggle = TextView(activity).apply {
            text = "测试工具  ▾"
            textSize = 13f
            setTextColor(CaptureUi.textSecondary(activity))
            setPadding(dp(4), dp(6), dp(4), dp(10))
            setOnClickListener {
                val show = diagViews.firstOrNull()?.visibility != View.VISIBLE
                diagViews.forEach { it.visibility = if (show) View.VISIBLE else View.GONE }
                text = if (show) "测试工具  ▴" else "测试工具  ▾"
            }
        }
        container.addView(diagToggle)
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
            val recentCard = CaptureUi.card(activity, paddingH = 14, paddingV = 12, radiusDp = 14).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(12) }
                addView(TextView(activity).apply {
                    text = "最近学习"
                    textSize = 15f
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(CaptureUi.textPrimary(activity))
                })
                addView(TextView(activity).apply {
                    text = "AI 刚学到的规则；点「撤销」删除。"
                    textSize = 12f
                    setTextColor(CaptureUi.textSecondary(activity))
                    setPadding(0, dp(2), 0, dp(8))
                })
                recentRules.forEach { rule ->
                    val row = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(0, dp(4), 0, dp(4))
                    }
                    row.addView(TextView(activity).apply {
                        val leaf = rule.targetCategory?.substringAfterLast(" - ")
                            ?.substringAfterLast(" > ")?.trim()
                            ?: rule.targetCategory?.trim().orEmpty()
                        text = "${rule.keyword} → ${leaf.ifBlank { "未分类" }}"
                        textSize = 12.5f
                        setTextColor(CaptureUi.textSecondary(activity))
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    })
                    row.addView(
                        CaptureUi.chip(
                            activity = activity,
                            text = "撤销",
                            textColor = CaptureUi.textSecondary(activity),
                            bgColor = CaptureUi.bgSubtle(activity),
                            strokeColor = CaptureUi.border(activity),
                        ) {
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
                text = "只读统计：风险与冲突按现有规则列表算；命中数按已记账账单的规则来源聚合（30 天内算最近）。每条规则胶囊上也有命中次数/最近命中。"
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
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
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

        filterOptions.forEach { opt ->
            val tv = TextView(activity).apply {
                textSize = 11.5f
                gravity = Gravity.CENTER
                setPadding(dp(9), dp(5), dp(9), dp(5))
                isClickable = true
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(4)
                }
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
            titleTv.text = "本地分类规则（${activeRules.size} 条）"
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

    private fun buildRuleCapsule(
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
            setPadding(dp(11), dp(6), dp(11), dp(6))
            isClickable = true
            isFocusable = true
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }

        fun updateVisual(rule: AccountingRule) {
            val sourceLabel = when (rule.source) {
                AccountingRule.Source.AI -> "AI · "
                AccountingRule.Source.USER -> "手动 · "
                AccountingRule.Source.SEED, AccountingRule.Source.IMPORT -> "预置 · "
                else -> ""
            }
            tv.text = "$sourceLabel${rule.keyword}" +
                RuleHitStats.hitSuffix(hitInfo, statsLoading)

            if (rule.enabled) {
                tv.alpha = 1.0f
                when (rule.source) {
                    AccountingRule.Source.AI -> {
                        tv.setTextColor(CaptureUi.aiTeal(activity))
                        tv.background = CaptureUi.rippleBg(
                            fillColor = CaptureUi.aiTealSoft(activity),
                            radiusPx = dp(8),
                            strokeWidthPx = dp(1),
                            strokeColor = CaptureUi.aiTealBorder(activity),
                        )
                    }
                    AccountingRule.Source.USER -> {
                        tv.setTextColor(CaptureUi.brand(activity))
                        tv.background = CaptureUi.rippleBg(
                            fillColor = CaptureUi.brandSoft(activity),
                            radiusPx = dp(8),
                            strokeWidthPx = dp(1),
                            strokeColor = CaptureUi.brandBorder(activity),
                        )
                    }
                    else -> {
                        tv.setTextColor(CaptureUi.textPrimary(activity))
                        tv.background = CaptureUi.rippleBg(
                            fillColor = CaptureUi.bgSubtle(activity),
                            radiusPx = dp(8),
                            strokeWidthPx = dp(1),
                            strokeColor = CaptureUi.border(activity),
                        )
                    }
                }
            } else {
                tv.alpha = 0.45f
                tv.setTextColor(CaptureUi.textMuted(activity))
                tv.background = CaptureUi.rippleBg(
                    fillColor = CaptureUi.bgPage(activity),
                    radiusPx = dp(8),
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
            showEditCategoryRuleDialog(currentRule, categoryPaths) { updated ->
                onMutated?.invoke(updated)
            }
            true
        }

        return tv
    }

    private fun showEditCategoryRuleDialog(
        existing: AccountingRule?,
        categoryPaths: List<String>,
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
        val builder = AlertDialog.Builder(activity)
            .setTitle(dialogTitle)
            .setView(layout)
            .setPositiveButton("保存", null)
            .setNegativeButton("取消", null)

        if (existing != null && existing.id != 0L) {
            builder.setNeutralButton("删除规则") { _, _ ->
                if (existing.source == AccountingRule.Source.SEED || existing.source == AccountingRule.Source.IMPORT) {
                    AlertDialog.Builder(activity)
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
                        .show()
                } else {
                    val deleteDialog = AlertDialog.Builder(activity)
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
                    deleteDialog.show()
                    deleteDialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(
                        androidx.core.content.ContextCompat.getColor(activity, com.taostudio.tapaccounting.R.color.danger_color)
                    )
                }
            }
        }

        val dialog = builder.create()
        dialog.show()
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

    // ════════════════════════════════════════════════════════
    //  Tab 3: 设置与调试页
    // ════════════════════════════════════════════════════════

    private data class ModeChoice(
        val key: String,
        val row: LinearLayout,
        val title: TextView,
        val desc: TextView,
    )

    private fun buildRuleModeCard(): View {
        val card = CaptureUi.card(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(12) }
            addView(TextView(activity).apply {
                text = "分类与规则"
                textSize = 16f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(CaptureUi.textPrimary(activity))
            })
            addView(TextView(activity).apply {
                text = "下面两个开关互相独立：上面只管“分类要不要先确认”，下面只管“保存后要不要写规则”。"
                textSize = 12.5f
                setTextColor(CaptureUi.textSecondary(activity))
                setLineSpacing(0f, 1.2f)
                setPadding(0, dp(4), 0, dp(10))
            })
        }

        fun paint(choices: List<ModeChoice>, selectedKey: String) {
            choices.forEach { choice ->
                val selected = choice.key == selectedKey
                choice.row.background = CaptureUi.rippleBg(
                    fillColor = if (selected) CaptureUi.brandSoft(activity) else CaptureUi.bgSubtle(activity),
                    radiusPx = dp(12),
                    strokeWidthPx = dp(1),
                    strokeColor = if (selected) CaptureUi.brand(activity) else CaptureUi.border(activity),
                )
                choice.title.setTextColor(if (selected) CaptureUi.brand(activity) else CaptureUi.textPrimary(activity))
            }
        }

        fun makeChoice(
            key: String,
            title: String,
            desc: String,
            onClick: () -> Unit,
        ): ModeChoice {
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(13), dp(10), dp(13), dp(10))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(8) }
                isClickable = true
                setOnClickListener { onClick() }
            }
            val titleView = TextView(activity).apply {
                text = title
                textSize = 13.5f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(CaptureUi.textPrimary(activity))
            }
            val descView = TextView(activity).apply {
                text = desc
                textSize = 11.5f
                setTextColor(CaptureUi.textSecondary(activity))
                setPadding(0, dp(2), 0, 0)
            }
            row.addView(titleView)
            row.addView(descView)
            return ModeChoice(key, row, titleView, descView)
        }

        fun sectionLabel(text: String): TextView = TextView(activity).apply {
            this.text = text
            textSize = 12.5f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(CaptureUi.textMuted(activity))
            setPadding(0, dp(6), 0, dp(6))
        }

        var aiMode = CapturePrefs.getAiCategoryMode(activity)
        val aiSection = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        aiSection.addView(sectionLabel("AI 分类后"))
        val aiChoices = mutableListOf<ModeChoice>()
        fun addAi(key: String, title: String, desc: String) {
            val choice = makeChoice(key, title, desc) {
                aiMode = key
                CapturePrefs.setAiCategoryMode(activity, key)
                paint(aiChoices, aiMode)
            }
            aiChoices += choice
            aiSection.addView(choice.row)
        }
        addAi(CapturePrefs.AI_CATEGORY_CONFIRM, "先确认", "只控制分类：AI 分类后先显示建议，点确认才入账")
        addAi(CapturePrefs.AI_CATEGORY_DIRECT, "直接入账再提示", "只控制分类：AI 分类后直接记账，结果卡可改")
        card.addView(aiSection)
        paint(aiChoices, aiMode)

        var learnMode = CapturePrefs.getRuleLearnMode(activity)
        val learnSection = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        learnSection.addView(sectionLabel("规则学习方式"))
        val learnChoices = mutableListOf<ModeChoice>()
        fun addLearn(key: String, title: String, desc: String) {
            val choice = makeChoice(key, title, desc) {
                learnMode = key
                CapturePrefs.setRuleLearnMode(activity, key)
                paint(learnChoices, learnMode)
            }
            learnChoices += choice
            learnSection.addView(choice.row)
        }
        addLearn(CapturePrefs.RULE_LEARN_AUTO, "直接学", "保存成功后静默写入规则，并提示已记住（受上面“先确认”影响：确认分类后仍会直接学）")
        addLearn(CapturePrefs.RULE_LEARN_ASK, "问一次", "入账后出结果卡问一次，同意才学习；和上面的分类确认独立")
        addLearn(CapturePrefs.RULE_LEARN_OFF, "不学", "不自动新建规则；已有规则修正提示仍然保留")
        card.addView(learnSection)
        paint(learnChoices, learnMode)

        return card
    }

    fun buildSettingsTab(
        onSimulateExpense: () -> Unit,
        onSimulateWcdb: () -> Unit,
        onTestRuleSamples: (() -> Unit)? = null,
        onCustomSimulateExpense: ((billType: Int) -> Unit)? = null,
    ): View {
        val scroll = ScrollView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            // 底部留足系统导航栏/手势条的呼吸位，避免最后一张卡被裁切。
            setPadding(dp(14), dp(14), dp(14), dp(52))
        }
        scroll.addView(container)

        val hasOverlayPerm = CaptureBubbleManager.canDrawOverlays(activity)
        var bubbleEnabled = CapturePrefs.isBubbleEnabled(activity)
        var notifEnabled = CapturePrefs.isNotificationEnabled(activity)

        val promptCard = CaptureUi.card(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(12) }

            addView(TextView(activity).apply {
                text = "付款瞬间提醒方式"
                textSize = 16f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(CaptureUi.textPrimary(activity))
            })
            addView(TextView(activity).apply {
                text = "付款成功时怎么提醒你？可多选，也可全关。"
                textSize = 12.5f
                setTextColor(CaptureUi.textSecondary(activity))
                setLineSpacing(0f, 1.2f)
                setPadding(0, dp(4), 0, dp(12))
            })

            data class OptionItem(
                val key: String,
                val title: String,
                val desc: String,
            )
            val optionItems = listOf(
                OptionItem(
                    "BUBBLE",
                    "底部小气泡",
                    "付款后在屏幕下方浮出，点开可补备注",
                ),
                OptionItem(
                    "NOTIFICATION",
                    "下拉通知栏待记",
                    "通知栏展示分组待记卡片，支持每笔快捷补备注与跳过",
                ),
                OptionItem(
                    "SILENT",
                    "完全静默",
                    "付款时不打扰，攒到待记里统一处理",
                ),
            )

            class OptionViewHolder(
                val card: LinearLayout,
                val iconView: ImageView,
                val titleView: TextView,
                val descView: TextView,
            )

            val viewHolders = mutableMapOf<String, OptionViewHolder>()

            fun updateViewsState() {
                val silent = !bubbleEnabled && !notifEnabled
                optionItems.forEach { item ->
                    val isChecked = when (item.key) {
                        "BUBBLE" -> bubbleEnabled
                        "NOTIFICATION" -> notifEnabled
                        "SILENT" -> silent
                        else -> false
                    }
                    val holder = viewHolders[item.key] ?: return@forEach
                    holder.card.background = CaptureUi.rippleBg(
                        fillColor = if (isChecked) CaptureUi.brandSoft(activity) else CaptureUi.bgSubtle(activity),
                        radiusPx = dp(12),
                        strokeWidthPx = dp(1),
                        strokeColor = if (isChecked) CaptureUi.brand(activity) else CaptureUi.border(activity),
                    )
                    holder.iconView.setImageDrawable(
                        CaptureUi.tintedDrawable(
                            activity,
                            if (isChecked) R.drawable.ic_book_selected_check else R.drawable.ic_book_unselected_box,
                            if (isChecked) CaptureUi.brand(activity) else CaptureUi.textMuted(activity),
                        )
                    )
                    holder.titleView.setTextColor(if (isChecked) CaptureUi.brand(activity) else CaptureUi.textPrimary(activity))
                }
            }

            optionItems.forEach { item ->
                val optionCard = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(13), dp(11), dp(13), dp(11))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { bottomMargin = dp(8) }
                }
                val checkIcon = ImageView(activity).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(18), dp(18)).apply {
                        marginEnd = dp(10)
                    }
                }
                optionCard.addView(checkIcon)

                val textCol = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                val titleTv = TextView(activity).apply {
                    text = item.title
                    textSize = 14f
                    setTypeface(typeface, Typeface.BOLD)
                }
                val descTv = TextView(activity).apply {
                    text = item.desc
                    textSize = 11.5f
                    setTextColor(CaptureUi.textSecondary(activity))
                    setPadding(0, dp(2), 0, 0)
                }
                textCol.addView(titleTv)
                textCol.addView(descTv)
                optionCard.addView(textCol)

                viewHolders[item.key] = OptionViewHolder(optionCard, checkIcon, titleTv, descTv)

                optionCard.setOnClickListener {
                    when (item.key) {
                        "BUBBLE" -> {
                            val newBubble = !bubbleEnabled
                            bubbleEnabled = newBubble
                            CapturePrefs.setBubbleEnabled(activity, newBubble)
                        }
                        "NOTIFICATION" -> {
                            val newNotif = !notifEnabled
                            notifEnabled = newNotif
                            CapturePrefs.setNotificationEnabled(activity, newNotif)
                        }
                        "SILENT" -> {
                            bubbleEnabled = false
                            notifEnabled = false
                            CapturePrefs.setSilent(activity)
                        }
                    }
                    updateViewsState()
                    scope.launch { CaptureNotifier.refreshAll(activity) }
                }

                addView(optionCard)
            }

            updateViewsState()

            if (!hasOverlayPerm) {
                addView(
                    CaptureUi.button(
                        activity = activity,
                        text = "授权插件悬浮窗权限（用于底部轻气泡）",
                        textColor = CaptureUi.warning(activity),
                        bgColor = CaptureUi.warningSoft(activity),
                        strokeColor = CaptureUi.warningBorder(activity),
                    ) {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                            val intent = Intent(
                                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                Uri.parse("package:${activity.packageName}"),
                            )
                            runCatching { activity.startActivity(intent) }
                        }
                    }.apply {
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        ).apply { topMargin = dp(4) }
                    }
                )
            }
        }
        container.addView(promptCard)

        fun buildFeedbackRow(
            title: String,
            desc: String,
            checked: Boolean,
            onChecked: (Boolean) -> Unit,
        ): View {
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isClickable = true
                background = CaptureUi.rippleBg(activity, CaptureUi.bgSurface(activity))
                setPadding(0, dp(10), 0, dp(10))
            }
            val textCol = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            textCol.addView(TextView(activity).apply {
                text = title
                textSize = 14f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(CaptureUi.textPrimary(activity))
            })
            textCol.addView(TextView(activity).apply {
                text = desc
                textSize = 11.5f
                setTextColor(CaptureUi.textSecondary(activity))
                setLineSpacing(0f, 1.2f)
                setPadding(0, dp(2), dp(8), 0)
            })
            row.addView(textCol)
            val sw = Switch(activity).apply {
                isChecked = checked
                styleSwitch(this)
                setOnCheckedChangeListener { _, value -> onChecked(value) }
            }
            row.addView(sw)
            row.setOnClickListener { sw.toggle() }
            return row
        }

        val feedbackCard = CaptureUi.card(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(12) }

            addView(TextView(activity).apply {
                text = "提醒反馈"
                textSize = 15f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(CaptureUi.textPrimary(activity))
            })
            addView(TextView(activity).apply {
                text = "入账成功时轻震提示"
                textSize = 12f
                setTextColor(CaptureUi.textSecondary(activity))
                setLineSpacing(0f, 1.2f)
                setPadding(0, dp(4), 0, dp(6))
            })
            addView(
                buildFeedbackRow(
                    title = "检测到账单时震动",
                    desc = "自动记账识别到一笔新账单时震动",
                    checked = CapturePrefs.isDetectVibrateEnabled(activity),
                ) { CapturePrefs.setDetectVibrateEnabled(activity, it) },
            )
            addView(
                buildFeedbackRow(
                    title = "入账成功震动",
                    desc = "气泡、通知栏、待记页入账成功后震动",
                    checked = Prefs.isSaveVibrateEnabled(activity),
                ) { Prefs.setSaveVibrateEnabled(activity, it) },
            )
        }
        container.addView(feedbackCard)
        container.addView(buildRuleModeCard())

        val transferDedupCard = CaptureUi.card(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(12) }

            val headerRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isClickable = true
                background = CaptureUi.rippleBg(activity, CaptureUi.bgSurface(activity))
            }
            val headerText = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            headerText.addView(TextView(activity).apply {
                text = "转账到账自动判重"
                textSize = 15f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(CaptureUi.textPrimary(activity))
            })
            headerText.addView(TextView(activity).apply {
                text = "给账户转账/提现后，收款方再推送的“入账/收款”通知默认归入「重复」，不再多记一笔收入。"
                textSize = 12f
                setTextColor(CaptureUi.textSecondary(activity))
                setLineSpacing(0f, 1.2f)
                setPadding(0, dp(2), dp(8), 0)
            })
            headerRow.addView(headerText)
            val swDedup = Switch(activity).apply {
                isChecked = CapturePrefs.isTransferIncomeDedupEnabled(activity)
                styleSwitch(this)
                setOnCheckedChangeListener { _, checked ->
                    CapturePrefs.setTransferIncomeDedupEnabled(activity, checked)
                }
            }
            headerRow.addView(swDedup)
            headerRow.setOnClickListener { swDedup.toggle() }
            addView(headerRow)

            addView(TextView(activity).apply {
                text = "匹配时间范围"
                textSize = 12f
                setTextColor(CaptureUi.textMuted(activity))
                setPadding(0, dp(12), 0, 0)
            })

            val windowRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(8), 0, 0)
            }
            val currentWindow = CapturePrefs.getTransferIncomeDedupWindowSeconds(activity)
            val presetOptions = listOf(
                60 to "1分钟",
                180 to "3分钟",
                300 to "5分钟",
                600 to "10分钟",
            )
            val presetSeconds = presetOptions.map { it.first }.toSet()
            val optionViews = mutableListOf<TextView>()
            lateinit var customTv: TextView

            fun styleCapsule(tv: TextView, isSel: Boolean) {
                tv.setTypeface(tv.typeface, if (isSel) Typeface.BOLD else Typeface.NORMAL)
                tv.setTextColor(if (isSel) CaptureUi.brand(activity) else CaptureUi.textSecondary(activity))
                tv.background = CaptureUi.rippleBg(
                    fillColor = if (isSel) CaptureUi.brandSoft(activity) else CaptureUi.bgSubtle(activity),
                    radiusPx = dp(999),
                    strokeWidthPx = dp(1),
                    strokeColor = if (isSel) CaptureUi.brand(activity) else CaptureUi.border(activity),
                )
            }

            fun updateWindowSelection(chosenSeconds: Int) {
                CapturePrefs.setTransferIncomeDedupWindowSeconds(activity, chosenSeconds)
                presetOptions.forEachIndexed { idx, (sec, _) ->
                    val isSel = sec == chosenSeconds
                    val tv = optionViews.getOrNull(idx) ?: return@forEachIndexed
                    styleCapsule(tv, isSel)
                }
                val isCustom = chosenSeconds !in presetSeconds
                customTv.text = if (isCustom) "${chosenSeconds}秒" else "自定义"
                styleCapsule(customTv, isCustom)
            }

            presetOptions.forEachIndexed { index, (seconds, label) ->
                val selected = currentWindow == seconds
                val tv = TextView(activity).apply {
                    text = label
                    textSize = 12.5f
                    gravity = Gravity.CENTER
                    styleCapsule(this, selected)
                    setPadding(dp(8), dp(7), dp(8), dp(7))
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (index > 0) marginStart = dp(6)
                    }
                    setOnClickListener { updateWindowSelection(seconds) }
                }
                optionViews.add(tv)
                windowRow.addView(tv)
            }

            val isCustomInitial = currentWindow !in presetSeconds
            customTv = TextView(activity).apply {
                text = if (isCustomInitial) "${currentWindow}秒" else "自定义"
                textSize = 12.5f
                gravity = Gravity.CENTER
                styleCapsule(this, isCustomInitial)
                setPadding(dp(8), dp(7), dp(8), dp(7))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(6)
                }
                setOnClickListener {
                    val input = EditText(activity).apply {
                        inputType = InputType.TYPE_CLASS_NUMBER
                        hint = "输入秒数 (10~3600)"
                        val cur = CapturePrefs.getTransferIncomeDedupWindowSeconds(activity)
                        if (cur !in presetSeconds) setText(cur.toString())
                    }
                    val container = FrameLayout(activity).apply {
                        setPadding(dp(20), dp(10), dp(20), dp(4))
                        addView(input)
                    }
                    AlertDialog.Builder(activity)
                        .setTitle("自定义匹配时间范围")
                        .setMessage("请输入转账与到账通知匹配的最大间隔（秒）：")
                        .setView(container)
                        .setPositiveButton("确定") { _, _ ->
                            val sec = input.text?.toString()?.toIntOrNull()
                            if (sec == null || sec < 10 || sec > 3600) {
                                toast("请输入 10~3600 之间的秒数")
                                return@setPositiveButton
                            }
                            updateWindowSelection(sec)
                        }
                        .setNegativeButton("取消", null)
                        .show()
                }
            }
            windowRow.addView(customTv)
            addView(windowRow)
        }
        container.addView(transferDedupCard)

        val debugCard = CaptureUi.card(activity).apply {
            addView(TextView(activity).apply {
                text = "调试与验证工具箱"
                textSize = 15f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(CaptureUi.textPrimary(activity))
                setPadding(0, 0, 0, dp(10))
            })

            val btnRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
            btnRow.addView(
                CaptureUi.button(
                    activity = activity,
                    text = "⚡ 模拟支出",
                    textColor = CaptureUi.success(activity),
                    bgColor = CaptureUi.successSoft(activity),
                    strokeColor = CaptureUi.successBorder(activity),
                ) { onSimulateExpense() }.apply {
                    setOnLongClickListener {
                        if (onCustomSimulateExpense != null) {
                            onCustomSimulateExpense(LocalBillType.TYPE_EXPENSE)
                        } else {
                            showCustomSimulateDialog(initialBillType = LocalBillType.TYPE_EXPENSE)
                        }
                        true
                    }
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) },
            )
            btnRow.addView(
                CaptureUi.button(
                    activity = activity,
                    text = "模拟收入",
                    textColor = CaptureUi.brand(activity),
                    bgColor = CaptureUi.brandSoft(activity),
                    strokeColor = CaptureUi.brandBorder(activity),
                ) { onSimulateWcdb() }.apply {
                    setOnLongClickListener {
                        if (onCustomSimulateExpense != null) {
                            onCustomSimulateExpense(LocalBillType.TYPE_INCOME)
                        } else {
                            showCustomSimulateDialog(initialBillType = LocalBillType.TYPE_INCOME)
                        }
                        true
                    }
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
            addView(btnRow)

            val clearLink = TextView(activity).apply {
                text = "清空待记历史"
                textSize = 12f
                setTextColor(CaptureUi.textMuted(activity))
                gravity = Gravity.CENTER
                setPadding(0, dp(10), 0, 0)
                setOnClickListener {
                    AlertDialog.Builder(activity)
                        .setTitle("清空历史")
                        .setMessage("确定清空全部待记历史吗？账单本身不受影响。")
                        .setPositiveButton("清空") { _, _ ->
                            scope.launch {
                                withContext(Dispatchers.IO) {
                                    CaptureApp.from(activity).repository.clearHistory()
                                }
                                toast("已清空待记历史")
                                onDataChanged()
                            }
                        }
                        .setNegativeButton("取消", null)
                        .show()
                }
            }
            addView(clearLink)
        }
        container.addView(debugCard)

        val migrationCard = CaptureUi.card(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(12) }

            addView(TextView(activity).apply {
                text = "从其他记账 App 导入"
                textSize = 15f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(CaptureUi.textPrimary(activity))
                setPadding(0, 0, 0, dp(6))
            })
            addView(TextView(activity).apply {
                text = "若曾使用过「自动记账 (52045)」，可在此按需导入历史分类/资产映射与数据规则。"
                textSize = 12f
                setTextColor(CaptureUi.textSecondary(activity))
                setLineSpacing(0f, 1.2f)
                setPadding(0, 0, 0, dp(10))
            })

            val mRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
            mRow.addView(
                CaptureUi.button(
                    activity = activity,
                    text = "从自动记账导入分类/资产",
                    textColor = CaptureUi.brand(activity),
                    bgColor = CaptureUi.brandSoft(activity),
                    strokeColor = CaptureUi.brandBorder(activity),
                    textSizeSp = 12f,
                ) { triggerAutoAccountingImport() },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.2f).apply { marginEnd = dp(8) },
            )
            mRow.addView(
                CaptureUi.button(
                    activity = activity,
                    text = "同步本机数据规则",
                    textColor = CaptureUi.textSecondary(activity),
                    bgColor = CaptureUi.bgSubtle(activity),
                    strokeColor = CaptureUi.border(activity),
                    textSizeSp = 12f,
                ) { onSyncDataRules?.invoke() },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
            addView(mRow)
        }
        container.addView(migrationCard)

        return scroll
    }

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

    private fun buildSearchBox(hintText: String): EditText = EditText(activity).apply {
        hint = hintText
        textSize = 13f
        isSingleLine = true
        setTextColor(CaptureUi.textPrimary(activity))
        setHintTextColor(CaptureUi.textMuted(activity))
        setPadding(dp(14), dp(10), dp(14), dp(10))
        background = CaptureUi.roundedBg(CaptureUi.bgSurface(activity), dp(12), dp(1), CaptureUi.border(activity))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = dp(10) }
    }

    private fun buildDialogInput(hint: String, initial: String): EditText = EditText(activity).apply {
        this.hint = hint
        setText(initial)
        isSingleLine = true
        textSize = 14f
        setTextColor(CaptureUi.textPrimary(activity))
        setHintTextColor(CaptureUi.textMuted(activity))
        setPadding(dp(12), dp(10), dp(12), dp(10))
        background = CaptureUi.roundedBg(CaptureUi.bgSubtle(activity), dp(10), dp(1), CaptureUi.border(activity))
    }

    private fun buildEmptyHint(text: String): View = TextView(activity).apply {
        this.text = text
        textSize = 13f
        gravity = Gravity.CENTER
        setTextColor(CaptureUi.textMuted(activity))
        setPadding(dp(16), dp(24), dp(16), dp(24))
    }

    private fun triggerAutoAccountingImport() {
        val progressDialog = AlertDialog.Builder(activity)
            .setTitle("正在从自动记账导入")
            .setMessage("正在连接本地 127.0.0.1:52045 拉取资产映射与分类规则...")
            .setCancelable(false)
            .create()
        progressDialog.show()

        scope.launch {
            val result = AutoAccountingRuleImporter.importFromLocalServer(activity)
            progressDialog.dismiss()
            if (result.isSuccess) {
                AlertDialog.Builder(activity)
                    .setTitle("导入成功")
                    .setMessage("成功同步导入：\n• 资产映射：${result.assetCount} 条\n• 分类规则：${result.categoryCount} 条")
                    .setPositiveButton("好的", null)
                    .show()
                onDataChanged()
            } else {
                AlertDialog.Builder(activity)
                    .setTitle("连接自动记账服务失败")
                    .setMessage("${result.error}\n\n排查建议：\n1. 确保同机已安装并运行「自动记账」\n2. 确保自动记账的本地核心服务已启动（端口 52045）\n3. 检查是否有权限或省电策略拦截了本机环回通信")
                    .setPositiveButton("知道了", null)
                    .show()
            }
        }
    }

    fun showCustomSimulateDialog(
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

        AlertDialog.Builder(activity)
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
            .show()
    }

    private fun simulateCustomCapture(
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

    private fun toast(msg: String) {
        Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
    }
}

/**
 * 矩阵流式胶囊布局容器：自动折行，保证多关键词胶囊整齐自然排列
 */
private class ChipsFlowLayout(
    context: Context,
    private val horizontalSpacing: Int = 0,
    private val verticalSpacing: Int = 0,
) : ViewGroup(context) {

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val widthSize = MeasureSpec.getSize(widthMeasureSpec)
        val maxWidth = widthSize - paddingLeft - paddingRight

        var currentLineWidth = 0
        var currentLineHeight = 0
        var totalHeight = 0
        var maxLineWidth = 0

        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child.visibility == GONE) continue

            measureChild(child, widthMeasureSpec, heightMeasureSpec)
            val childW = child.measuredWidth
            val childH = child.measuredHeight

            if (currentLineWidth + childW > maxWidth && currentLineWidth > 0) {
                maxLineWidth = maxOf(maxLineWidth, currentLineWidth - horizontalSpacing)
                totalHeight += currentLineHeight + verticalSpacing
                currentLineWidth = childW + horizontalSpacing
                currentLineHeight = childH
            } else {
                currentLineWidth += childW + horizontalSpacing
                currentLineHeight = maxOf(currentLineHeight, childH)
            }
        }

        maxLineWidth = maxOf(maxLineWidth, if (currentLineWidth > 0) currentLineWidth - horizontalSpacing else 0)
        totalHeight += currentLineHeight

        val finalWidth = resolveSize(maxLineWidth + paddingLeft + paddingRight, widthMeasureSpec)
        val finalHeight = resolveSize(totalHeight + paddingTop + paddingBottom, heightMeasureSpec)
        setMeasuredDimension(finalWidth, finalHeight)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val maxRight = (r - l) - paddingRight
        var curX = paddingLeft
        var curY = paddingTop
        var currentLineHeight = 0

        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child.visibility == GONE) continue

            val childW = child.measuredWidth
            val childH = child.measuredHeight

            if (curX + childW > maxRight && curX > paddingLeft) {
                curX = paddingLeft
                curY += currentLineHeight + verticalSpacing
                currentLineHeight = childH
            } else {
                currentLineHeight = maxOf(currentLineHeight, childH)
            }

            child.layout(curX, curY, curX + childW, curY + childH)
            curX += childW + horizontalSpacing
        }
    }
}

