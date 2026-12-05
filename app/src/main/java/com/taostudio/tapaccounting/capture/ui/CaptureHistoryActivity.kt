package com.taostudio.tapaccounting.capture.ui

import android.app.Activity
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.taostudio.tapaccounting.BuildConfig
import com.taostudio.tapaccounting.R
import com.taostudio.tapaccounting.capture.CaptureApp
import com.taostudio.tapaccounting.capture.contract.LocalBillType
import com.taostudio.tapaccounting.capture.data.AllowlistRule
import com.taostudio.tapaccounting.capture.data.CaptureEvent
import com.taostudio.tapaccounting.capture.data.FilteredCaptureRecord
import com.taostudio.tapaccounting.capture.data.FilteredCaptureStore
import com.taostudio.tapaccounting.capture.data.RuleBundleStore
import com.taostudio.tapaccounting.capture.history.AutoAccountingHistoryImporter
import com.taostudio.tapaccounting.capture.ingest.CaptureIngestCoordinator
import com.taostudio.tapaccounting.capture.parse.AutoAccountingRuleEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * 历史数据页：查看所有原始事件、规则命中情况，支持规则编写、测试与重跑。
 */
class CaptureHistoryActivity : Activity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    /** 颜色 token 统一从这个入口取，跟随系统深浅色。 */
    private val uiCtx: Context get() = this
    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
    private val dayKeyFormat = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())
    private val dayLabelFormat = SimpleDateFormat("MM-dd EEE", Locale.getDefault())

    private lateinit var summaryTotal: TextView
    private lateinit var summaryMatched: TextView
    private lateinit var summaryToday: TextView
    private lateinit var summaryCaption: TextView
    private lateinit var list: LinearLayout
    private lateinit var importButton: TextView
    private lateinit var allowlistButton: TextView

    private val dataRuleViews by lazy {
        DataRuleViews(
            activity = this,
            scope = scope,
            onDataChanged = { load() },
        )
    }

    private var filterTabs: List<TextView> = emptyList()
    private var filter = FILTER_ALL
    private var loadedEvents: List<CaptureEvent> = emptyList()
    private var loadedFilteredRecords: List<FilteredCaptureRecord> = emptyList()
    private var loadedAllowlist: List<AllowlistRule> = emptyList()
    private var totalCount = 0
    private var matchedCount = 0

    internal val uiScope: CoroutineScope get() = scope
    internal val listContainer: LinearLayout get() = list
    internal val filteredRecordsSnapshot: List<FilteredCaptureRecord> get() = loadedFilteredRecords
    internal val allowlistSnapshot: List<AllowlistRule> get() = loadedAllowlist

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildRoot())
        CaptureUi.applySystemBars(this)
        load()
    }

    override fun onResume() {
        super.onResume()
        load()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun buildRoot(): ViewGroup {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(CaptureUi.bgPage(uiCtx))
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(CaptureUi.bgSurface(uiCtx))
            setPadding(dp(4), dp(6), dp(6), dp(6))
            elevation = dp(2).toFloat()
            minimumHeight = dp(56)
        }
        topBar.addView(
            CaptureUi.iconButton(
                context = this,
                res = R.drawable.ic_chevron_left,
                tint = CaptureUi.textPrimary(uiCtx),
                contentDescription = "返回",
            ) { finish() },
        )

        val titleBlock = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setPadding(dp(2), 0, dp(8), 0)
        }
        titleBlock.addView(TextView(this).apply {
            text = "历史数据"
            textSize = 18f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(CaptureUi.textPrimary(uiCtx))
        })
        titleBlock.addView(TextView(this).apply {
            text = "捕获报文与规则匹配"
            textSize = 11f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(CaptureUi.textMuted(uiCtx))
            setPadding(0, dp(1), 0, 0)
        })
        topBar.addView(titleBlock)

        importButton = CaptureUi.button(
            activity = this,
            text = "导入",
            textColor = CaptureUi.textPrimary(uiCtx),
            bgColor = CaptureUi.bgSubtle(uiCtx),
            strokeColor = CaptureUi.border(uiCtx),
            radiusDp = 10,
            paddingH = 12,
            paddingV = 8,
            textSizeSp = 12.5f,
        ) { importHistory() }.apply {
            minimumHeight = dp(40)
        }
        topBar.addView(
            importButton,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = dp(2) },
        )

        topBar.addView(
            CaptureUi.iconButton(
                context = this,
                res = R.drawable.ic_refresh,
                tint = CaptureUi.textSecondary(uiCtx),
                contentDescription = "刷新",
            ) { load() },
        )
        root.addView(topBar)

        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
            clipToPadding = false
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(32))
        }
        content.addView(buildSummaryCard())
        content.addView(buildFilterRow())

        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(list)
        scroll.addView(content)
        root.addView(scroll)
        return root
    }

    private fun buildSummaryCard(): View {
        val card = CaptureUi.card(
            activity = this,
            paddingH = 16,
            paddingV = 14,
            radiusDp = 16,
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(12) }
        }

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        fun addMetric(label: String, valueColor: Int): TextView {
            val column = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val value = TextView(this).apply {
                text = "—"
                textSize = 18.5f
                setTypeface(typeface, Typeface.BOLD)
                fontFeatureSettings = "tnum"
                setTextColor(valueColor)
            }
            column.addView(value)
            column.addView(TextView(this).apply {
                text = label
                textSize = 11f
                setTextColor(CaptureUi.textMuted(uiCtx))
                setPadding(0, dp(2), 0, 0)
            })
            row.addView(column)
            return value
        }

        fun addMetricDivider() {
            row.addView(
                View(this).apply {
                    setBackgroundColor(CaptureUi.divider(uiCtx))
                    layoutParams = LinearLayout.LayoutParams(dp(1), dp(26))
                },
            )
        }

        summaryTotal = addMetric("事件总数", CaptureUi.textPrimary(uiCtx))
        addMetricDivider()
        summaryMatched = addMetric("规则命中", CaptureUi.success(uiCtx))
        addMetricDivider()
        summaryToday = addMetric("今天新增", CaptureUi.brand(uiCtx))
        card.addView(row)

        summaryCaption = TextView(this).apply {
            text = "暂无捕获报文"
            textSize = 11f
            setTextColor(CaptureUi.textMuted(uiCtx))
            setPadding(0, dp(10), 0, 0)
        }
        card.addView(summaryCaption)

        // 「重跑未匹配」「粘贴样本」「放行白名单」等宽三列齐平排布，视觉克制统一。
        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(10) }
        }
        actionRow.addView(
            CaptureUi.button(
                activity = this,
                text = "重跑未匹配",
                textColor = CaptureUi.brand(uiCtx),
                bgColor = CaptureUi.brandSoft(uiCtx),
                strokeColor = CaptureUi.brandBorder(uiCtx),
                radiusDp = 10,
                paddingH = 6,
                paddingV = 8,
                textSizeSp = 12f,
            ) { rematchUnmatchedEvents() },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) },
        )
        actionRow.addView(
            CaptureUi.button(
                activity = this,
                text = "粘贴样本",
                textColor = CaptureUi.aiTeal(uiCtx),
                bgColor = CaptureUi.aiTealSoft(uiCtx),
                strokeColor = CaptureUi.aiTealBorder(uiCtx),
                radiusDp = 10,
                paddingH = 6,
                paddingV = 8,
                textSizeSp = 12f,
            ) { showPasteSampleDialog() },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) },
        )
        allowlistButton = CaptureUi.button(
            activity = this,
            text = "放行白名单",
            textColor = CaptureUi.textPrimary(uiCtx),
            bgColor = CaptureUi.bgSubtle(uiCtx),
            strokeColor = CaptureUi.border(uiCtx),
            radiusDp = 10,
            paddingH = 6,
            paddingV = 8,
            textSizeSp = 12f,
        ) { showAllowlistManagerDialog() }
        actionRow.addView(
            allowlistButton,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.12f),
        )
        card.addView(actionRow)
        return card
    }

    private fun buildFilterRow(): View {
        val track = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(4), dp(4), dp(4), dp(4))
            background = CaptureUi.roundedBg(CaptureUi.bgSegment(uiCtx), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(10) }
        }

        filterTabs = listOf(
            "全部" to FILTER_ALL,
            "已命中" to FILTER_MATCHED,
            "未命中" to FILTER_UNMATCHED,
            "已筛除" to FILTER_FILTERED,
        ).map { (label, value) ->
            TextView(this).apply {
                text = label
                textSize = 12.5f
                gravity = Gravity.CENTER
                setPadding(dp(6), dp(8), dp(6), dp(8))
                layoutParams = LinearLayout.LayoutParams(
                    0,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    1f,
                )
                setOnClickListener {
                    if (filter != value) {
                        filter = value
                        updateFilterTabs()
                        renderFiltered(animate = true)
                    }
                }
            }.also { track.addView(it) }
        }
        updateFilterTabs()
        return track
    }

    private fun updateFilterTabs() {
        filterTabs.forEachIndexed { index, tab ->
            val selected = index == filter
            tab.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
            tab.setTextColor(if (selected) CaptureUi.textPrimary(uiCtx) else CaptureUi.textSecondary(uiCtx))
            tab.background = if (selected) {
                CaptureUi.roundedBg(CaptureUi.bgSurface(uiCtx), dp(9), dp(1), CaptureUi.border(uiCtx))
            } else {
                null
            }
            tab.elevation = if (selected) dp(1).toFloat() else 0f
        }
    }

    private fun load() {
        scope.launch {
            val app = CaptureApp.from(this@CaptureHistoryActivity)
            val events = withContext(Dispatchers.IO) { app.eventRepository.listRecent(500) }
            val total = withContext(Dispatchers.IO) { app.eventRepository.count() }
            val matched = withContext(Dispatchers.IO) { app.eventRepository.countMatched() }
            val filteredRecords = withContext(Dispatchers.IO) {
                FilteredCaptureStore.list(this@CaptureHistoryActivity)
            }
            val allowlist = withContext(Dispatchers.IO) {
                FilteredCaptureStore.listAllowlist(this@CaptureHistoryActivity)
            }
            totalCount = total
            matchedCount = matched
            loadedFilteredRecords = filteredRecords
            loadedAllowlist = allowlist
            render(events)
        }
    }

    private fun render(events: List<CaptureEvent>) {
        loadedEvents = events
        val todayCount = events.count { isToday(it.receivedAt) }

        summaryTotal.text = totalCount.toString()
        summaryMatched.text = if (totalCount > 0) {
            "${matchedCount * 100 / totalCount}%"
        } else {
            "—"
        }
        // 0% 命中用中性灰，别把「没有命中」渲染成绿色好消息。
        summaryMatched.setTextColor(
            if (matchedCount > 0) CaptureUi.success(uiCtx) else CaptureUi.textMuted(uiCtx),
        )
        summaryToday.text = todayCount.toString()
        summaryCaption.text = if (events.isEmpty()) {
            "暂无捕获报文"
        } else {
            "最近 ${events.size} 条"
        }
        allowlistButton.text = if (loadedAllowlist.isNotEmpty()) {
            "白名单 (${loadedAllowlist.size})"
        } else {
            "放行白名单"
        }
        filterTabs.getOrNull(FILTER_FILTERED)?.text = if (loadedFilteredRecords.isNotEmpty()) {
            "已筛除 ${loadedFilteredRecords.size}"
        } else {
            "已筛除"
        }
        renderFiltered(animate = false)
    }

    private fun renderFiltered(animate: Boolean = false) {
        list.removeAllViews()
        if (filter == FILTER_FILTERED) {
            renderFilteredTabContent()
            if (animate) CaptureUi.animateFadeSlideIn(list)
            return
        }
        val filtered = when (filter) {
            FILTER_MATCHED -> loadedEvents.filter { it.matched }
            FILTER_UNMATCHED -> loadedEvents.filterNot { it.matched }
            else -> loadedEvents
        }

        if (filtered.isEmpty()) {
            val noEvents = loadedEvents.isEmpty()
            list.addView(
                buildEmptyCard(
                    title = if (noEvents) "暂无捕获记录" else "没有符合筛选的事件",
                    desc = if (noEvents) {
                        "暂无捕获报文，付款或通知捕获后会显示在这里"
                    } else {
                        "切换到「全部」查看最近捕获的事件。"
                    },
                    actionText = if (noEvents) "导入历史数据" else "查看全部",
                    action = if (noEvents) {
                        { importHistory() }
                    } else {
                        {
                            filter = FILTER_ALL
                            updateFilterTabs()
                            renderFiltered(animate = true)
                        }
                    },
                ),
            )
            if (animate) CaptureUi.animateFadeSlideIn(list)
            return
        }

        val todayKey = dayKeyFormat.format(Date())
        val yesterdayKey = dayKeyFormat.format(Date(System.currentTimeMillis() - DAY_MILLIS))
        filtered.groupBy { dayKeyFormat.format(Date(it.receivedAt)) }
            .forEach { (key, dayEvents) ->
                val label = when (key) {
                    todayKey -> "今天 · ${key.substring(5)}"
                    yesterdayKey -> "昨天 · ${key.substring(5)}"
                    else -> dayLabelFormat.format(Date(dayEvents.first().receivedAt))
                }
                list.addView(dayHeader(label, dayEvents.size))
                dayEvents.forEach { event -> list.addView(renderEvent(event)) }
            }
        if (animate) {
            CaptureUi.animateFadeSlideIn(list)
        }
    }

    private fun dayHeader(label: String, count: Int): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(2), dp(8), dp(2), dp(6))
        addView(TextView(this@CaptureHistoryActivity).apply {
            text = label
            textSize = 12f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(CaptureUi.textSecondary(uiCtx))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        addView(TextView(this@CaptureHistoryActivity).apply {
            text = "$count 条"
            textSize = 11f
            setTextColor(CaptureUi.textMuted(uiCtx))
        })
    }

    private fun renderEvent(event: CaptureEvent): View {
        val card = CaptureUi.card(
            activity = this,
            paddingH = 14,
            paddingV = 12,
            radiusDp = 14,
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(8) }
            background = CaptureUi.rippleBg(
                fillColor = CaptureUi.bgSurface(uiCtx),
                radiusPx = dp(14),
                strokeWidthPx = dp(1),
                strokeColor = CaptureUi.border(uiCtx),
            )
            setOnClickListener { showRaw(event) }
        }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        topRow.addView(TextView(this).apply {
            textSize = 10.5f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(7), dp(2), dp(7), dp(2))
            CaptureUi.styleSourceBadge(this, uiCtx, event.source)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = dp(8) }
        })

        topRow.addView(TextView(this).apply {
            text = CaptureDisplayFormatter.extractEventTitle(event.source, event.merchant, event.rawJson)
            textSize = 14.5f
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(CaptureUi.textPrimary(uiCtx))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
        })

        val amount = event.amountCents
        val isRefund = event.localSubType == LocalBillType.SUBTYPE_REFUND
        val isIncome = event.localType == LocalBillType.TYPE_INCOME
        val isTransfer = event.localType == LocalBillType.TYPE_TRANSFER
        val prefix = when {
            isIncome || isRefund -> "+"
            isTransfer || event.localType == null -> ""
            else -> "-"
        }
        topRow.addView(TextView(this).apply {
            text = amount?.let { "$prefix${formatAmount(it)}" } ?: "—"
            textSize = 16f
            setTypeface(typeface, Typeface.BOLD)
            fontFeatureSettings = "tnum"
            setTextColor(
                when {
                    isIncome || isRefund -> CaptureUi.success(uiCtx)
                    amount == null -> CaptureUi.textMuted(uiCtx)
                    else -> CaptureUi.textPrimary(uiCtx)
                },
            )
        })
        card.addView(topRow)

        val snippet = CaptureDisplayFormatter.extractEventSnippet(event.rawJson)
        if (snippet.isNotBlank()) {
            card.addView(TextView(this).apply {
                text = snippet
                textSize = 12f
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setTextColor(CaptureUi.textSecondary(uiCtx))
                setLineSpacing(0f, 1.25f)
                setPadding(0, dp(6), 0, 0)
            })
        }

        val metaRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(7), 0, 0)
        }
        val meta = buildString {
            append(timeFormat.format(Date(event.receivedAt)))
            if (event.localType != null) {
                append(" · ").append(typeLabel(event))
            }
            event.categoryName?.takeIf { it.isNotBlank() }?.let {
                append(" · ").append(it)
            }
        }
        metaRow.addView(TextView(this).apply {
            text = meta
            textSize = 11f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(CaptureUi.textMuted(uiCtx))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
        })
        if (event.matched) {
            val hitText = event.ruleName?.takeIf { it.isNotBlank() }?.let { "命中 · $it" } ?: "已命中"
            metaRow.addView(TextView(this).apply {
                text = hitText
                textSize = 10.5f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                maxWidth = dp(170)
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(CaptureUi.success(uiCtx))
                setPadding(dp(7), dp(2), dp(7), dp(2))
                background = CaptureUi.roundedBg(
                    CaptureUi.successSoft(uiCtx), dp(6), dp(1), CaptureUi.successBorder(uiCtx),
                )
            })
        } else {
            metaRow.addView(TextView(this).apply {
                text = "点开可 AI 写规则"
                textSize = 11f
                setTextColor(CaptureUi.textMuted(uiCtx))
            })
        }
        card.addView(metaRow)
        return card
    }

    private fun buildEmptyCard(
        title: String,
        desc: String,
        actionText: String?,
        action: (() -> Unit)?,
    ): View {
        val card = CaptureUi.card(
            activity = this,
            paddingH = 22,
            paddingV = 30,
            radiusDp = 16,
        ).apply {
            gravity = Gravity.CENTER
        }

        val badge = FrameLayout(this).apply {
            background = CaptureUi.roundedBg(
                CaptureUi.bgSubtle(uiCtx),
                dp(999),
                dp(1),
                CaptureUi.border(uiCtx),
            )
        }
        card.addView(
            badge,
            LinearLayout.LayoutParams(dp(52), dp(52)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(12)
            },
        )
        badge.addView(
            CaptureUi.icon(this, R.drawable.ic_history, 24, CaptureUi.textSecondary(uiCtx)),
            FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER),
        )

        card.addView(TextView(this).apply {
            text = title
            textSize = 16f
            gravity = Gravity.CENTER
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(CaptureUi.textPrimary(uiCtx))
        })
        card.addView(TextView(this).apply {
            text = desc
            textSize = 12.5f
            gravity = Gravity.CENTER
            setTextColor(CaptureUi.textSecondary(uiCtx))
            setLineSpacing(0f, 1.25f)
            setPadding(dp(6), dp(6), dp(6), if (actionText != null) dp(16) else 0)
        })
        if (actionText != null && action != null) {
            card.addView(
                CaptureUi.button(
                    activity = this,
                    text = actionText,
                    textColor = CaptureUi.brand(uiCtx),
                    bgColor = CaptureUi.brandSoft(uiCtx),
                    strokeColor = CaptureUi.brandBorder(uiCtx),
                    paddingH = 18,
                    paddingV = 10,
                ) { action() },
            )
        }
        return card
    }

    private fun showRaw(event: CaptureEvent) {
        var dialog: Dialog? = null
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        val headerBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(4), dp(18), dp(10))
        }
        headerBox.addView(CaptureUi.sheetHandle(this))
        val eventTitle = CaptureDisplayFormatter.extractEventTitle(event.source, event.merchant, event.rawJson)
        val statusLabel = if (event.matched) {
            event.ruleName?.takeIf { it.isNotBlank() }?.let { "命中 · $it" } ?: "已命中"
        } else {
            "未命中规则"
        }
        headerBox.addView(
            CaptureUi.sheetHeader(
                activity = this,
                title = eventTitle,
                subtitle = "${CaptureUi.friendlySourceLabel(event.source)} · ${timeFormat.format(Date(event.receivedAt))} · $statusLabel",
            ) { dialog?.dismiss() },
        )
        root.addView(headerBox)

        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(2), dp(18), dp(12))
        }
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
            addView(body)
        }

        // 1. 可读正文 + 关键信息摘要卡
        val summaryCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(13), dp(11), dp(13), dp(11))
            background = CaptureUi.roundedBg(
                CaptureUi.bgSubtle(uiCtx),
                dp(12),
                dp(1),
                CaptureUi.border(uiCtx),
            )
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(10) }
        }
        val snippet = CaptureDisplayFormatter.extractEventSnippet(event.rawJson)
        summaryCard.addView(TextView(this).apply {
            text = snippet.ifBlank { "（无可读正文）" }
            textSize = 13.5f
            setTextColor(CaptureUi.textPrimary(uiCtx))
            setTextIsSelectable(true)
            setLineSpacing(0f, 1.35f)
        })

        val summaryMeta = buildList {
            event.amountCents?.let { cents ->
                val isRefund = event.localSubType == LocalBillType.SUBTYPE_REFUND
                val isIncome = event.localType == LocalBillType.TYPE_INCOME
                val isTransfer = event.localType == LocalBillType.TYPE_TRANSFER
                val prefix = when {
                    isIncome || isRefund -> "+"
                    isTransfer || event.localType == null -> ""
                    else -> "-"
                }
                add("金额" to "$prefix${formatAmount(cents)}")
            }
            if (event.localType != null) {
                add("类型" to typeLabel(event))
            }
            event.ruleName?.takeIf { it.isNotBlank() }?.let { add("规则" to it) }
            event.categoryName?.takeIf { it.isNotBlank() }?.let { add("分类" to it) }
            event.channel?.takeIf { it.isNotBlank() }?.let { add("渠道" to it) }
        }
        if (summaryMeta.isNotEmpty()) {
            summaryCard.addView(View(this).apply {
                setBackgroundColor(CaptureUi.divider(uiCtx))
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply {
                    topMargin = dp(10)
                    bottomMargin = dp(8)
                }
            })
            summaryMeta.chunked(2).forEachIndexed { idx, pair ->
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { if (idx > 0) topMargin = dp(6) }
                }
                pair.forEachIndexed { colIdx, (k, v) ->
                    val cell = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                            if (colIdx == 0 && pair.size > 1) marginEnd = dp(8)
                        }
                    }
                    cell.addView(TextView(this).apply {
                        text = k
                        textSize = 10.5f
                        setTextColor(CaptureUi.textMuted(uiCtx))
                    })
                    cell.addView(TextView(this).apply {
                        text = v
                        textSize = 12.5f
                        setTypeface(typeface, Typeface.BOLD)
                        if (k == "金额") fontFeatureSettings = "tnum"
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                        setTextColor(CaptureUi.textPrimary(uiCtx))
                        setPadding(0, dp(1), 0, 0)
                    })
                    row.addView(cell)
                }
                if (pair.size == 1) {
                    row.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
                }
                summaryCard.addView(row)
            }
        }
        body.addView(summaryCard)

        // 2. 原始 JSON 可折叠区（默认收起 + 一键复制）
        val raw = event.rawJson
        val shown = if (raw.length <= MAX_RAW_CHARS) {
            raw
        } else {
            raw.take(MAX_RAW_CHARS) + "\n…（已截断，复制会得到完整 JSON）"
        }
        var rawExpanded = false
        val rawToggle = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(9), dp(10), dp(9))
            background = CaptureUi.rippleBg(
                CaptureUi.bgSubtle(uiCtx),
                dp(10),
                dp(1),
                CaptureUi.border(uiCtx),
            )
        }
        rawToggle.addView(TextView(this).apply {
            text = "查看原始 JSON"
            textSize = 12.5f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(CaptureUi.textSecondary(uiCtx))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        rawToggle.addView(
            CaptureUi.chip(
                activity = this,
                text = "复制",
                textColor = CaptureUi.brand(uiCtx),
                bgColor = CaptureUi.brandSoft(uiCtx),
                strokeColor = CaptureUi.brandBorder(uiCtx),
            ) { copyJson(raw) }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { marginEnd = dp(8) }
            },
        )
        val rawChevron = CaptureUi.icon(
            context = this,
            res = R.drawable.ic_chevron_down,
            sizeDp = 16,
            tint = CaptureUi.textSecondary(uiCtx),
        )
        rawToggle.addView(rawChevron)
        body.addView(rawToggle)

        val rawJsonCard = TextView(this).apply {
            text = shown
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(CaptureUi.textSecondary(uiCtx))
            setTextIsSelectable(true)
            setLineSpacing(0f, 1.25f)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = CaptureUi.roundedBg(
                CaptureUi.bgSubtle(uiCtx),
                dp(10),
                dp(1),
                CaptureUi.border(uiCtx),
            )
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8) }
        }
        body.addView(rawJsonCard)

        rawToggle.setOnClickListener {
            rawExpanded = !rawExpanded
            rawJsonCard.visibility = if (rawExpanded) View.VISIBLE else View.GONE
            rawChevron.setImageDrawable(
                CaptureUi.tintedDrawable(
                    this,
                    if (rawExpanded) R.drawable.ic_chevron_up else R.drawable.ic_chevron_down,
                    CaptureUi.textSecondary(uiCtx),
                ),
            )
            if (rawExpanded) CaptureUi.animateFadeSlideIn(rawJsonCard, durationMs = 150L)
        }

        root.addView(scroll)

        // 3. 底部操作区（克制清晰，无 emoji）
        root.addView(View(this).apply {
            setBackgroundColor(CaptureUi.divider(uiCtx))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
        })
        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(10), dp(18), dp(14))
        }

        val primaryRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        if (!event.matched) {
            primaryRow.addView(
                CaptureUi.button(
                    activity = this,
                    text = "AI 写规则",
                    textColor = CaptureUi.onBrand(uiCtx),
                    bgColor = CaptureUi.brand(uiCtx),
                    radiusDp = 11,
                    paddingV = 10,
                    textSizeSp = 13.5f,
                ) { generateRuleForEventWithAi(event, dialog) },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.2f).apply {
                    marginEnd = dp(8)
                },
            )
            primaryRow.addView(
                CaptureUi.button(
                    activity = this,
                    text = "手写规则",
                    textColor = CaptureUi.textPrimary(uiCtx),
                    bgColor = CaptureUi.bgSubtle(uiCtx),
                    strokeColor = CaptureUi.border(uiCtx),
                    radiusDp = 11,
                    paddingV = 10,
                    textSizeSp = 13.5f,
                ) { writeRuleForEvent(event, dialog) },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
        } else {
            primaryRow.addView(
                CaptureUi.button(
                    activity = this,
                    text = "规则测试",
                    textColor = CaptureUi.brand(uiCtx),
                    bgColor = CaptureUi.brandSoft(uiCtx),
                    strokeColor = CaptureUi.brandBorder(uiCtx),
                    radiusDp = 11,
                    paddingV = 10,
                    textSizeSp = 13f,
                ) { testEventRule(event, dialog) },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(8)
                },
            )
            primaryRow.addView(
                CaptureUi.button(
                    activity = this,
                    text = "重新生成待记",
                    textColor = CaptureUi.onBrand(uiCtx),
                    bgColor = CaptureUi.brand(uiCtx),
                    radiusDp = 11,
                    paddingV = 10,
                    textSizeSp = 13.5f,
                ) {
                    dialog?.dismiss()
                    reIngestEvent(event)
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.25f),
            )
        }
        actions.addView(primaryRow)

        val secondaryRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
        }
        if (event.matched) {
            secondaryRow.addView(
                CaptureUi.button(
                    activity = this,
                    text = "编辑匹配规则",
                    textColor = CaptureUi.textPrimary(uiCtx),
                    bgColor = CaptureUi.bgSubtle(uiCtx),
                    strokeColor = CaptureUi.border(uiCtx),
                    radiusDp = 11,
                    paddingV = 9,
                    textSizeSp = 12.5f,
                ) { editMatchedRule(event, dialog) },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.2f).apply {
                    marginEnd = dp(8)
                },
            )
        }
        secondaryRow.addView(
            CaptureUi.button(
                activity = this,
                text = "关闭",
                textColor = CaptureUi.textSecondary(uiCtx),
                bgColor = CaptureUi.bgSubtle(uiCtx),
                strokeColor = CaptureUi.border(uiCtx),
                radiusDp = 11,
                paddingV = 9,
                textSizeSp = 12.5f,
                bold = false,
            ) { dialog?.dismiss() },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        actions.addView(secondaryRow)
        root.addView(actions)

        dialog = CaptureUi.showBottomSheet(this, root, cancelable = true)
    }

    private fun generateRuleForEventWithAi(event: CaptureEvent, dialog: Dialog? = null) {
        dialog?.dismiss()
        val appPkg = AutoAccountingRuleEngine.packageForSource(event.source) ?: event.source
        dataRuleViews.generateRuleWithAi(
            sampleJson = event.rawJson,
            targetApp = appPkg,
            targetType = event.rawType.ifBlank { "DATA" },
        )
    }

    /**
     * 从已命中的历史事件定位规则并直接编辑；系统规则先复制为“我的”，
     * 避免用户为了改一个标题去压缩 JS 里翻数组。
     */
    private fun editMatchedRule(event: CaptureEvent, dialog: Dialog? = null) {
        dialog?.dismiss()
        scope.launch {
            val bundle = withContext(Dispatchers.IO) { RuleBundleStore.load(this@CaptureHistoryActivity) }
            val expectedApp = AutoAccountingRuleEngine.packageForSource(event.source)
            val matched = bundle.rules.firstOrNull { rule ->
                rule.name == event.ruleName &&
                    rule.type.equals(event.rawType.ifBlank { "DATA" }, ignoreCase = true) &&
                    (expectedApp == null || rule.app.equals(expectedApp, ignoreCase = true))
            } ?: bundle.rules.firstOrNull { it.name == event.ruleName }
            if (matched == null) {
                CaptureUi.showConfirmDialog(
                    activity = this@CaptureHistoryActivity,
                    title = "没有找到对应规则",
                    message = "事件命中的规则是「${event.ruleName ?: "未知"}」，但当前规则包里没有同名规则。" +
                        "它可能来自 AI 识别、已被删除，或规则包刚被同步覆盖。\n\n" +
                        "可以直接用这条真实事件让 AI 生成一条新规则。",
                    positiveText = "AI 写规则",
                    negativeText = "取消",
                ) {
                    generateRuleForEventWithAi(event)
                }
                return@launch
            }
            if (matched.isUser) {
                dataRuleViews.editRule(matched, bundle)
            } else {
                dataRuleViews.copyAndEdit(matched, bundle)
            }
        }
    }

    private fun writeRuleForEvent(event: CaptureEvent, dialog: Dialog? = null) {
        dialog?.dismiss()
        val appPkg = AutoAccountingRuleEngine.packageForSource(event.source) ?: event.source
        val type = event.rawType.ifBlank { "DATA" }
        val titleCandidate = extractTitle(event.rawJson)
        val defaultName = titleCandidate ?: event.merchant?.takeIf { it.isNotBlank() }?.let { "${event.source}-$it" }
            ?: "${sourceLabel(event.source)}-自定义规则"

        dataRuleViews.showRuleFormForSample(
            sampleJson = event.rawJson,
            targetApp = appPkg,
            targetType = type,
            targetName = defaultName,
        )
    }

    private fun extractTitle(rawJson: String): String? {
        return runCatching {
            val root = JSONObject(rawJson)
            val mMap = root.optJSONObject("mMap")
            mMap?.optString("title")?.takeIf { it.isNotBlank() }
                ?: root.optString("title").takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    private fun showLoadingDialog(title: String, message: String): Dialog {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(22), dp(22), dp(22), dp(20))
        }
        box.addView(
            ProgressBar(this).apply {
                isIndeterminate = true
                indeterminateTintList = ColorStateList.valueOf(CaptureUi.brand(uiCtx))
                layoutParams = LinearLayout.LayoutParams(dp(34), dp(34)).apply { bottomMargin = dp(12) }
            },
        )
        box.addView(TextView(this).apply {
            text = title
            textSize = 16f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(CaptureUi.textPrimary(uiCtx))
        })
        box.addView(TextView(this).apply {
            text = message
            textSize = 12.5f
            gravity = Gravity.CENTER
            setTextColor(CaptureUi.textSecondary(uiCtx))
            setPadding(0, dp(6), 0, 0)
        })
        return CaptureUi.showSoftDialog(this, box, cancelable = false)
    }

    private fun testEventRule(event: CaptureEvent, dialog: Dialog? = null) {
        dialog?.dismiss()
        val progress = showLoadingDialog("正在测试规则", "正在用最新规则库运行 QuickJS 解析…")

        scope.launch {
            val outcome = withContext(Dispatchers.IO) {
                AutoAccountingRuleEngine.parse(event.source, event.rawType, event.rawJson)
            }
            if (progress.isShowing) progress.dismiss()

            when (outcome) {
                is AutoAccountingRuleEngine.ParseOutcome.Matched -> {
                    val r = outcome.rule

                    if (!event.matched) {
                        withContext(Dispatchers.IO) {
                            val app = CaptureApp.from(this@CaptureHistoryActivity)
                            app.eventRepository.updateMatchResult(
                                id = event.id,
                                matched = true,
                                ruleName = r.ruleName,
                                autoType = r.type,
                                localType = r.localType,
                                localSubType = r.localSubType,
                                amountCents = r.amountCents,
                                merchant = r.merchant,
                                channel = r.channel,
                            )
                        }
                        load()
                    }

                    val content = buildString {
                        append("命中规则：").append(r.ruleName).append("\n\n")
                        append("· 账单类型：").append(r.type)
                        if (r.localType != null) {
                            append("（").append(localTypeLabel(r.localType, r.localSubType)).append("）")
                        }
                        append("\n")
                        append("· 金额：").append(formatAmount(r.amountCents)).append("\n")
                        append("· 商户：").append(r.merchant ?: "—").append("\n")
                        r.shopItem?.let { append("· 商品：").append(it).append("\n") }
                        r.accountNameFrom?.let { append("· 转出：").append(it).append("\n") }
                        r.accountNameTo?.let { append("· 转入：").append(it).append("\n") }
                        r.channel?.let { append("· 渠道：").append(it).append("\n") }
                        append("· 时间戳：").append(r.paidAt)
                    }

                    CaptureUi.showConfirmDialog(
                        activity = this@CaptureHistoryActivity,
                        title = "规则测试成功",
                        message = content,
                        positiveText = "知道了",
                        negativeText = null,
                        neutralText = "重新生成待记",
                        onNeutral = { reIngestEvent(event) },
                    )
                }

                is AutoAccountingRuleEngine.ParseOutcome.NoMatch -> {
                    CaptureUi.showConfirmDialog(
                        activity = this@CaptureHistoryActivity,
                        title = "未命中任何规则",
                        message = "当前规则库中暂无匹配此事件的规则，或规则在解析时返回 null / 异常。\n\n可以让 AI 自动分析生成规则，或手动编写。",
                        positiveText = "AI 写规则",
                        negativeText = "取消",
                        neutralText = "手写规则",
                        onNeutral = { writeRuleForEvent(event) },
                    ) {
                        generateRuleForEventWithAi(event)
                    }
                }
            }
        }
    }

    private fun reIngestEvent(event: CaptureEvent) {
        scope.launch {
            val payload = JSONObject().apply {
                put("captureId", UUID.randomUUID().toString())
                put("source", event.source)
                put("rawType", event.rawType)
                put("rawJson", event.rawJson)
                put("capturedAt", event.receivedAt)
                put("paidAt", event.receivedAt)
            }
            val resultAck = withContext(Dispatchers.IO) {
                CaptureIngestCoordinator.ingest(
                    this@CaptureHistoryActivity,
                    BuildConfig.CAPTURE_INGEST_TOKEN,
                    payload.toString(),
                )
            }
            val ok = runCatching { JSONObject(resultAck).optBoolean("ok") }.getOrDefault(false)
            if (ok) {
                Toast.makeText(this@CaptureHistoryActivity, "已重新提交待记条目，请在待记列表查看", Toast.LENGTH_LONG).show()
                load()
            } else {
                Toast.makeText(this@CaptureHistoryActivity, "入库返回：$resultAck", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun rematchUnmatchedEvents() {
        val progress = showLoadingDialog("正在重跑规则", "正在用最新规则库重新匹配历史未匹配事件…")

        scope.launch {
            val app = CaptureApp.from(this@CaptureHistoryActivity)
            val unmatched = withContext(Dispatchers.IO) {
                app.eventRepository.listUnmatched(500)
            }
            if (unmatched.isEmpty()) {
                if (progress.isShowing) progress.dismiss()
                Toast.makeText(this@CaptureHistoryActivity, "没有未匹配的事件需要重跑", Toast.LENGTH_SHORT).show()
                return@launch
            }

            var newlyMatched = 0
            val matchedEvents = mutableListOf<CaptureEvent>()
            withContext(Dispatchers.IO) {
                AutoAccountingRuleEngine.init(this@CaptureHistoryActivity)
                for (event in unmatched) {
                    val outcome = AutoAccountingRuleEngine.parse(event.source, event.rawType, event.rawJson)
                    if (outcome is AutoAccountingRuleEngine.ParseOutcome.Matched) {
                        val r = outcome.rule
                        app.eventRepository.updateMatchResult(
                            id = event.id,
                            matched = true,
                            ruleName = r.ruleName,
                            autoType = r.type,
                            localType = r.localType,
                            localSubType = r.localSubType,
                            amountCents = r.amountCents,
                            merchant = r.merchant,
                            channel = r.channel,
                        )
                        newlyMatched++
                        matchedEvents.add(event)
                    }
                }
            }
            if (progress.isShowing) progress.dismiss()
            load()

            if (newlyMatched > 0) {
                CaptureUi.showConfirmDialog(
                    activity = this@CaptureHistoryActivity,
                    title = "重跑完成",
                    message = "共扫描 ${unmatched.size} 条历史未匹配记录，成功匹配到 $newlyMatched 条！\n\n卡片已全部更新为「已命中」。是否现在将这 $newlyMatched 条账单推送到待记列表中？",
                    positiveText = "全部推送待记",
                    negativeText = "仅更新历史状态",
                ) {
                    batchReIngest(matchedEvents)
                }
            } else {
                Toast.makeText(this@CaptureHistoryActivity, "扫描了 ${unmatched.size} 条记录，暂无新匹配", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun batchReIngest(events: List<CaptureEvent>) {
        val progress = showLoadingDialog("正在生成待记账单", "正在推送…")

        scope.launch {
            var successCount = 0
            withContext(Dispatchers.IO) {
                for (event in events) {
                    val payload = JSONObject().apply {
                        put("captureId", UUID.randomUUID().toString())
                        put("source", event.source)
                        put("rawType", event.rawType)
                        put("rawJson", event.rawJson)
                        put("capturedAt", event.receivedAt)
                        put("paidAt", event.receivedAt)
                    }
                    val ack = CaptureIngestCoordinator.ingest(
                        this@CaptureHistoryActivity,
                        BuildConfig.CAPTURE_INGEST_TOKEN,
                        payload.toString(),
                    )
                    if (runCatching { JSONObject(ack).optBoolean("ok") }.getOrDefault(false)) {
                        successCount++
                    }
                }
            }
            progress.dismiss()
            Toast.makeText(
                this@CaptureHistoryActivity,
                "已将 $successCount 条账单推送到待记列表",
                Toast.LENGTH_LONG,
            ).show()
        }
    }

    private fun copyJson(raw: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("capture_event", raw))
        Toast.makeText(this, "已复制原始 JSON", Toast.LENGTH_SHORT).show()
    }

    private fun importHistory() {
        importButton.isEnabled = false
        importButton.text = "导入中…"
        scope.launch {
            val result = AutoAccountingHistoryImporter.import(this@CaptureHistoryActivity)
            importButton.isEnabled = true
            importButton.text = "导入"
            val msg = if (result.error != null) {
                "导入失败：${result.error}"
            } else {
                "读取 ${result.fetched} 条，新增 ${result.inserted} 条"
            }
            Toast.makeText(this@CaptureHistoryActivity, msg, Toast.LENGTH_LONG).show()
            load()
        }
    }

    private fun isToday(timestamp: Long): Boolean =
        dayKeyFormat.format(Date(timestamp)) == dayKeyFormat.format(Date())

    internal fun sourceLabel(source: String): String = CaptureUi.friendlySourceLabel(source)

    internal fun reloadHistory() = load()

    internal fun dpPx(value: Int): Int = dp(value)

    internal fun formatTime(timestamp: Long): String = timeFormat.format(Date(timestamp))

    internal fun dayKey(timestamp: Long): String = dayKeyFormat.format(Date(timestamp))

    internal fun dayLabel(timestamp: Long): String = dayLabelFormat.format(Date(timestamp))

    internal fun addDayHeader(label: String, count: Int): View = dayHeader(label, count)

    internal fun buildEmptyStateCard(
        title: String,
        desc: String,
        actionText: String?,
        action: (() -> Unit)?,
    ): View = buildEmptyCard(title, desc, actionText, action)

    internal fun generateRuleWithAiForEvent(event: CaptureEvent) {
        generateRuleForEventWithAi(event, null)
    }

    internal fun writeRuleManuallyForEvent(event: CaptureEvent) {
        writeRuleForEvent(event, null)
    }

    internal fun copyRawText(raw: String) = copyJson(raw)

    private fun typeLabel(event: CaptureEvent): String = localTypeLabel(event.localType, event.localSubType)

    private fun localTypeLabel(localType: Int?, localSubType: Int?): String = when {
        localType == null -> "待分类"
        localType == 0 -> "支出"
        localType == 1 && localSubType == 2 -> "退款"
        localType == 1 -> "收入"
        localType == 2 && localSubType == 1 -> "还款"
        localType == 2 -> "转账"
        else -> "未知"
    }

    /** 分转元统一出口：经 [AmountFormatHelper.formatCents]，与旧 `"¥%.2f"` 同口径。 */
    private fun formatAmount(cents: Long): String =
        com.taostudio.tapaccounting.AmountFormatHelper.formatCents(cents)

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density + 0.5f).toInt()

    private companion object {
        const val FILTER_ALL = 0
        const val FILTER_MATCHED = 1
        const val FILTER_UNMATCHED = 2
        const val FILTER_FILTERED = 3
        const val DAY_MILLIS = 24L * 60L * 60L * 1000L
        const val MAX_RAW_CHARS = 6000
    }
}
