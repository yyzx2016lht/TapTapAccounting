package com.taostudio.tapaccounting.capture.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.taostudio.tapaccounting.ImagePickerActivity
import com.taostudio.tapaccounting.ui.common.BillUndoController
import com.taostudio.tapaccounting.capture.CaptureApp
import com.taostudio.tapaccounting.capture.CaptureInboxEvents
import com.taostudio.tapaccounting.capture.bridge.CaptureBridgeClient
import com.taostudio.tapaccounting.capture.bridge.CaptureNoteClassifier
import com.taostudio.tapaccounting.capture.bridge.CaptureReconciler
import com.taostudio.tapaccounting.capture.bridge.RuleLearningManager
import com.taostudio.tapaccounting.capture.contract.AccountingContext
import com.taostudio.tapaccounting.capture.contract.CaptureContract
import com.taostudio.tapaccounting.capture.contract.CapturePayload
import com.taostudio.tapaccounting.capture.contract.CaptureSource
import com.taostudio.tapaccounting.capture.contract.CaptureSources
import com.taostudio.tapaccounting.capture.contract.CaptureStatus
import com.taostudio.tapaccounting.capture.contract.ImportBill
import com.taostudio.tapaccounting.capture.contract.ImportItemStatus
import com.taostudio.tapaccounting.capture.contract.LocalBillType
import com.taostudio.tapaccounting.capture.data.AssetMappingRule
import com.taostudio.tapaccounting.capture.data.CaptureMerchant
import com.taostudio.tapaccounting.capture.data.CapturePrefs
import com.taostudio.tapaccounting.capture.data.CaptureRepository
import com.taostudio.tapaccounting.capture.data.CaptureTypeRules
import com.taostudio.tapaccounting.capture.data.CategorySource
import com.taostudio.tapaccounting.capture.data.PaymentCapture
import com.taostudio.tapaccounting.capture.data.RuleBundleCodec
import com.taostudio.tapaccounting.data.local.AppDatabase
import com.taostudio.tapaccounting.data.local.entity.AccountingRule
import com.taostudio.tapaccounting.data.local.entity.Bill
import com.taostudio.tapaccounting.Prefs
import com.taostudio.tapaccounting.R
import com.taostudio.tapaccounting.Utils
import com.taostudio.tapaccounting.ui.dialog.OverlayDialogs
import com.taostudio.tapaccounting.capture.data.RuleBundleStore
import com.taostudio.tapaccounting.capture.notify.CaptureBubbleManager
import com.taostudio.tapaccounting.capture.notify.CaptureNotifier
import com.taostudio.tapaccounting.capture.parse.AutoAccountingRuleEngine
import com.taostudio.tapaccounting.capture.parse.CaptureRuleMatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * 敲敲待记插件工作台：
 * - Tab 0：待记收件箱（备注实时保存并秒级重分类、点选真实资产/分类并顺手记忆规则、自动统一归类、一键批量入账）
 * - Tab 1：资产映射（读取敲敲记账真实资产，预置自动记账映射规则）
 * - Tab 2：分类规则（读取敲敲记账真实分类树，预置自动记账关键字/正则规则）
 * - Tab 3：设置与调试（付款提醒方式切换、纯净支出过滤、模拟与自检工具）
 */
class PendingListActivity : Activity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    /** 颜色 token 统一从这个入口取，跟随系统深浅色。 */
    private val uiCtx: Context get() = this
    private val bridge by lazy { CaptureBridgeClient(this) }
    private val ruleViews by lazy {
        RuleMappingViews(this, scope) { load() }.apply {
            onSyncDataRules = { dataRuleViews.syncFromLocal() }
            onAssetRulesMutated = { updatedRules ->
                latestSnapshot = latestSnapshot?.copy(assetRules = updatedRules)
                pendingTabNeedsReload = true
            }
            onCategoryRulesMutated = { updatedRules ->
                latestSnapshot = latestSnapshot?.copy(accountingRules = updatedRules)
                pendingTabNeedsReload = true
            }
        }
    }
    private val dataRuleViews by lazy {
        DataRuleViews(
            activity = this,
            scope = scope,
            onDataChanged = { load() },
            onExport = { exportRuleBundle() },
            onImport = { importRuleBundle() },
        ).apply {
            onRuleBundleMutated = { updatedBundle ->
                latestSnapshot = latestSnapshot?.copy(ruleBundle = updatedBundle)
                pendingTabNeedsReload = true
            }
        }
    }
    private val rowTimeFormat = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
    private val prefillTimeFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())

    private var currentTab = 0
    /** 规则页内分段：0 数据规则 / 1 分类规则 / 2 资产映射。 */
    private var rulesSection = 0
    private var latestSnapshot: Snapshot? = null
    private var pendingTabNeedsReload = false
    private var isAiBusy = false
    private var ignoredExpanded = false
    /** null=全部；否则是 CaptureStatus.RECORDED / IGNORED / DUPLICATE。 */
    private var historyFilter: String? = null
    private var pendingExportJson: String? = null
    private val noteSaveJobs = mutableMapOf<String, Job>()
    private val splitDrafts = mutableMapOf<String, MutableList<CaptureBridgeClient.SplitItem>>()
    private var skipNextResumeLoad = false
    private var loadJob: Job? = null
    private var inboxEventsJob: Job? = null
    private var imeWasVisible = false
    private var savedInboxScrollY: Int = 0
    private var savedRulesScrollY: Int = 0
    private var savedSettingsScrollY: Int = 0
    private val pendingCardViews = mutableMapOf<String, View>()
    private val pendingCategoryChips = mutableMapOf<String, TextView>()
    private val pendingCategorySources = mutableMapOf<String, String?>()
    private val pendingAssetChips = mutableMapOf<String, TextView>()
    private val pendingBookChips = mutableMapOf<String, TextView>()
    private var inboxContainer: LinearLayout? = null
    private var summaryHeroCardView: View? = null
    private var summaryStatsTitleView: TextView? = null
    private var summaryStatsSubView: TextView? = null
    private var summaryAmountView: TextView? = null
    private var summaryAmountLabelView: TextView? = null
    private var summaryImportButton: TextView? = null
    private var emptyStateCardView: View? = null
    private var ignoredCardView: ViewGroup? = null
    private var ignoredTitleView: TextView? = null
    private val ignoredItemRowViews = mutableMapOf<String, View>()
    private val statusUpdateInFlightIds = mutableSetOf<String>()

    private lateinit var bridgeDot: View
    private lateinit var bridgeBadge: TextView
    private lateinit var tabViews: List<TextView>
    private lateinit var bodyFrame: FrameLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildRoot())
        CaptureUi.applySystemBars(this)
        requestNotificationPermissionIfNeeded()
        installImeHideWatcher()
    }

    override fun onResume() {
        super.onResume()
        if (skipNextResumeLoad) {
            skipNextResumeLoad = false
        } else {
            load()
        }
        BillUndoController.consumePending(findViewById(android.R.id.content)) {
            load()
        }
    }

    override fun onStart() {
        super.onStart()
        // 悬浮窗是浮层，不会让本页走 onResume；入账后靠这个信号即时刷新列表。
        if (inboxEventsJob == null) {
            inboxEventsJob = scope.launch {
                CaptureInboxEvents.inboxChanges
                    .conflate()
                    .collectLatest {
                        delay(120)
                        load()
                    }
            }
        }
    }

    override fun onStop() {
        inboxEventsJob?.cancel()
        inboxEventsJob = null
        super.onStop()
    }

    override fun onPause() {
        // P0-7：拆分草稿在 onPause 落盘，进程被杀下次仍可按 captureId 恢复。
        persistAllSplitDrafts()
        super.onPause()
    }

    override fun onDestroy() {
        noteSaveJobs.values.forEach { it.cancel() }
        scope.cancel()
        super.onDestroy()
    }

    /** 按返回键收起输入法时，输入框通常不会失焦；这里主动清焦点，触发 AI 归类。 */
    private fun installImeHideWatcher() {
        val root = findViewById<View>(android.R.id.content) ?: return
        root.viewTreeObserver.addOnGlobalLayoutListener {
            val rect = Rect()
            root.getWindowVisibleDisplayFrame(rect)
            val screenHeight = root.rootView.height
            val visible = screenHeight > 0 && screenHeight - rect.bottom > dp(120)
            if (imeWasVisible && !visible) {
                (currentFocus as? EditText)?.clearFocus()
            }
            imeWasVisible = visible
        }
    }

    private fun buildRoot(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(CaptureUi.bgPage(uiCtx))
        }

        // 顶部白底导航头（带底部分割线）
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(CaptureUi.bgSurface(uiCtx))
            setPadding(dp(16), dp(14), dp(16), dp(12))
            elevation = dp(1).toFloat()
        }

        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        titleRow.addView(
            CaptureUi.iconButton(
                context = this,
                res = R.drawable.ic_chevron_left,
                tint = CaptureUi.textPrimary(uiCtx),
                sizeDp = 40,
                iconDp = 22,
                contentDescription = "返回",
            ) { finish() }.apply {
                layoutParams = LinearLayout.LayoutParams(dp(40), dp(40)).apply { marginEnd = dp(4) }
            },
        )

        val titleBlock = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleBlock.addView(TextView(this).apply {
            text = "待记收件箱"
            textSize = 20f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(CaptureUi.textPrimary(uiCtx))
        })
        titleBlock.addView(TextView(this).apply {
            text = "付款后自动留底，补一句就能入账"
            textSize = 11.5f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(CaptureUi.textMuted(uiCtx))
            setPadding(0, dp(1), 0, 0)
        })
        titleRow.addView(titleBlock)

        val statusPill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(5), dp(10), dp(5))
            background = CaptureUi.rippleBg(CaptureUi.bgSubtle(uiCtx), dp(999), dp(1), CaptureUi.border(uiCtx))
            setOnClickListener { load() }
        }
        bridgeDot = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(7), dp(7)).apply { marginEnd = dp(6) }
            background = CaptureUi.roundedBg(CaptureUi.textMuted(uiCtx), dp(99))
        }
        bridgeBadge = TextView(this).apply {
            text = "正在连接…"
            textSize = 11.5f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(CaptureUi.textSecondary(uiCtx))
        }
        statusPill.addView(bridgeDot)
        statusPill.addView(bridgeBadge)
        titleRow.addView(statusPill)
        topBar.addView(titleRow)

        // 分段胶囊导航栏（Segmented Control）
        val segmentTrack = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(4), dp(4), dp(4), dp(4))
            background = CaptureUi.roundedBg(CaptureUi.bgSegment(uiCtx), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(12) }
        }
        val tabLabels = listOf("待记", "规则", "设置", "历史")
        tabViews = tabLabels.mapIndexed { index, label ->
            TextView(this).apply {
                text = label
                textSize = 13f
                gravity = Gravity.CENTER
                setPadding(dp(6), dp(8), dp(6), dp(8))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener {
                    if (currentTab != index) {
                        savedInboxScrollY = 0
                        savedRulesScrollY = 0
                        savedSettingsScrollY = 0
                        currentTab = index
                        updateTabSelection()
                        if (index == 0 && pendingTabNeedsReload) {
                            pendingTabNeedsReload = false
                            load()
                        } else {
                            latestSnapshot?.let { renderCurrentTab(it) }
                        }
                    }
                }
            }.also { segmentTrack.addView(it) }
        }
        topBar.addView(segmentTrack)
        root.addView(topBar)

        root.addView(View(this).apply {
            setBackgroundColor(CaptureUi.border(uiCtx))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
        })

        bodyFrame = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        root.addView(bodyFrame)

        updateTabSelection()
        return root
    }

    private fun updateTabSelection() {
        tabViews.forEachIndexed { index, tv ->
            val selected = index == currentTab
            tv.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
            tv.setTextColor(if (selected) CaptureUi.textPrimary(uiCtx) else CaptureUi.textSecondary(uiCtx))
            tv.background = if (selected) {
                CaptureUi.roundedBg(CaptureUi.bgSurface(uiCtx), dp(9), dp(1), CaptureUi.border(uiCtx))
            } else {
                null
            }
            tv.elevation = if (selected) dp(1).toFloat() else 0f
        }
    }

    private fun findInnerScrollView(v: View?): ScrollView? {
        if (v == null) return null
        if (v is ScrollView) return v
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                val found = findInnerScrollView(v.getChildAt(i))
                if (found != null) return found
            }
        }
        return null
    }

    private fun load() {
        val curScroll = (bodyFrame.getChildAt(0) as? ScrollView)?.scrollY ?: 0
        if (curScroll > 0) {
            when (currentTab) {
                0 -> savedInboxScrollY = curScroll
                2 -> savedSettingsScrollY = curScroll
            }
        }
        val innerRulesScroll = findInnerScrollView(bodyFrame)?.scrollY ?: 0
        if (innerRulesScroll > 0 && currentTab == 1) savedRulesScrollY = innerRulesScroll
        loadJob?.cancel()
        loadJob = scope.launch {
            noteSaveJobs.values.toList().forEach { it.join() }
            try {
                val app = CaptureApp.from(this@PendingListActivity)
                val repository = app.repository
                val db = app.database
                val snapshot = withContext(Dispatchers.IO) {
                    CaptureRuleMatcher.ensureSeeded(this@PendingListActivity)
                    val pending = repository.listPending(
                        500,
                        onlyExpense = CapturePrefs.isOnlyExpense(this@PendingListActivity),
                    )
                    val changed = CaptureReconciler.reconcile(repository, bridge, pending)
                    val pendingItems = if (changed > 0) {
                        repository.listPending(
                            500,
                            onlyExpense = CapturePrefs.isOnlyExpense(this@PendingListActivity),
                        )
                    } else {
                        pending
                    }
                    val ping = bridge.pingDetail()
                    val accountingCtx = if (ping.ok) bridge.getAccountingContext() else null
                    val archivedAssets = db.assetDao().getAllAssetsList()
                        .asSequence()
                        .filter { it.isArchived }
                        .map { it.name }
                        .toList()
                    Snapshot(
                        pendingItems = pendingItems,
                        ignoredItems = repository.listIgnored(50),
                        historyItems = repository.listHistory(200),
                        historyCount = repository.countHistory(),
                        eventCount = app.eventRepository.count(),
                        assetRules = db.assetMappingDao().listAll(),
                        accountingRules = db.accountingRuleDao().listAll(),
                        ruleBundle = RuleBundleStore.load(this@PendingListActivity),
                        accountingContext = accountingCtx,
                        archivedAssets = archivedAssets,
                        bridgeAvailable = ping.ok,
                        aiEnabled = ping.aiEnabled,
                    )
                }
                latestSnapshot = snapshot
                updateBridgeStatus(snapshot.bridgeAvailable, snapshot.accountingContext)
                tabViews[0].text = if (snapshot.pendingItems.isNotEmpty()) {
                    "待记 ${snapshot.pendingItems.size}"
                } else {
                    "待记"
                }
                tabViews.getOrNull(3)?.text = if (snapshot.historyCount > 0) {
                    "历史 ${snapshot.historyCount}"
                } else {
                    "历史"
                }
                renderCurrentTab(snapshot)
                CaptureNotifier.refreshAll(this@PendingListActivity)
            } catch (t: Throwable) {
                if (t is CancellationException) return@launch
                updateBridgeStatus(false, null)
                toast("读取失败：${t.message ?: t.javaClass.simpleName}")
            }
        }
    }

    private fun updateBridgeStatus(available: Boolean, ctx: AccountingContext?) {
        val assetCount = ctx?.assets?.size ?: 0
        val catCount = ctx?.categories?.size ?: 0
        bridgeDot.background = CaptureUi.roundedBg(
            if (available) CaptureUi.success(uiCtx) else CaptureUi.danger(uiCtx),
            dp(99),
        )
        bridgeBadge.text = if (available) {
            "已连敲敲记账 · ${assetCount}资产/${catCount}分类"
        } else {
            "未连接，点此重试"
        }
        bridgeBadge.setTextColor(if (available) CaptureUi.textSecondary(uiCtx) else CaptureUi.danger(uiCtx))
    }

    private fun renderCurrentTab(snapshot: Snapshot) {
        val currentScroll = (bodyFrame.getChildAt(0) as? ScrollView)?.scrollY ?: 0
        val targetScroll = when (currentTab) {
            0 -> if (currentScroll > 0) currentScroll else savedInboxScrollY
            2 -> if (currentScroll > 0) currentScroll else savedSettingsScrollY
            else -> 0
        }
        val innerRulesScroll = findInnerScrollView(bodyFrame)?.scrollY ?: 0
        val targetRulesScroll = if (innerRulesScroll > 0) innerRulesScroll else savedRulesScrollY
        bodyFrame.removeAllViews()
        val view = when (currentTab) {
            0 -> buildInboxTab(snapshot)
            1 -> buildRulesTab(snapshot)
            2 -> ruleViews.buildSettingsTab(
                onSimulateExpense = { simulateCapture() },
                onSimulateWcdb = { simulateIncome() },
                onTestRuleSamples = { parseSamples() },
                onCustomSimulateExpense = { billType -> showCustomSimulateDialog(billType) },
            )
            else -> buildHistoryTab(snapshot)
        }
        bodyFrame.addView(view)
        if (targetScroll > 0 && (currentTab == 0 || currentTab == 2)) {
            (view as? ScrollView)?.post {
                (view as? ScrollView)?.scrollTo(0, targetScroll)
            }
        } else if (targetRulesScroll > 0 && currentTab == 1) {
            view.post {
                findInnerScrollView(view)?.scrollTo(0, targetRulesScroll)
            }
        }
    }

    /** 规则页：顶部固定「数据规则 / 分类规则 / 资产映射」分段，复用现有分类/资产页面。 */
    private fun buildRulesTab(snapshot: Snapshot): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(CaptureUi.bgPage(uiCtx))
        }
        val track = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(4), dp(4), dp(4), dp(4))
            background = CaptureUi.roundedBg(CaptureUi.bgSegment(uiCtx), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                leftMargin = dp(14)
                rightMargin = dp(14)
                topMargin = dp(10)
            }
        }
        val content = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
        }
        val sectionTabs = ArrayList<TextView>()

        fun updateSectionSelection() {
            sectionTabs.forEachIndexed { index, tv ->
                val selected = index == rulesSection
                tv.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
                tv.setTextColor(if (selected) CaptureUi.textPrimary(uiCtx) else CaptureUi.textSecondary(uiCtx))
                tv.background = if (selected) {
                    CaptureUi.roundedBg(CaptureUi.bgSurface(uiCtx), dp(9), dp(1), CaptureUi.border(uiCtx))
                } else {
                    null
                }
                tv.elevation = if (selected) dp(1).toFloat() else 0f
            }
        }

        fun renderSection() {
            content.removeAllViews()
            content.addView(
                when (rulesSection) {
                    1 -> ruleViews.buildCategoryRuleTab(snapshot.accountingRules, snapshot.accountingContext)
                    2 -> ruleViews.buildAssetMappingTab(
                        snapshot.assetRules,
                        snapshot.accountingContext,
                        snapshot.archivedAssets,
                    )
                    else -> dataRuleViews.buildDataRuleTab(snapshot.ruleBundle)
                },
            )
        }

        listOf("数据规则", "分类规则", "资产映射").forEachIndexed { index, label ->
            val tv = TextView(this).apply {
                text = label
                textSize = 12.5f
                gravity = Gravity.CENTER
                setPadding(dp(6), dp(8), dp(6), dp(8))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener {
                    if (rulesSection != index) {
                        rulesSection = index
                        updateSectionSelection()
                        renderSection()
                    }
                }
            }
            sectionTabs.add(tv)
            track.addView(tv)
        }
        root.addView(track)
        root.addView(content)
        updateSectionSelection()
        renderSection()
        return root
    }

    // ════════════════════════════════════════════════════════
    //  Tab 0: 待记收件箱
    // ════════════════════════════════════════════════════════

    private fun buildHistoryTab(snapshot: Snapshot): View {
        val scroll = ScrollView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            isFillViewport = true
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(28))
        }

        val recorded = snapshot.historyItems.count { it.status == CaptureStatus.RECORDED }
        val ignored = snapshot.historyItems.count { it.status == CaptureStatus.IGNORED }
        val duplicate = snapshot.historyItems.count { it.status == CaptureStatus.DUPLICATE }

        val header = CaptureUi.card(this)
        header.addView(TextView(this).apply {
            text = "历史记录"
            textSize = 17f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(CaptureUi.textPrimary(uiCtx))
        })
        header.addView(TextView(this).apply {
            text = "已入账 $recorded · 已跳过 $ignored · 重复 $duplicate" +
                if (snapshot.historyCount > snapshot.historyItems.size) "（最近 200 条）" else ""
            textSize = 12.5f
            setTextColor(CaptureUi.textSecondary(uiCtx))
            setPadding(0, dp(6), 0, 0)
        })
        header.addView(TextView(this).apply {
            text = "原始数据 ${snapshot.eventCount} 条。待记和失败不会自动进历史；" +
                "历史默认保留最近一年，可在这里手动清理。"
            textSize = 11.5f
            setTextColor(CaptureUi.textMuted(uiCtx))
            setPadding(0, dp(6), 0, 0)
            setLineSpacing(dp(2).toFloat(), 1f)
        })

        val bulkRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, 0)
        }
        bulkRow.addView(
            historyAction("清理 1 年前", CaptureUi.warning(uiCtx), CaptureUi.warningSoft(uiCtx)) {
                confirmClearHistoryOlderThan()
            },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = dp(8) },
        )
        bulkRow.addView(
            historyAction("清空历史", CaptureUi.danger(uiCtx), CaptureUi.dangerSoft(uiCtx)) {
                confirmClearHistory()
            },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = dp(8) },
        )
        bulkRow.addView(
            historyAction("原始数据", CaptureUi.brand(uiCtx), CaptureUi.brandSoft(uiCtx)) {
                startActivity(Intent(this@PendingListActivity, CaptureHistoryActivity::class.java))
            },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = dp(8) },
        )
        bulkRow.addView(
            historyAction("清理旧数据", CaptureUi.textSecondary(uiCtx), CaptureUi.bgSubtle(uiCtx)) {
                confirmTrimEvents()
            },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        header.addView(bulkRow)
        root.addView(header)

        val filterRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(12), 0, dp(4))
        }
        listOf(
            null to "全部",
            CaptureStatus.RECORDED to "已入账",
            CaptureStatus.IGNORED to "已跳过",
            CaptureStatus.DUPLICATE to "重复",
        ).forEach { (status, label) ->
            val selected = historyFilter == status
            filterRow.addView(
                historyAction(
                    text = label,
                    textColor = if (selected) CaptureUi.onBrand(uiCtx) else CaptureUi.textSecondary(uiCtx),
                    bgColor = if (selected) CaptureUi.brand(uiCtx) else CaptureUi.bgSegment(uiCtx),
                ) {
                    historyFilter = status
                    latestSnapshot?.let { renderCurrentTab(it) }
                },
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { marginEnd = dp(8) },
            )
        }
        root.addView(filterRow)

        val items = snapshot.historyItems.filter { item ->
            historyFilter == null || item.status == historyFilter
        }
        if (items.isEmpty()) {
            val empty = CaptureUi.card(this)
            empty.addView(TextView(this).apply {
                text = if (snapshot.historyCount == 0) {
                    "还没有历史记录。\n入账、跳过或去重后的待记会出现在这里。"
                } else {
                    "当前筛选没有记录。"
                }
                textSize = 13f
                setTextColor(CaptureUi.textMuted(uiCtx))
                gravity = Gravity.CENTER
                setPadding(0, dp(18), 0, dp(18))
            })
            root.addView(empty)
        } else {
            items.forEach { item ->
                root.addView(buildHistoryCard(item))
            }
        }

        scroll.addView(root)
        return scroll
    }

    private fun buildHistoryCard(item: PaymentCapture): View {
        val card = CaptureUi.card(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(10) }
            isClickable = true
            isFocusable = true
            background = CaptureUi.rippleBg(
                fillColor = CaptureUi.bgSurface(uiCtx),
                radiusPx = dp(16),
                strokeWidthPx = dp(1),
                strokeColor = CaptureUi.border(uiCtx),
            )
            setOnClickListener { openHistoryItem(item) }
        }

        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val isAlipay = item.source == CaptureSource.ALIPAY
        top.addView(TextView(this).apply {
            text = sourceLabel(item.source)
            textSize = 10.5f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(if (isAlipay) CaptureUi.alipay(uiCtx) else CaptureUi.wechat(uiCtx))
            setPadding(dp(6), dp(2), dp(6), dp(2))
            background = CaptureUi.roundedBg(
                if (isAlipay) CaptureUi.alipaySoft(uiCtx) else CaptureUi.wechatSoft(uiCtx),
                dp(6),
            )
        })
        top.addView(TextView(this).apply {
            text = CaptureMerchant.preferred(item)?.takeIf { it.isNotBlank() } ?: "未知商户"
            textSize = 13f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(CaptureUi.textPrimary(uiCtx))
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(8), 0, dp(6), 0)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        top.addView(TextView(this).apply {
            text = formatAmount(item.amountCents)
            textSize = 15f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(
                if (item.billType == LocalBillType.TYPE_INCOME) CaptureUi.success(uiCtx) else CaptureUi.textPrimary(uiCtx)
            )
        })
        card.addView(top)

        val detail = listOfNotNull(
            rowTimeFormat.format(Date(item.paidAt)),
            historyStatusLabel(item.status),
            item.categoryName?.takeIf { it.isNotBlank() }?.let { "分类 $it" },
            item.note?.takeIf { it.isNotBlank() }?.let { "备注 $it" },
            when (item.status) {
                CaptureStatus.RECORDED -> "点击查看账单"
                CaptureStatus.IGNORED, CaptureStatus.DUPLICATE -> "点击操作"
                else -> null
            },
        ).joinToString(" · ")
        card.addView(TextView(this).apply {
            text = detail
            textSize = 11.5f
            setTextColor(CaptureUi.textMuted(uiCtx))
            setPadding(0, dp(5), 0, 0)
        })

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
        }
        if (item.status == CaptureStatus.IGNORED || item.status == CaptureStatus.DUPLICATE) {
            actions.addView(
                historyAction("恢复待记", CaptureUi.brand(uiCtx), CaptureUi.brandSoft(uiCtx)) {
                    mutate { repo -> repo.updateStatus(item.id, CaptureStatus.PENDING) }
                },
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { marginEnd = dp(8) },
            )
        }
        actions.addView(
            historyAction("删除", CaptureUi.danger(uiCtx), CaptureUi.dangerSoft(uiCtx)) {
                confirmDeleteHistory(item)
            },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        card.addView(actions)
        return card
    }

    private fun historyAction(
        text: String,
        textColor: Int,
        bgColor: Int,
        onClick: () -> Unit,
    ): TextView = TextView(this).apply {
        this.text = text
        textSize = 12f
        setTypeface(typeface, Typeface.BOLD)
        gravity = Gravity.CENTER
        setTextColor(textColor)
        setPadding(dp(10), dp(7), dp(10), dp(7))
        background = CaptureUi.rippleBg(bgColor, dp(9))
        setOnClickListener { onClick() }
    }

    /**
     * 历史卡片点击的主操作：
     * - 已记：直接打开关联账单详情（没有关联账单时才降级到操作菜单）；
     * - 已不计/重复：弹出恢复/删除/原始报文操作。
     */
    private fun openHistoryItem(item: PaymentCapture) {
        if (item.status != CaptureStatus.RECORDED) {
            showHistoryActions(item)
            return
        }
        scope.launch {
            val app = CaptureApp.from(this@PendingListActivity)
            val billId = withContext(Dispatchers.IO) {
                val link = app.database.externalImportDao().getByCaptureId(item.id) ?: return@withContext null
                if (app.database.billDao().getBillById(link.billId) != null) link.billId else null
            }
            if (billId != null) {
                com.taostudio.tapaccounting.ui.activity.BillDetailActivity.start(
                    this@PendingListActivity,
                    billId,
                )
            } else {
                showHistoryActions(item)
            }
        }
    }

    private fun showHistoryActions(item: PaymentCapture) {
        val actions = mutableListOf<String>()
        if (item.status == CaptureStatus.IGNORED || item.status == CaptureStatus.DUPLICATE) {
            actions.add("恢复为待记")
        }
        if (!item.rawJson.isNullOrBlank()) {
            actions.add("查看原始数据")
        }
        actions.add("删除这条历史")

        AlertDialog.Builder(this)
            .setTitle("${item.merchant?.takeIf { it.isNotBlank() } ?: "历史记录"} · ${formatAmount(item.amountCents)}")
            .setItems(actions.toTypedArray()) { _, which ->
                when (actions[which]) {
                    "恢复为待记" -> mutate { repo ->
                        repo.updateStatus(item.id, CaptureStatus.PENDING)
                    }

                    "查看原始数据" -> showRawPayload(item)

                    "删除这条历史" -> confirmDeleteHistory(item)
                }
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun showRawPayload(item: PaymentCapture) {
        val text = TextView(this).apply {
            this.text = item.rawJson.orEmpty()
            textSize = 11f
            setTextColor(CaptureUi.textSecondary(uiCtx))
            setTextIsSelectable(true)
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        val scroll = ScrollView(this).apply { addView(text) }
        AlertDialog.Builder(this)
            .setTitle("原始数据")
            .setView(scroll)
            .setPositiveButton("关闭", null)
            .show()
    }

    private fun historyStatusLabel(status: String): String = when (status) {
        CaptureStatus.RECORDED -> "已入账"
        CaptureStatus.IGNORED -> "已跳过"
        CaptureStatus.DUPLICATE -> "重复"
        else -> status
    }

    private fun confirmDeleteHistory(item: PaymentCapture) {
        AlertDialog.Builder(this)
            .setTitle("删除历史记录")
            .setMessage("只删除这条待记历史，不影响已经写入的账单。")
            .setNegativeButton("取消", null)
            .setPositiveButton("删除") { _, _ ->
                mutate { repo -> repo.deleteById(item.id) }
            }
            .show()
    }

    private fun confirmClearHistoryOlderThan() {
        val cutoff = System.currentTimeMillis() - 365L * 24 * 60 * 60 * 1000
        AlertDialog.Builder(this)
            .setTitle("清理历史")
            .setMessage("删除 1 年前已入账、已跳过和重复的待记历史；账单本身不受影响。")
            .setNegativeButton("取消", null)
            .setPositiveButton("清理") { _, _ ->
                scope.launch {
                    val count = withContext(Dispatchers.IO) {
                        CaptureApp.from(this@PendingListActivity).repository
                            .deleteHistoryOlderThan(cutoff)
                    }
                    toast("已清理 $count 条历史")
                    load()
                }
            }
            .show()
    }

    private fun confirmClearHistory() {
        AlertDialog.Builder(this)
            .setTitle("清空历史")
            .setMessage("删除全部已入账、已跳过和重复的待记历史；账单本身不受影响。")
            .setNegativeButton("取消", null)
            .setPositiveButton("清空") { _, _ ->
                scope.launch {
                    val count = withContext(Dispatchers.IO) {
                        CaptureApp.from(this@PendingListActivity).repository.clearHistory()
                    }
                    toast("已清空 $count 条历史")
                    load()
                }
            }
            .show()
    }

    private fun confirmTrimEvents() {
        AlertDialog.Builder(this)
            .setTitle("清理旧数据")
            .setMessage("原始数据仅用于排查问题，只保留最近 2000 条，删除更早的记录。")
            .setNegativeButton("取消", null)
            .setPositiveButton("清理") { _, _ ->
                scope.launch {
                    val count = withContext(Dispatchers.IO) {
                        CaptureApp.from(this@PendingListActivity).eventRepository.trimToLatest(2000)
                    }
                    toast("已清理 $count 条旧数据")
                    load()
                }
            }
            .show()
    }

    private fun buildInboxTab(snapshot: Snapshot): View {
        pendingCardViews.clear()
        pendingCategoryChips.clear()
        pendingCategorySources.clear()
        pendingAssetChips.clear()
        pendingBookChips.clear()
        ignoredItemRowViews.clear()
        val scroll = ScrollView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(32))
        }
        inboxContainer = container
        scroll.addView(container)

        val items = snapshot.pendingItems
        if (items.isEmpty()) {
            val empty = buildEmptyStateCard()
            emptyStateCardView = empty
            summaryHeroCardView = null
            container.addView(empty)
        } else {
            emptyStateCardView = null
            val hero = buildSummaryHeroCard(items)
            summaryHeroCardView = hero
            container.addView(hero)
            items.forEach { item ->
                val card = buildCaptureCard(item, snapshot.accountingContext)
                pendingCardViews[item.id] = card
                container.addView(card)
            }
        }
        if (snapshot.ignoredItems.isNotEmpty()) {
            val ignored = buildIgnoredSection(snapshot.ignoredItems)
            ignoredCardView = ignored as? ViewGroup
            container.addView(ignored)
        } else {
            ignoredCardView = null
            ignoredTitleView = null
        }
        return scroll
    }

    private fun stylePendingCategoryChip(tv: TextView, cat: String?, source: String?) {
        val ok = !cat.isNullOrBlank()
        val prefix = when (source) {
            CategorySource.AI -> "AI · "
            CategorySource.RULE -> "规则 · "
            CategorySource.MANUAL -> "手动 · "
            else -> ""
        }
        tv.text = if (ok) "分类 · $prefix$cat" else "待选分类"
        tv.setTextColor(if (ok) CaptureUi.success(uiCtx) else CaptureUi.brand(uiCtx))
        tv.background = CaptureUi.rippleBg(
            fillColor = if (ok) CaptureUi.successSoft(uiCtx) else CaptureUi.brandSoft(uiCtx),
            radiusPx = dp(8),
            strokeWidthPx = dp(1),
            strokeColor = if (ok) CaptureUi.successBorder(uiCtx) else CaptureUi.brandBorder(uiCtx),
        )
        CaptureUi.applyTrailingIcon(
            tv,
            this,
            R.drawable.ic_chevron_down,
            if (ok) CaptureUi.success(uiCtx) else CaptureUi.brand(uiCtx),
            10,
        )
    }

    /** 只更新单张卡片的分类胶囊，不重建整页。 */
    private fun updatePendingCategory(itemId: String, categoryName: String?, source: String?) {
        val chip = pendingCategoryChips[itemId] ?: return
        val snapshot = latestSnapshot ?: return
        val newPending = snapshot.pendingItems.map { item ->
            if (item.id == itemId) {
                item.copy(categoryName = categoryName, categorySource = source)
            } else {
                item
            }
        }
        latestSnapshot = snapshot.copy(pendingItems = newPending)
        pendingCategorySources[itemId] = source
        stylePendingCategoryChip(chip, categoryName, source)
        updateSummaryStatsOnly()
    }

    private fun applyPendingCategoryUpdates(updates: Map<String, Pair<String?, String?>>) {
        if (updates.isEmpty()) return
        val snapshot = latestSnapshot ?: return
        val newPending = snapshot.pendingItems.map { item ->
            val update = updates[item.id]
            if (update != null) {
                item.copy(categoryName = update.first, categorySource = update.second)
            } else {
                item
            }
        }
        latestSnapshot = snapshot.copy(pendingItems = newPending)
        updates.forEach { (id, update) ->
            pendingCategorySources[id] = update.second
            pendingCategoryChips[id]?.let { chip ->
                stylePendingCategoryChip(chip, update.first, update.second)
            }
        }
        updateSummaryStatsOnly()
    }

    private fun currentPlan(items: List<PaymentCapture>): PendingImportPlanner.Plan {
        val ctx = latestSnapshot?.accountingContext
        return PendingImportPlanner.plan(
            items = items,
            assets = ctx?.assets.orEmpty(),
            assetFeatureEnabled = ctx?.assetFeatureEnabled ?: true,
        )
    }

    private fun summaryAmounts(plan: PendingImportPlanner.Plan): Pair<String, String> {
        val expense = plan.expenseCents
        val income = plan.incomeCents
        val transfer = plan.transferCents
        return when {
            expense > 0L -> {
                val amount = "-${formatAmount(expense)}"
                val label = when {
                    income > 0L && transfer > 0L ->
                        "支出 · 另有收入/退款 +${formatAmount(income)} · 转账/还款 ${formatAmount(transfer)}"
                    income > 0L -> "支出 · 另有收入/退款 +${formatAmount(income)}"
                    transfer > 0L -> "支出 · 转账/还款 ${formatAmount(transfer)}"
                    else -> "合计支出"
                }
                amount to label
            }
            income > 0L -> {
                val amount = "+${formatAmount(income)}"
                val label = if (transfer > 0L) {
                    "合计收入/退款 · 转账/还款 ${formatAmount(transfer)}"
                } else {
                    "合计收入/退款"
                }
                amount to label
            }
            transfer > 0L -> formatAmount(transfer) to "合计转账/还款"
            else -> formatAmount(0L) to "合计支出"
        }
    }

    private fun updateSummaryImportButton() {
        val button = summaryImportButton ?: return
        val items = latestSnapshot?.pendingItems.orEmpty()
        val plan = currentPlan(items)
        val canImportAll = plan.ready.isNotEmpty() || plan.missingCategory.isNotEmpty()
        button.text = if (isAiBusy) "自动归类中…" else "全部入账 · ${plan.ready.size} 笔"
        button.isEnabled = !isAiBusy
        button.setTextColor(if (canImportAll) CaptureUi.onBrand(uiCtx) else CaptureUi.textMuted(uiCtx))
        button.background = CaptureUi.rippleBg(
            fillColor = if (canImportAll) CaptureUi.brand(uiCtx) else CaptureUi.bgSegment(uiCtx),
            radiusPx = dp(11),
        )
    }

    /** 只刷新统计文字和按钮，不重建 hero、不改变滚动位置。 */
    private fun updateSummaryStatsOnly() {
        val items = latestSnapshot?.pendingItems ?: return
        if (items.isEmpty()) return
        val plan = currentPlan(items)
        val expenseCents = plan.expenseCents
        val incomeCents = plan.incomeCents
        val readyCount = plan.ready.size
        val missingCount = plan.missingCategory.size
        val transferCount = plan.transfersReady.size + plan.transfersIncomplete.size
        val blockedCount = plan.blocked.size
        val possibleDupCount = plan.possibleDuplicates.size
        summaryStatsTitleView?.text = "${items.size} 笔待入账"
        summaryStatsSubView?.apply {
            val base = when {
                items.all { it.splitRequested } -> "已勾选拆分 ${items.size} 笔，请逐笔点“拆分入账”"
                missingCount == 0 && transferCount == 0 -> "全部已匹配分类，可直接全部入账"
                missingCount == 0 -> "全部已匹配分类 · 转账/还款 $transferCount（逐笔确认）"
                else -> "可入账 $readyCount · 待分类 $missingCount · 转账/还款 $transferCount（逐笔确认）"
            }
            var full = base
            if (blockedCount > 0) full = "$full · 另有 $blockedCount 笔需处理"
            if (possibleDupCount > 0) full = "$full · $possibleDupCount 笔可能已记（逐笔确认）"
            text = full
            val allClear = missingCount == 0 && transferCount == 0 && blockedCount == 0 &&
                possibleDupCount == 0 && readyCount > 0
            setTextColor(if (allClear) CaptureUi.success(uiCtx) else CaptureUi.textSecondary(uiCtx))
        }
        val amounts = summaryAmounts(plan)
        val showIncomePrimary = expenseCents == 0L && incomeCents > 0L
        summaryAmountView?.apply {
            text = amounts.first
            setTextColor(if (showIncomePrimary) CaptureUi.success(uiCtx) else CaptureUi.textPrimary(uiCtx))
        }
        summaryAmountLabelView?.text = amounts.second
        updateSummaryImportButton()
    }

    private fun updatePendingAsset(
        itemId: String,
        assetName: String?,
        rawChannel: String?,
        isRefund: Boolean = false,
    ) {
        val chip = pendingAssetChips[itemId] ?: return
        val hasAsset = !assetName.isNullOrBlank()
        val neutralWhenBlank = isRefund && rawChannel.isNullOrBlank()
        val okStyle = hasAsset || neutralWhenBlank
        chip.text = when {
            hasAsset -> "账户 · $assetName"
            !rawChannel.isNullOrBlank() -> "绑定账户 · $rawChannel"
            isRefund -> "退回 · 原账户"
            else -> "选择账户"
        }
        chip.setTextColor(if (okStyle) CaptureUi.textSecondary(uiCtx) else CaptureUi.warning(uiCtx))
        chip.background = CaptureUi.rippleBg(
            fillColor = if (okStyle) CaptureUi.bgSubtle(uiCtx) else CaptureUi.warningSoft(uiCtx),
            radiusPx = dp(8),
            strokeWidthPx = dp(1),
            strokeColor = if (okStyle) CaptureUi.border(uiCtx) else CaptureUi.warningBorder(uiCtx),
        )
        CaptureUi.applyTrailingIcon(
            chip,
            this,
            R.drawable.ic_chevron_down,
            if (okStyle) CaptureUi.textSecondary(uiCtx) else CaptureUi.warning(uiCtx),
            10,
        )
    }

    /**
     * 卡片里改完资产后同步内存快照：汇总「一键入账」读的是 latestSnapshot，
     * 不同步会继续用旧资产名去入账。
     */
    private fun applyPendingAssetUpdate(itemId: String, assetName: String?) {
        val snapshot = latestSnapshot ?: return
        latestSnapshot = snapshot.copy(
            pendingItems = snapshot.pendingItems.map { item ->
                if (item.id == itemId) item.copy(assetName = assetName) else item
            }
        )
        updateSummaryStatsOnly()
    }

    private fun updatePendingBook(itemId: String, book: String) {
        val chip = pendingBookChips[itemId] ?: return
        chip.text = "账本 · $book"
    }

    private fun updateInboxTabCount(pending: List<PaymentCapture> = latestSnapshot?.pendingItems.orEmpty()) {
        tabViews[0].text = if (pending.isNotEmpty()) "待记 ${pending.size}" else "待记"
    }

    private fun refreshSummaryHeroCard() {
        val snapshot = latestSnapshot ?: return
        val container = inboxContainer ?: return
        if (currentTab != 0) return
        val items = snapshot.pendingItems
        if (items.isEmpty()) {
            val old = summaryHeroCardView
            if (old != null) {
                (old.parent as? ViewGroup)?.removeView(old)
                summaryHeroCardView = null
            }
            if (emptyStateCardView == null) {
                val empty = buildEmptyStateCard()
                emptyStateCardView = empty
                container.addView(empty, 0)
            }
            return
        }
        emptyStateCardView?.let { empty ->
            (empty.parent as? ViewGroup)?.removeView(empty)
            emptyStateCardView = null
        }
        val existingHero = summaryHeroCardView
        if (existingHero != null && existingHero.parent == container) {
            updateSummaryStatsOnly()
            return
        }
        val newHero = buildSummaryHeroCard(items)
        summaryHeroCardView = newHero
        container.addView(newHero, 0)
    }

    /** 入账成功后只移除对应卡片，更新统计和空状态，不触发整页重读。 */
    private suspend fun removePendingCards(ids: Set<String>) {
        if (ids.isEmpty()) return
        val snapshot = latestSnapshot ?: return
        val container = inboxContainer ?: return
        val scroll = (bodyFrame.getChildAt(0) as? ScrollView)?.scrollY ?: 0
        var removedAbove = 0
        ids.forEach { id ->
            val card = pendingCardViews.remove(id) ?: return@forEach
            if (card.top < scroll) removedAbove += card.height
            (card.parent as? ViewGroup)?.removeView(card)
            pendingCategoryChips.remove(id)
            pendingCategorySources.remove(id)
            pendingAssetChips.remove(id)
            pendingBookChips.remove(id)
        }
        val newPending = snapshot.pendingItems.filterNot { it.id in ids }
        latestSnapshot = snapshot.copy(pendingItems = newPending)
        updateInboxTabCount(newPending)
        refreshSummaryHeroCard()
        if (removedAbove > 0) {
            (bodyFrame.getChildAt(0) as? ScrollView)?.scrollTo(0, (scroll - removedAbove).coerceAtLeast(0))
        }
        CaptureNotifier.refreshAll(this)
    }

    private fun ignoredTitleText(count: Int): String =
        if (count >= 50) "已跳过 ($count · 仅最近 50 条)" else "已跳过 ($count)"

    private fun buildIgnoredRow(item: PaymentCapture): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(9), 0, 0)
        }
        ignoredItemRowViews[item.id] = row
        val amountPrefix = when {
            item.billType == LocalBillType.TYPE_INCOME ||
                CaptureTypeRules.isRefundLike(item.subType, item.needsRefundLink) -> "+"
            CaptureTypeRules.isTransferLike(item.billType, item.subType) -> ""
            else -> "-"
        }
        row.addView(TextView(this).apply {
            text = buildString {
                append(amountPrefix).append(formatAmount(item.amountCents))
                item.merchant?.takeIf { it.isNotBlank() }?.let { append(" · ").append(it.take(12)) }
                append(" · ").append(rowTimeFormat.format(Date(item.paidAt)))
            }
            textSize = 12.5f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(CaptureUi.textMuted(uiCtx))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
        })
        row.addView(
            CaptureUi.button(
                activity = this,
                text = "恢复",
                textColor = CaptureUi.brand(uiCtx),
                bgColor = CaptureUi.brandSoft(uiCtx),
                strokeColor = CaptureUi.brandBorder(uiCtx),
                radiusDp = 9,
                paddingH = 12,
                paddingV = 6,
                textSizeSp = 12f,
            ) { restoreIgnored(item) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        return row
    }

    /** 待记列表底部的“已不计”折叠区，只做恢复，不改变列表主体结构。 */
    private fun buildIgnoredSection(items: List<PaymentCapture>): View {
        ignoredItemRowViews.clear()
        val card = CaptureUi.card(
            activity = this,
            paddingH = 14,
            paddingV = 12,
            radiusDp = 14,
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(10) }
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setOnClickListener {
                toggleIgnoredSection()
            }
        }
        val titleTv = TextView(this).apply {
            text = ignoredTitleText(items.size)
            textSize = 13.5f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(CaptureUi.textSecondary(uiCtx))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        ignoredTitleView = titleTv
        header.addView(titleTv)
        header.addView(TextView(this).apply {
            text = if (ignoredExpanded) "收起" else "展开"
            textSize = 12f
            setTextColor(CaptureUi.brand(uiCtx))
            setPadding(dp(8), dp(4), 0, dp(4))
            CaptureUi.applyTrailingIcon(
                this,
                this@PendingListActivity,
                if (ignoredExpanded) R.drawable.ic_chevron_up else R.drawable.ic_chevron_down,
                CaptureUi.brand(uiCtx),
                10,
            )
        })
        card.addView(header)
        if (!ignoredExpanded) return card

        items.forEach { item ->
            card.addView(buildIgnoredRow(item))
        }
        return card
    }

    private fun toggleIgnoredSection() {
        ignoredExpanded = !ignoredExpanded
        rebuildIgnoredSection()
    }

    private fun rebuildIgnoredSection() {
        val snapshot = latestSnapshot ?: return
        val container = inboxContainer ?: return
        val old = ignoredCardView
        val index = old?.let { container.indexOfChild(it) }?.takeIf { it >= 0 } ?: container.childCount
        if (old != null) container.removeView(old)
        if (snapshot.ignoredItems.isEmpty()) {
            ignoredCardView = null
            ignoredTitleView = null
            return
        }
        val newSection = buildIgnoredSection(snapshot.ignoredItems)
        ignoredCardView = newSection as? ViewGroup
        container.addView(newSection, index.coerceAtMost(container.childCount))
    }

    private fun restoreIgnored(item: PaymentCapture) {
        if (!statusUpdateInFlightIds.add(item.id)) return
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    CaptureApp.from(this@PendingListActivity).repository
                        .updateStatus(item.id, CaptureStatus.PENDING, notify = false)
                }
                CaptureInboxEvents.notifyChanged(reloadInbox = false)

                // 局部更新 UI：不发 reloadInbox 信号、不删建统计卡，彻底避免闪烁与高度两次跳变。
                val snapshot = latestSnapshot
                val restoredItem = item.copy(status = CaptureStatus.PENDING)
                val newPending = if (snapshot != null) snapshot.pendingItems + restoredItem else listOf(restoredItem)
                val newIgnored = snapshot?.ignoredItems?.filterNot { it.id == item.id } ?: emptyList()
                if (snapshot != null) {
                    latestSnapshot = snapshot.copy(
                        pendingItems = newPending,
                        ignoredItems = newIgnored,
                    )
                }

                updateInboxTabCount(newPending)

                val scrollView = bodyFrame.getChildAt(0) as? ScrollView
                val currentScrollY = scrollView?.scrollY ?: 0
                val ignoredCard = ignoredCardView
                val ignoredBeforeTop = ignoredCard?.top

                // 同步移除已不计行（并在空时移除已不计卡片），避免 180ms 后异步移除再次跳动布局。
                val rowView = ignoredItemRowViews.remove(item.id)
                if (newIgnored.isEmpty()) {
                    ignoredCard?.let { ic ->
                        (ic.parent as? ViewGroup)?.removeView(ic)
                    }
                    ignoredCardView = null
                    ignoredTitleView = null
                } else {
                    rowView?.let { (it.parent as? ViewGroup)?.removeView(it) }
                    ignoredTitleView?.text = ignoredTitleText(newIgnored.size)
                }

                val container = inboxContainer
                if (container != null && currentTab == 0) {
                    refreshSummaryHeroCard()
                    val newCard = buildCaptureCard(restoredItem, latestSnapshot?.accountingContext)
                    pendingCardViews[restoredItem.id] = newCard
                    val insertIdx = ignoredCardView?.takeIf { it.parent == container }?.let {
                        container.indexOfChild(it)
                    } ?: container.childCount
                    container.addView(newCard, insertIdx)

                    if (currentScrollY > 0 && ignoredBeforeTop != null && ignoredCardView != null) {
                        val anchoredCard = ignoredCardView
                        container.post {
                            val newTop = anchoredCard?.top ?: return@post
                            val delta = newTop - ignoredBeforeTop
                            if (delta > 0) scrollView?.scrollBy(0, delta)
                        }
                    }
                }

                toast("已恢复到待记")
                CaptureNotifier.refreshAllAsync(this@PendingListActivity)
            } catch (t: Throwable) {
                if (t is CancellationException) return@launch
                toast("恢复失败：${t.message ?: t.javaClass.simpleName}")
            } finally {
                statusUpdateInFlightIds.remove(item.id)
            }
        }
    }

    private fun buildSummaryHeroCard(items: List<PaymentCapture>): View {
        val plan = currentPlan(items)
        val expenseCents = plan.expenseCents
        val incomeCents = plan.incomeCents
        val readyItems = plan.ready
        val missingCategoryItems = plan.missingCategory
        val unmappedCount = plan.missingCategory.size
        val transferCount = plan.transfersReady.size + plan.transfersIncomplete.size
        val blockedCount = plan.blocked.size
        val possibleDupCount = plan.possibleDuplicates.size

        val card = CaptureUi.card(
            activity = this,
            paddingH = 16,
            paddingV = 15,
            radiusDp = 16,
            fillColor = CaptureUi.bgSurface(uiCtx),
            strokeColor = CaptureUi.brandBorder(uiCtx),
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(12) }
        }

        // 上行：左侧笔数标题（weight=1）+ 右侧总金额（WRAP_CONTENT，永不重叠）
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val statsTitle = TextView(this).apply {
            text = "${items.size} 笔待入账"
            textSize = 16.5f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(CaptureUi.textPrimary(uiCtx))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        summaryStatsTitleView = statsTitle
        headerRow.addView(statsTitle)

        val showIncomePrimary = expenseCents == 0L && incomeCents > 0L
        val amounts = summaryAmounts(plan)
        val amountView = TextView(this).apply {
            text = amounts.first
            textSize = 20f
            setTypeface(typeface, Typeface.BOLD)
            fontFeatureSettings = "tnum"
            maxLines = 1
            isSingleLine = true
            gravity = Gravity.END
            setTextColor(if (showIncomePrimary) CaptureUi.success(uiCtx) else CaptureUi.textPrimary(uiCtx))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = dp(12) }
        }
        summaryAmountView = amountView
        headerRow.addView(amountView)
        card.addView(headerRow)

        // 中行：状态说明（可换行）+ 收入/转账分项
        val statsSub = TextView(this).apply {
            val base = when {
                items.all { it.splitRequested } && items.isNotEmpty() ->
                    "已勾选拆分 ${items.size} 笔，请逐笔点“拆分入账”"
                unmappedCount == 0 && transferCount == 0 -> "全部已匹配分类，可直接全部入账"
                unmappedCount == 0 -> "全部已匹配分类 · 转账/还款 $transferCount（逐笔确认）"
                else -> "可入账 ${readyItems.size} · 待分类 $unmappedCount · 转账/还款 $transferCount（逐笔确认）"
            }
            var full = base
            if (blockedCount > 0) full = "$full · 另有 $blockedCount 笔需处理"
            if (possibleDupCount > 0) full = "$full · $possibleDupCount 笔可能已记（逐笔确认）"
            text = full
            textSize = 12f
            val allClear = unmappedCount == 0 && transferCount == 0 && blockedCount == 0 &&
                possibleDupCount == 0 && readyItems.isNotEmpty()
            setTextColor(if (allClear) CaptureUi.success(uiCtx) else CaptureUi.textSecondary(uiCtx))
            setPadding(0, dp(4), 0, 0)
        }
        summaryStatsSubView = statsSub
        card.addView(statsSub)

        val amountLabel = TextView(this).apply {
            text = amounts.second
            textSize = 11f
            setTextColor(CaptureUi.textMuted(uiCtx))
            setPadding(0, dp(2), 0, 0)
        }
        summaryAmountLabelView = amountLabel
        card.addView(amountLabel)

        // 下行：批量入账主按钮 + AI 统一归类次按钮
        val batchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(12), 0, 0)
        }

        val canImportAll = readyItems.isNotEmpty() || missingCategoryItems.isNotEmpty()
        val importAllBtn = CaptureUi.button(
            activity = this,
            text = if (isAiBusy) "自动归类中…" else "全部入账 · ${readyItems.size} 笔",
            textColor = if (canImportAll) CaptureUi.onBrand(uiCtx) else CaptureUi.textMuted(uiCtx),
            bgColor = if (canImportAll) CaptureUi.brand(uiCtx) else CaptureUi.bgSegment(uiCtx),
            onClick = {
                if (isAiBusy) return@button
                val latestItems = latestSnapshot?.pendingItems.orEmpty()
                val latestPlan = currentPlan(latestItems)
                val latestReady = latestPlan.ready
                val latestMissing = latestPlan.missingCategory
                when {
                    latestReady.isNotEmpty() || latestMissing.isNotEmpty() ->
                        confirmAndBatchImport(latestReady, latestMissing)
                    latestItems.any { it.splitRequested } ->
                        toast("勾选拆分的账单请逐笔点“拆分入账”")
                    latestPlan.transfersReady.isNotEmpty() || latestPlan.transfersIncomplete.isNotEmpty() ->
                        toast("转账/还款请在卡片上逐笔点「直接入账」确认")
                    latestPlan.possibleDuplicates.isNotEmpty() ->
                        toast("${latestPlan.possibleDuplicates.size} 笔可能已记，请逐笔确认")
                    latestPlan.blocked.isNotEmpty() ->
                        toast("有 ${latestPlan.blocked.size} 笔金额/币种异常，请逐笔处理")
                    else -> toast("没有可入账的账单")
                }
            },
        )
        summaryImportButton = importAllBtn
        batchRow.addView(
            importAllBtn,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) },
        )
        val aiClassifyBtn = CaptureUi.button(
            activity = this,
            text = if (isAiBusy) "归类中…" else "AI 统一归类",
            textColor = CaptureUi.aiTeal(uiCtx),
            bgColor = CaptureUi.aiTealSoft(uiCtx),
            strokeColor = CaptureUi.aiTealBorder(uiCtx),
            onClick = { classifyPendingWithAi() },
        )
        batchRow.addView(
            aiClassifyBtn,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        card.addView(batchRow)

        return card
    }

    private fun buildEmptyStateCard(): View {
        val emptyCard = CaptureUi.card(
            activity = this,
            paddingH = 24,
            paddingV = 36,
            radiusDp = 16,
        ).apply {
            gravity = Gravity.CENTER
        }
        val badge = FrameLayout(this).apply {
            background = CaptureUi.roundedBg(
                CaptureUi.successSoft(uiCtx),
                dp(999),
                dp(1),
                CaptureUi.successBorder(uiCtx),
            )
        }
        emptyCard.addView(
            badge,
            LinearLayout.LayoutParams(dp(52), dp(52)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(12)
            },
        )
        badge.addView(
            CaptureUi.icon(this, R.drawable.ic_check, 24, CaptureUi.success(uiCtx)),
            FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER),
        )
        emptyCard.addView(TextView(this).apply {
            text = "待记账单已全部清空"
            textSize = 16.5f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(CaptureUi.textPrimary(uiCtx))
        })
        emptyCard.addView(TextView(this).apply {
            text = "${CaptureSources.all.joinToString("、") { it.displayName }}付款时会自动留底到这里；敲击手机背面即可在记账悬浮窗里顺手分类入账。"
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(CaptureUi.textSecondary(uiCtx))
            setLineSpacing(0f, 1.25f)
            setPadding(dp(8), dp(6), dp(8), dp(18))
        })
        emptyCard.addView(
            CaptureUi.button(
                activity = this,
                text = "试记一笔",
                textColor = CaptureUi.brand(uiCtx),
                bgColor = CaptureUi.brandSoft(uiCtx),
                strokeColor = CaptureUi.brandBorder(uiCtx),
                paddingH = 18,
                paddingV = 10,
            ) { simulateCapture() }.apply {
                setOnLongClickListener {
                    showCustomSimulateDialog()
                    true
                }
            }
        )
        return emptyCard
    }

    private fun buildCaptureCard(item: PaymentCapture, ctx: AccountingContext?): View {
        val card = CaptureUi.card(
            activity = this,
            paddingH = 15,
            paddingV = 13,
            radiusDp = 15,
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(10) }
        }

        // 第一行：来源徽章 + 商户名 + 时间 + 金额
        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val isWechat = item.source == CaptureSource.WECHAT
        topRow.addView(TextView(this).apply {
            text = sourceLabel(item.source)
            textSize = 11f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(if (isWechat) CaptureUi.wechat(uiCtx) else CaptureUi.alipay(uiCtx))
            setPadding(dp(7), dp(2), dp(7), dp(2))
            background = CaptureUi.roundedBg(
                fillColor = if (isWechat) CaptureUi.wechatSoft(uiCtx) else CaptureUi.alipaySoft(uiCtx),
                radiusPx = dp(6),
            )
        })

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(8)
                marginEnd = dp(8)
            }
        }
        titleCol.addView(TextView(this).apply {
            text = CaptureMerchant.preferred(item)?.takeIf { it.isNotBlank() } ?: "未知商户"
            textSize = 14.5f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(CaptureUi.textPrimary(uiCtx))
        })
        titleCol.addView(TextView(this).apply {
            text = buildString {
                append(rowTimeFormat.format(Date(item.paidAt)))
                item.paymentMethodRaw?.takeIf { it.isNotBlank() }?.let { raw ->
                    append(" · ").append(raw)
                }
            }
            textSize = 11.5f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(CaptureUi.textMuted(uiCtx))
        })
        topRow.addView(titleCol)

        val isRefund = CaptureTypeRules.isRefundLike(item.subType, item.needsRefundLink)
        val isIncome = item.billType == LocalBillType.TYPE_INCOME
        val isTransfer = CaptureTypeRules.isTransferLike(item.billType, item.subType)
        // 拆分状态提前声明：复选框在备注下，工作区紧随其后，靠闭包共享。
        // P0-7：内存为空时从落盘恢复，保证进程重建后按 captureId 恢复预览。
        val splitSubItems = splitDrafts.getOrPut(item.id) {
            val restored = loadPersistedSplitDraft(item.id)
            if (restored.isNotEmpty()) restored else mutableListOf()
        }
        var splitRequested = (item.splitRequested || splitSubItems.isNotEmpty()) &&
            !isTransfer && !isRefund
        var splitCheckBox: CheckBox? = null
        when {
            isRefund -> topRow.addView(TextView(this).apply {
                text = "退款"
                textSize = 10.5f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(CaptureUi.success(uiCtx))
                setPadding(dp(6), dp(2), dp(6), dp(2))
                background = CaptureUi.roundedBg(CaptureUi.successSoft(uiCtx), dp(6), dp(1), CaptureUi.successBorder(uiCtx))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { marginEnd = dp(6) }
            })
            isIncome -> topRow.addView(TextView(this).apply {
                text = "收入"
                textSize = 10.5f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(CaptureUi.success(uiCtx))
                setPadding(dp(6), dp(2), dp(6), dp(2))
                background = CaptureUi.roundedBg(CaptureUi.successSoft(uiCtx), dp(6), dp(1), CaptureUi.successBorder(uiCtx))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { marginEnd = dp(6) }
            })
            isTransfer -> topRow.addView(TextView(this).apply {
                text = if (CaptureTypeRules.isRepayment(item.billType, item.subType)) "还款" else "转账"
                textSize = 10.5f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(CaptureUi.brand(uiCtx))
                setPadding(dp(6), dp(2), dp(6), dp(2))
                background = CaptureUi.roundedBg(CaptureUi.brandSoft(uiCtx), dp(6), dp(1), CaptureUi.brandBorder(uiCtx))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { marginEnd = dp(6) }
            })
        }

        if (item.status == CaptureStatus.POSSIBLE_DUPLICATE) {
            topRow.addView(TextView(this).apply {
                text = "可能已记"
                textSize = 10.5f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(CaptureUi.warning(uiCtx))
                setPadding(dp(6), dp(2), dp(6), dp(2))
                background = CaptureUi.roundedBg(CaptureUi.warningSoft(uiCtx), dp(6), dp(1), CaptureUi.warningBorder(uiCtx))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { marginEnd = dp(6) }
            })
        }

        if (item.excludeFromStats) {
            topRow.addView(TextView(this).apply {
                text = "已排除统计"
                textSize = 10.5f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(CaptureUi.warning(uiCtx))
                setPadding(dp(6), dp(2), dp(6), dp(2))
                background = CaptureUi.roundedBg(CaptureUi.warningSoft(uiCtx), dp(6), dp(1), CaptureUi.warningBorder(uiCtx))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { marginEnd = dp(6) }
            })
        }

        val isMerged = item.channel?.contains("+") == true
        if (isMerged) {
            topRow.addView(TextView(this).apply {
                text = "多渠道合并"
                textSize = 10.5f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(CaptureUi.brand(uiCtx))
                setPadding(dp(6), dp(2), dp(6), dp(2))
                background = CaptureUi.roundedBg(CaptureUi.brandSoft(uiCtx), dp(6), dp(1), CaptureUi.brandBorder(uiCtx))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { marginEnd = dp(6) }
                setOnClickListener {
                    showMergedDetailsDialog(item)
                }
            })
        }

        val amountPrefix = when {
            isIncome || isRefund -> "+"
            isTransfer -> ""
            else -> "-"
        }
        topRow.addView(TextView(this).apply {
            text = "$amountPrefix${formatAmount(item.amountCents)}"
            textSize = 17.5f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(if (isIncome || isRefund) CaptureUi.success(uiCtx) else CaptureUi.textPrimary(uiCtx))
        })
        card.addView(topRow)

        // 第二行：【账户 Chip】+【分类 Chip】
        val chipRow1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, dp(4))
        }

        val mappedAsset = item.assetName
        // 卡片是渲染快照：资产 chip 改选后要立刻反映到「直接入账 / 悬浮窗细改」的草稿里。
        var currentAsset = item.assetName
        val rawChannel = item.paymentMethodRaw
        val hasAsset = !mappedAsset.isNullOrBlank()
        val neutralRefundAsset = isRefund && rawChannel.isNullOrBlank()
        val okAssetStyle = hasAsset || neutralRefundAsset
        val assetText = when {
            hasAsset -> "账户 · $mappedAsset"
            !rawChannel.isNullOrBlank() -> "绑定账户 · $rawChannel"
            isRefund -> "退回 · 原账户"
            else -> "选择账户"
        }
        val assetChip = CaptureUi.chip(
            activity = this,
            text = assetText,
            textColor = if (okAssetStyle) CaptureUi.textSecondary(uiCtx) else CaptureUi.warning(uiCtx),
            bgColor = if (okAssetStyle) CaptureUi.bgSubtle(uiCtx) else CaptureUi.warningSoft(uiCtx),
            strokeColor = if (okAssetStyle) CaptureUi.border(uiCtx) else CaptureUi.warningBorder(uiCtx),
            trailingIconRes = R.drawable.ic_chevron_down,
            trailingIconTint = if (okAssetStyle) CaptureUi.textSecondary(uiCtx) else CaptureUi.warning(uiCtx),
        ) {
            showAssetPicker(item, ctx) { picked ->
                currentAsset = picked.takeIf { it.isNotBlank() }
            }
        }.apply {
            maxWidth = dp(190)
        }
        pendingAssetChips[item.id] = assetChip
        chipRow1.addView(
            assetChip,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(8)
            },
        )
        var currentCategory = item.categoryName
        var currentCategorySource = item.categorySource
        fun styleCategoryChip(tv: TextView, cat: String?, source: String? = currentCategorySource) {
            // 退款分类跟随原账单，备注/AI 不覆盖。
            if (isRefund) return
            stylePendingCategoryChip(tv, cat, source)
        }
        val categoryOnClick: (() -> Unit)? = if (isRefund) {
            null
        } else {
            fun() { showCategoryPicker(item, ctx) }
        }
        val categoryChip = CaptureUi.chip(
            activity = this,
            text = "",
            textColor = CaptureUi.success(uiCtx),
            bgColor = CaptureUi.successSoft(uiCtx),
            trailingIconRes = if (isRefund) null else R.drawable.ic_chevron_down,
            trailingIconTint = CaptureUi.success(uiCtx),
            onClick = categoryOnClick,
        )
        // 退款卡分类显示原账单分类（无箭头、不可点，避免和关联入口抢语义）。
        fun applyRefundCategory(cat: String?) {
            val ok = !cat.isNullOrBlank()
            categoryChip.text = if (ok) "分类 · $cat" else "待关联原账单"
            categoryChip.setTextColor(if (ok) CaptureUi.success(uiCtx) else CaptureUi.textMuted(uiCtx))
            categoryChip.background = CaptureUi.roundedBg(
                fillColor = if (ok) CaptureUi.successSoft(uiCtx) else CaptureUi.bgSubtle(uiCtx),
                radiusPx = dp(8),
                strokeWidthPx = dp(1),
                strokeColor = if (ok) CaptureUi.successBorder(uiCtx) else CaptureUi.border(uiCtx),
            )
            categoryChip.setCompoundDrawables(null, null, null, null)
        }
        if (isRefund) {
            if ((item.refundSourceBillId ?: 0L) > 0L) {
                categoryChip.text = "分类 · 读取中…"
                categoryChip.setTextColor(CaptureUi.textMuted(uiCtx))
                categoryChip.background = CaptureUi.roundedBg(CaptureUi.bgSubtle(uiCtx), dp(8), dp(1), CaptureUi.border(uiCtx))
                categoryChip.setCompoundDrawables(null, null, null, null)
            } else {
                categoryChip.visibility = View.GONE
            }
        } else {
            styleCategoryChip(categoryChip, currentCategory, currentCategorySource)
            if (isTransfer) {
                categoryChip.visibility = View.GONE
            } else {
                categoryChip.visibility = if (splitRequested) View.GONE else View.VISIBLE
            }
            pendingCategoryChips[item.id] = categoryChip
            pendingCategorySources[item.id] = currentCategorySource
        }
        // 分类 chip 回到账户同行（拆分入口已挪到备注下的复选框）。
        chipRow1.addView(
            categoryChip,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(8)
            },
        )
        if (isTransfer) {
            val hasToAsset = !item.toAssetName.isNullOrBlank()
            val toChip = CaptureUi.chip(
                activity = this,
                text = if (hasToAsset) "到 · ${item.toAssetName}" else "选择转入账户",
                textColor = if (hasToAsset) CaptureUi.textSecondary(uiCtx) else CaptureUi.warning(uiCtx),
                bgColor = if (hasToAsset) CaptureUi.bgSubtle(uiCtx) else CaptureUi.warningSoft(uiCtx),
                strokeColor = if (hasToAsset) CaptureUi.border(uiCtx) else CaptureUi.warningBorder(uiCtx),
                trailingIconRes = R.drawable.ic_chevron_down,
                trailingIconTint = if (hasToAsset) CaptureUi.textSecondary(uiCtx) else CaptureUi.warning(uiCtx),
                onClick = { showToAssetPicker(item) },
            ).apply {
                maxWidth = dp(180)
            }
            chipRow1.addView(
                toChip,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    .apply { marginEnd = dp(8) },
            )
        }
        card.addView(chipRow1)

        // 退款关联：单行对齐展示关联入口、取消关联与「转为普通收入」。
        if (isRefund) {
            val linked = (item.refundSourceBillId ?: 0L) > 0L
            fun rowParams() = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = dp(8) }

            val refundRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(2), 0, dp(4))
            }
            val linkChip = CaptureUi.chip(
                activity = this,
                text = if (linked) "已关联：读取中…" else "关联退款",
                textColor = if (linked) CaptureUi.success(uiCtx) else CaptureUi.warning(uiCtx),
                bgColor = if (linked) CaptureUi.successSoft(uiCtx) else CaptureUi.warningSoft(uiCtx),
                strokeColor = if (linked) CaptureUi.successBorder(uiCtx) else CaptureUi.warningBorder(uiCtx),
                trailingIconRes = R.drawable.ic_chevron_down,
                trailingIconTint = if (linked) CaptureUi.success(uiCtx) else CaptureUi.warning(uiCtx),
                onClick = { showRefundSourcePicker(item) },
            ).apply {
                maxWidth = dp(196)
            }
            refundRow.addView(linkChip, rowParams())

            if (linked) {
                refundRow.addView(
                    CaptureUi.chip(
                        activity = this,
                        text = getString(R.string.refund_unlink),
                        textColor = CaptureUi.textSecondary(uiCtx),
                        bgColor = CaptureUi.bgSubtle(uiCtx),
                        strokeColor = CaptureUi.border(uiCtx),
                        onClick = {
                            scope.launch {
                                withContext(Dispatchers.IO) {
                                    CaptureApp.from(this@PendingListActivity).repository
                                        .unlinkRefundSource(item.id)
                                }
                                toast("已取消关联")
                                load()
                            }
                        },
                    ),
                    rowParams(),
                )
            }

            refundRow.addView(
                View(this),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
            val convertChip = CaptureUi.chip(
                activity = this,
                text = "改为一般收入",
                textColor = CaptureUi.textMuted(uiCtx),
                bgColor = CaptureUi.bgSubtle(uiCtx),
                strokeColor = CaptureUi.border(uiCtx),
                onClick = { convertRefundToNormalIncome(item) },
            )
            refundRow.addView(
                convertChip,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT),
            )
            card.addView(refundRow)

            // 分类 chip 跟随原账单分类；关联后异步补上分类与金额。
            item.refundSourceBillId?.takeIf { it > 0L }?.let { sourceId ->
                scope.launch {
                    val source = withContext(Dispatchers.IO) {
                        runCatching { AppDatabase.getDatabase(this@PendingListActivity).billDao().getBillById(sourceId) }
                            .getOrNull()
                    }
                    if (source == null) {
                        applyRefundCategory(null)
                        linkChip.text = "已关联：原账单"
                    } else {
                        applyRefundCategory(source.categoryName)
                        linkChip.text = "已关联：${source.categoryName.ifBlank { "支出" }} " +
                            String.format(Locale.CHINA, "¥%.2f", source.amount)
                    }
                }
            }
        }

        // 第三行：【账本 Chip】+【不计统计 Chip】+（普通收入时）【关联账单 Chip】
        val chipRow2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(2), 0, dp(8))
        }

        var currentBook = resolveCaptureBook(item, ctx)
        fun styleBookChip(tv: TextView, book: String) {
            tv.text = "账本 · $book"
            tv.setTextColor(CaptureUi.textSecondary(uiCtx))
            tv.background = CaptureUi.rippleBg(
                fillColor = CaptureUi.bgSubtle(uiCtx),
                radiusPx = dp(8),
                strokeWidthPx = dp(1),
                strokeColor = CaptureUi.border(uiCtx),
            )
            CaptureUi.applyTrailingIcon(
                tv,
                this@PendingListActivity,
                R.drawable.ic_chevron_down,
                CaptureUi.textSecondary(uiCtx),
                10,
            )
        }
        lateinit var bookChip: TextView
        bookChip = CaptureUi.chip(
            activity = this,
            text = "",
            textColor = CaptureUi.textSecondary(uiCtx),
            bgColor = CaptureUi.bgSubtle(uiCtx),
        ) {
            showBookPicker(item, ctx) { selectedBook ->
                currentBook = selectedBook
                styleBookChip(bookChip, selectedBook)
            }
        }
        styleBookChip(bookChip, currentBook)
        pendingBookChips[item.id] = bookChip
        chipRow2.addView(
            bookChip,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(8)
            },
        )

        var currentExcludeStats = item.excludeFromStats
        fun styleExcludeStatsChip(tv: TextView, excluded: Boolean) {
            if (excluded) {
                tv.text = "已排除统计"
                tv.setTextColor(CaptureUi.warning(uiCtx))
                tv.background = CaptureUi.rippleBg(
                    fillColor = CaptureUi.warningSoft(uiCtx),
                    radiusPx = dp(8),
                    strokeWidthPx = dp(1),
                    strokeColor = CaptureUi.warningBorder(uiCtx),
                )
            } else {
                tv.text = "不计入统计"
                tv.setTextColor(CaptureUi.textMuted(uiCtx))
                tv.background = CaptureUi.rippleBg(
                    fillColor = CaptureUi.bgSubtle(uiCtx),
                    radiusPx = dp(8),
                    strokeWidthPx = dp(1),
                    strokeColor = CaptureUi.border(uiCtx),
                )
            }
        }
        lateinit var excludeStatsChip: TextView
        excludeStatsChip = CaptureUi.chip(
            activity = this,
            text = "不计入统计",
            textColor = CaptureUi.textMuted(uiCtx),
            bgColor = CaptureUi.bgSubtle(uiCtx),
            strokeColor = CaptureUi.border(uiCtx),
        ) {
            currentExcludeStats = !currentExcludeStats
            styleExcludeStatsChip(excludeStatsChip, currentExcludeStats)
            scope.launch {
                withContext(Dispatchers.IO) {
                    CaptureApp.from(this@PendingListActivity).repository
                        .updateExcludeFromStats(item.id, currentExcludeStats)
                }
            }
            if (currentExcludeStats) {
                toast("已设为「不计入统计」")
            } else {
                toast("已恢复为计入统计")
            }
        }
        styleExcludeStatsChip(excludeStatsChip, currentExcludeStats)
        chipRow2.addView(
            excludeStatsChip,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(8)
            },
        )

        // 普通收入关联入口（可选）：放在 chipRow2 避免与长账户名/分类名同排挤压折行。
        if (isIncome && !isRefund && !isTransfer) {
            val linkChip = CaptureUi.chip(
                activity = this,
                text = if ((item.refundSourceBillId ?: 0L) > 0L) "已关联" else "关联账单",
                textColor = CaptureUi.warning(uiCtx),
                bgColor = CaptureUi.warningSoft(uiCtx),
                strokeColor = CaptureUi.warningBorder(uiCtx),
                trailingIconRes = R.drawable.ic_chevron_down,
                trailingIconTint = CaptureUi.warning(uiCtx),
                onClick = { showRefundSourcePicker(item) },
            )
            chipRow2.addView(
                linkChip,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT),
            )
        }
        card.addView(chipRow2)

        if (!item.ruleName.isNullOrBlank()) {
            card.addView(TextView(this).apply {
                text = "命中规则：${item.ruleName}"
                textSize = 10.5f
                setTextColor(CaptureUi.textMuted(uiCtx))
                setPadding(0, dp(2), 0, dp(6))
            })
        }

        // 第三行：无感自动保存备注框（打字 280ms 只落库并匹配本地规则；AI 只在失焦/完成时调一次）
        var aiRequestedFor: String? = null
        val noteInput = EditText(this).apply {
            setText(item.note.orEmpty())
            hint = "补一句备注，自动归类"
            textSize = 13f
            setTextColor(CaptureUi.textPrimary(uiCtx))
            setHintTextColor(CaptureUi.textMuted(uiCtx))
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_DONE
            setPadding(dp(11), dp(8), dp(11), dp(8))
            background = CaptureUi.roundedBg(CaptureUi.bgSubtle(uiCtx), dp(9), dp(1), CaptureUi.border(uiCtx))
        }
        noteInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val newNote = s?.toString()?.trim().orEmpty()
                aiRequestedFor = null
                noteSaveJobs[item.id]?.cancel()
                noteSaveJobs[item.id] = scope.launch {
                    // 600ms 防抖：只落库 + 跑本地规则；AI 仍在失焦/完成时触发，避免边打字边烧请求。
                    delay(600L)
                    val updated = withContext(Dispatchers.IO) {
                        CaptureApp.from(this@PendingListActivity)
                            .repository
                            .updateNoteAndReclassify(this@PendingListActivity, item.id, newNote)
                    }
                    if (updated != null &&
                        (updated.categoryName != currentCategory ||
                            updated.categorySource != currentCategorySource)
                    ) {
                        currentCategory = updated.categoryName
                        currentCategorySource = updated.categorySource
                        pendingCategorySources[item.id] = currentCategorySource
                        styleCategoryChip(categoryChip, currentCategory, currentCategorySource)
                        updateSummaryStatsOnly()
                    }
                }
            }
        })

        fun triggerAiClassify() {
            val note = noteInput.text?.toString()?.trim().orEmpty()
            if (note.isEmpty()) return
            if (!currentCategory.isNullOrBlank()) {
                scope.launch {
                    val matched = withContext(Dispatchers.IO) {
                        CaptureRuleMatcher.resolveNoteCategory(this@PendingListActivity, note)
                    }
                    if (matched != null && matched != currentCategory) {
                        AlertDialog.Builder(this@PendingListActivity)
                            .setTitle("发现匹配分类规则")
                            .setMessage("备注「$note」命中分类规则「$matched」，是否替换当前分类「$currentCategory」？")
                            .setPositiveButton("替换为 $matched") { _, _ ->
                                scope.launch {
                                    val updated = withContext(Dispatchers.IO) {
                                        CaptureApp.from(this@PendingListActivity).repository.updateDraft(
                                            context = this@PendingListActivity,
                                            id = item.id,
                                            note = note,
                                            assetName = item.assetName,
                                            categoryName = matched,
                                            categorySource = CategorySource.RULE,
                                        )
                                    }
                                    if (updated != null) {
                                        currentCategory = matched
                                        currentCategorySource = CategorySource.RULE
                                        pendingCategorySources[item.id] = currentCategorySource
                                        styleCategoryChip(categoryChip, currentCategory, currentCategorySource)
                                        updateSummaryStatsOnly()
                                    }
                                }
                            }
                            .setNegativeButton("保留原分类", null)
                            .show()
                    }
                }
                return
            }
            if (aiRequestedFor == note) return
            aiRequestedFor = note
            // 归类期间给 chip 一个轻提示，避免用户以为没反应。
            categoryChip.text = "归类中…"
            categoryChip.setTextColor(CaptureUi.textMuted(uiCtx))
            categoryChip.background = CaptureUi.roundedBg(
                CaptureUi.bgSubtle(uiCtx), dp(8), dp(1), CaptureUi.border(uiCtx),
            )
            scope.launch {
                // 先等 600ms 防抖落库，确保 AI 看到的是这条备注，且本地规则已先跑过。
                noteSaveJobs[item.id]?.join()
                val updated = withContext(Dispatchers.IO) {
                    val repository = CaptureApp.from(this@PendingListActivity).repository
                    CaptureNoteClassifier.classifyAndApply(
                        context = this@PendingListActivity,
                        client = bridge,
                        repository = repository,
                        captureId = item.id,
                    )
                }
                if (updated != null &&
                    (updated.categoryName != currentCategory ||
                        updated.categorySource != currentCategorySource)
                ) {
                    currentCategory = updated.categoryName
                    currentCategorySource = updated.categorySource
                    pendingCategorySources[item.id] = currentCategorySource
                    updateSummaryStatsOnly()
                }
                // 无论有没有新分类，都立即刷新 chip，别停在「归类中…」。
                styleCategoryChip(categoryChip, currentCategory, currentCategorySource)
            }
        }

        noteInput.setOnFocusChangeListener { _, hasFocus ->
            noteInput.background = CaptureUi.roundedBg(
                if (hasFocus) CaptureUi.bgSurface(uiCtx) else CaptureUi.bgSubtle(uiCtx),
                dp(9),
                dp(1),
                if (hasFocus) CaptureUi.borderFocus(uiCtx) else CaptureUi.border(uiCtx),
            )
            if (!hasFocus) triggerAiClassify()
        }
        noteInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                triggerAiClassify()
                noteInput.clearFocus()
                true
            } else {
                false
            }
        }
        card.addView(noteInput)

        // 拆分入口回到备注下面：普通支出/收入才显示复选框，勾选后展开下方明细区。
        if (!isRefund && !isTransfer) {
            val cb = CheckBox(this).apply {
                text = "拆成多条明细，分别入账"
                textSize = 12f
                setTextColor(CaptureUi.textSecondary(uiCtx))
                isChecked = splitRequested
                buttonTintList = ColorStateList.valueOf(CaptureUi.brand(uiCtx))
                setPadding(0, dp(4), 0, dp(4))
            }
            splitCheckBox = cb
            card.addView(cb)
        }

        // 备注框下的“拆分记账”工作区（入口是上面的复选框，状态在文件顶部声明）
        val splitWorkArea = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (splitRequested) View.VISIBLE else View.GONE
            setPadding(0, dp(6), 0, dp(4))
        }

        val splitActionsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(2), 0, dp(6))
        }
        splitWorkArea.addView(splitActionsRow)

        val subItemsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        splitWorkArea.addView(subItemsContainer)

        val splitSummaryText = TextView(this).apply {
            textSize = 12f
            setTextColor(CaptureUi.textSecondary(uiCtx))
            setPadding(0, dp(4), 0, dp(4))
        }
        splitWorkArea.addView(splitSummaryText)

        var primaryButton: TextView? = null
        var btnAddAdjustment: View? = null
        var btnQuickRecord: View? = null

        fun renderSubItems() {
            persistSplitDraft(item.id)
            subItemsContainer.removeAllViews()
            val total = item.amountCents ?: 0L
            val currentSum = splitSubItems.sumOf { it.amountCents }
            val diff = total - currentSum

            splitSubItems.forEachIndexed { index, subItem ->
                val row = LinearLayout(this@PendingListActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(3), 0, dp(3))
                }
                val etName = EditText(this@PendingListActivity).apply {
                    setText(subItem.name)
                    hint = "明细名称"
                    textSize = 12.5f
                    setTextColor(CaptureUi.textPrimary(uiCtx))
                    setHintTextColor(CaptureUi.textMuted(uiCtx))
                    isSingleLine = true
                    setPadding(dp(8), dp(6), dp(8), dp(6))
                    background = CaptureUi.roundedBg(CaptureUi.bgSubtle(uiCtx), dp(6), dp(1), CaptureUi.border(uiCtx))
                    addTextChangedListener(object : TextWatcher {
                        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                        override fun afterTextChanged(s: Editable?) {
                            val newName = s?.toString()?.trim().orEmpty()
                            if (index < splitSubItems.size) {
                                splitSubItems[index] = splitSubItems[index].copy(name = newName)
                                persistSplitDraft(item.id)
                            }
                        }
                    })
                }
                row.addView(etName, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.3f).apply { marginEnd = dp(6) })

                val etAmount = EditText(this@PendingListActivity).apply {
                    setText(String.format(Locale.CHINA, "%.2f", subItem.amountCents / 100.0))
                    hint = "金额"
                    inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
                    textSize = 12.5f
                    setTextColor(CaptureUi.textPrimary(uiCtx))
                    setHintTextColor(CaptureUi.textMuted(uiCtx))
                    isSingleLine = true
                    setPadding(dp(8), dp(6), dp(8), dp(6))
                    background = CaptureUi.roundedBg(CaptureUi.bgSubtle(uiCtx), dp(6), dp(1), CaptureUi.border(uiCtx))
                    addTextChangedListener(object : TextWatcher {
                        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                        override fun afterTextChanged(s: Editable?) {
                            val cents = (s?.toString()?.toDoubleOrNull()?.times(100.0))?.toLong() ?: 0L
                            if (index < splitSubItems.size) {
                                splitSubItems[index] = splitSubItems[index].copy(amountCents = cents)
                                persistSplitDraft(item.id)
                                val nowSum = splitSubItems.sumOf { it.amountCents }
                                val nowDiff = total - nowSum
                                splitSummaryText.text = "已拆合计 ¥${String.format(Locale.CHINA, "%.2f", nowSum / 100.0)} / 应付 ¥${String.format(Locale.CHINA, "%.2f", total / 100.0)}${if (nowDiff != 0L) " (差额: ¥${String.format(Locale.CHINA, "%.2f", nowDiff / 100.0)})" else " (已配平)"}"
                                btnAddAdjustment?.visibility = if (nowDiff > 0L) View.VISIBLE else View.GONE
                            }
                        }
                    })
                }
                row.addView(etAmount, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })

                val subCatOk = !subItem.categoryName.isNullOrBlank()
                val subCatChip = CaptureUi.chip(
                    activity = this@PendingListActivity,
                    text = subItem.categoryName?.takeIf { it.isNotBlank() } ?: "选分类",
                    textColor = if (!subItem.categoryName.isNullOrBlank()) CaptureUi.success(uiCtx) else CaptureUi.warning(uiCtx),
                    bgColor = if (!subItem.categoryName.isNullOrBlank()) CaptureUi.successSoft(uiCtx) else CaptureUi.warningSoft(uiCtx),
                    trailingIconRes = R.drawable.ic_chevron_down,
                    trailingIconTint = if (subCatOk) CaptureUi.success(uiCtx) else CaptureUi.warning(uiCtx),
                ) {
                    showCategoryPicker(
                        item = item.copy(categoryName = subItem.categoryName),
                        ctx = ctx,
                        title = "选择「${subItem.name}」的分类",
                    ) { chosenCat ->
                        if (!chosenCat.isNullOrBlank() && index < splitSubItems.size) {
                            splitSubItems[index] = splitSubItems[index].copy(categoryName = chosenCat)
                            renderSubItems()
                        }
                    }
                }
                row.addView(subCatChip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(4) })

                val btnDel = CaptureUi.iconButton(
                    context = this@PendingListActivity,
                    res = R.drawable.ic_close,
                    tint = CaptureUi.textMuted(uiCtx),
                    sizeDp = 30,
                    iconDp = 14,
                    contentDescription = "删除这条明细",
                ) {
                    if (index < splitSubItems.size) {
                        splitSubItems.removeAt(index)
                        renderSubItems()
                    }
                }
                row.addView(btnDel)
                subItemsContainer.addView(row)
            }

            splitSummaryText.text = if (splitSubItems.isEmpty()) {
                "还没有明细：按备注自动拆，或手动加一行"
            } else {
                "已拆合计 ¥${String.format(Locale.CHINA, "%.2f", currentSum / 100.0)} / 应付 ¥${String.format(Locale.CHINA, "%.2f", total / 100.0)}${if (diff != 0L) " (差额: ¥${String.format(Locale.CHINA, "%.2f", diff / 100.0)})" else " (已配平)"}"
            }
            btnAddAdjustment?.visibility = if (diff > 0L && splitSubItems.isNotEmpty()) View.VISIBLE else View.GONE
            primaryButton?.let { btn ->
                if (splitRequested) {
                    if (splitSubItems.isEmpty()) {
                        btn.text = "拆分入账 (0)"
                        btn.isEnabled = false
                        btn.setTextColor(CaptureUi.textMuted(uiCtx))
                        btn.background = CaptureUi.rippleBg(
                            fillColor = CaptureUi.bgSubtle(uiCtx),
                            radiusPx = dp(10),
                            strokeWidthPx = dp(1),
                            strokeColor = CaptureUi.border(uiCtx),
                        )
                    } else {
                        btn.isEnabled = true
                        btn.text = "确认拆分入账 (${splitSubItems.size}笔)"
                        btn.setTextColor(CaptureUi.onBrand(uiCtx))
                        btn.background = CaptureUi.rippleBg(
                            fillColor = CaptureUi.brand(uiCtx),
                            radiusPx = dp(10),
                            strokeWidthPx = 0,
                        )
                    }
                } else {
                    btn.isEnabled = true
                    btn.text = "直接入账"
                    btn.setTextColor(CaptureUi.onBrand(uiCtx))
                    btn.background = CaptureUi.rippleBg(
                        fillColor = CaptureUi.brand(uiCtx),
                        radiusPx = dp(10),
                        strokeWidthPx = 0,
                    )
                }
            }
        }

        // 拆分开关统一入口：复选框、AI 拆单、识图拆单都走这里（只换入口，不改拆单逻辑）。
        fun applySplitRequested(active: Boolean) {
            splitRequested = active
            if (!active) {
                splitDrafts.remove(item.id)
                splitSubItems.clear()
                clearPersistedSplitDraft(item.id)
            }
            splitCheckBox?.let { if (it.isChecked != active) it.isChecked = active }
            if (!isRefund && !isTransfer) {
                categoryChip.visibility = if (active) View.GONE else View.VISIBLE
            }
            btnQuickRecord?.visibility = if (active) View.GONE else View.VISIBLE
            splitWorkArea.visibility = if (active) View.VISIBLE else View.GONE
            renderSubItems()
            scope.launch {
                withContext(Dispatchers.IO) {
                    runCatching {
                        CaptureApp.from(this@PendingListActivity).repository
                            .updateSplitRequested(item.id, active)
                    }
                }
            }
        }

        btnAddAdjustment = CaptureUi.button(
            activity = this,
            text = "+ 补差额调整项",
            textColor = CaptureUi.brand(uiCtx),
            bgColor = CaptureUi.brandSoft(uiCtx),
            strokeColor = CaptureUi.brandBorder(uiCtx),
            paddingV = 6,
            textSizeSp = 12f,
        ) {
            val total = item.amountCents ?: 0L
            val currentSum = splitSubItems.sumOf { it.amountCents }
            val diff = total - currentSum
            if (diff > 0L) {
                splitSubItems.add(
                    CaptureBridgeClient.SplitItem(
                        name = "差额调整",
                        amountCents = diff,
                        categoryName = "其他",
                        inferred = true,
                    )
                )
                renderSubItems()
            }
        }.apply { visibility = View.GONE }
        splitWorkArea.addView(btnAddAdjustment)
        card.addView(splitWorkArea)

        lateinit var btnAiSplit: TextView

        fun runAiSplit() {
            val draftNote = noteInput.text?.toString()?.trim().orEmpty()
            if (draftNote.isBlank()) {
                toast("请先在备注框输入如「苹果30 雪梨40」")
                noteInput.requestFocus()
                return
            }
            if (!splitRequested) {
                applySplitRequested(true)
            } else {
                splitRequested = true
                categoryChip.visibility = View.GONE
                btnQuickRecord?.visibility = View.GONE
                splitWorkArea.visibility = View.VISIBLE
            }

            scope.launch {
                btnAiSplit.isEnabled = false
                btnAiSplit.text = "⏳ 拆分中…"
                splitSummaryText.text = "正在按备注拆分…"
                try {
                    val preview = bridge.previewSplit(
                        captureId = item.id,
                        note = draftNote,
                        totalCents = item.amountCents ?: 0L,
                        billType = item.billType ?: LocalBillType.TYPE_EXPENSE,
                    )
                    if (!splitRequested) return@launch
                    if (preview.ok) {
                        splitSubItems.clear()
                        val newItems = preview.items
                        if (newItems.isEmpty()) {
                            toast("未能从备注中识别出明细条目")
                            renderSubItems()
                        } else {
                            for (sub in newItems) {
                                splitSubItems.add(sub)
                                renderSubItems()
                                delay(120L)
                            }
                            toast("已拆分为 ${newItems.size} 笔明细")
                        }
                    } else {
                        showSplitError(preview.error, preview.message)
                        renderSubItems()
                    }
                } finally {
                    btnAiSplit.isEnabled = true
                    btnAiSplit.text = "按备注拆单"
                }
            }
        }

        btnAiSplit = CaptureUi.chip(
            activity = this,
            text = "按备注拆单",
            textColor = CaptureUi.brand(uiCtx),
            bgColor = CaptureUi.brandSoft(uiCtx),
            strokeColor = CaptureUi.brandBorder(uiCtx),
        ) { runAiSplit() }
        splitActionsRow.addView(
            btnAiSplit,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(6) },
        )

        lateinit var btnImageSplit: TextView
        btnImageSplit = CaptureUi.chip(
            activity = this,
            text = "拍小票拆单",
            textColor = CaptureUi.brand(uiCtx),
            bgColor = CaptureUi.brandSoft(uiCtx),
            strokeColor = CaptureUi.brandBorder(uiCtx),
        ) {
            val amountCents = item.amountCents ?: 0L
            val billType = item.billType ?: LocalBillType.TYPE_EXPENSE
            if (amountCents <= 0L) {
                toast("金额缺失，无法拆单")
                return@chip
            }
            if (billType != LocalBillType.TYPE_EXPENSE && billType != LocalBillType.TYPE_INCOME) {
                toast("图片拆单只支持普通支出/收入")
                return@chip
            }

            if (!splitRequested) {
                applySplitRequested(true)
            } else {
                splitRequested = true
                categoryChip.visibility = View.GONE
                btnQuickRecord?.visibility = View.GONE
                splitWorkArea.visibility = View.VISIBLE
            }

            skipNextResumeLoad = true
            ImagePickerActivity.launch(
                context = this@PendingListActivity,
                maxItems = 5,
                onPicked = { uris ->
                    scope.launch {
                        btnImageSplit.isEnabled = false
                        btnImageSplit.text = "⏳ 识图中…"
                        splitSummaryText.text = "AI 正在识别小票并拆分条目，请稍候…"
                        try {
                            val preview = bridge.previewImageSplitMulti(
                                captureId = item.id,
                                totalCents = amountCents,
                                billType = billType,
                                imageUris = uris,
                            )
                            if (preview.ok) {
                                splitSubItems.clear()
                                val newItems = preview.items
                                if (newItems.isEmpty()) {
                                    toast("未能从图片识别出明细条目")
                                    renderSubItems()
                                } else {
                                    for (sub in newItems) {
                                        splitSubItems.add(sub)
                                        renderSubItems()
                                        delay(120L)
                                    }
                                    toast("已拆分为 ${newItems.size} 笔明细")
                                }
                            } else {
                                showSplitError(preview.error, preview.message)
                                renderSubItems()
                            }
                        } finally {
                            btnImageSplit.isEnabled = true
                            btnImageSplit.text = "拍小票拆单"
                        }
                    }
                },
                onCancelled = {
                    toast("已取消选图，待记仍保留")
                },
            )
        }
        splitActionsRow.addView(
            btnImageSplit,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(6) },
        )
        fun addEmptySplitRow() {
            val currentSum = splitSubItems.sumOf { it.amountCents }
            val total = item.amountCents ?: 0L
            val rem = (total - currentSum).coerceAtLeast(0L)
            splitSubItems.add(
                CaptureBridgeClient.SplitItem(
                    name = "明细 ${splitSubItems.size + 1}",
                    amountCents = if (rem > 0L) rem else 100L,
                    categoryName = item.categoryName,
                )
            )
            renderSubItems()
        }

        splitActionsRow.addView(
            CaptureUi.chip(
                activity = this,
                text = "+ 加一行",
                textColor = CaptureUi.textSecondary(uiCtx),
                bgColor = CaptureUi.bgSubtle(uiCtx),
                strokeColor = CaptureUi.border(uiCtx),
            ) { addEmptySplitRow() },
        )

        // 第四行：操作栏（直接入账 / 拆分入账 / 悬浮窗改 / 不计）
        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, 0)
        }
        val isInitialEmptySplit = splitRequested && splitSubItems.isEmpty()
        val btnPrimary = CaptureUi.button(
            activity = this,
            text = if (splitRequested) {
                if (splitSubItems.isEmpty()) "拆分入账 (0)" else "确认拆分入账 (${splitSubItems.size}笔)"
            } else {
                "直接入账"
            },
            textColor = if (isInitialEmptySplit) CaptureUi.textMuted(uiCtx) else CaptureUi.onBrand(uiCtx),
            bgColor = if (isInitialEmptySplit) CaptureUi.bgSubtle(uiCtx) else CaptureUi.brand(uiCtx),
            strokeColor = if (isInitialEmptySplit) CaptureUi.border(uiCtx) else Color.TRANSPARENT,
            radiusDp = 10,
            paddingV = 8,
            textSizeSp = 13f,
        ) {
            val draftNote = noteInput.text?.toString()?.trim().orEmpty()
            val draft = item.copy(
                note = draftNote.ifBlank { item.note },
                categoryName = currentCategory ?: item.categoryName,
                // 账户 chip 是本地选择，落库是异步的；入账必须用当前选择，否则会一直用渲染时的旧资产。
                assetName = currentAsset,
                splitRequested = splitRequested,
                // 账本 chip 是本地选择，可能还没等到 load() 刷新 Snapshot；入账必须用当前选择。
                bookName = currentBook,
            )
            if (splitRequested) {
                if (splitSubItems.isEmpty()) {
                    toast("还没有明细，请先点上方「按备注拆单」或「+」添加")
                    if (draftNote.isBlank()) {
                        noteInput.requestFocus()
                    }
                    return@button
                } else {
                    val total = item.amountCents ?: 0L
                    val currentSum = splitSubItems.sumOf { it.amountCents }
                    val diff = total - currentSum
                    if (diff < 0L) {
                        toast("拆分明细合计超出付款金额 ¥${String.format(Locale.CHINA, "%.2f", -diff / 100.0)}，请检查")
                        return@button
                    }
                    if (diff > 0L) {
                        softDialog()
                            .setTitle("拆分金额未配平")
                            .setMessage("明细合计还差 ¥${String.format(Locale.CHINA, "%.2f", diff / 100.0)}，是否自动补齐一条差额调整项后入账？")
                            .setPositiveButton("补齐并入账") { _, _ ->
                                splitSubItems.add(
                                    CaptureBridgeClient.SplitItem(
                                        name = "差额调整",
                                        amountCents = diff,
                                        categoryName = "其他",
                                        inferred = true,
                                    )
                                )
                                scope.launch { performGroupImport(draft, splitSubItems) }
                            }
                            .setNegativeButton("继续修改", null)
                            .show()
                        return@button
                    }
                    scope.launch { performGroupImport(draft, splitSubItems) }
                }
            } else {
                directImport(draft)
            }
        }
        primaryButton = btnPrimary
        btnPrimary.isEnabled = !isInitialEmptySplit

        btnQuickRecord = CaptureUi.button(
            activity = this,
            text = "在悬浮窗里改",
            textColor = CaptureUi.textSecondary(uiCtx),
            bgColor = CaptureUi.bgSubtle(uiCtx),
            strokeColor = CaptureUi.border(uiCtx),
            radiusDp = 10,
            paddingV = 8,
            textSizeSp = 13f,
        ) {
            val draftNote = noteInput.text?.toString()?.trim().orEmpty()
            openQuickRecord(
                item.copy(
                    note = draftNote.ifBlank { item.note },
                    categoryName = currentCategory ?: item.categoryName,
                    assetName = currentAsset,
                    bookName = currentBook,
                )
            )
        }.apply {
            visibility = if (splitRequested) View.GONE else View.VISIBLE
        }

        // 备注下的复选框展开/收起工作区（勾选状态与 splitRequested 单一来源）。
        splitCheckBox?.setOnCheckedChangeListener { _, checked ->
            if (checked != splitRequested) applySplitRequested(checked)
        }
        if (splitRequested) {
            renderSubItems()
        }
        actionRow.addView(
            btnPrimary,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.2f).apply { marginEnd = dp(8) },
        )
        actionRow.addView(
            btnQuickRecord,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) },
        )
        actionRow.addView(
            CaptureUi.button(
                activity = this,
                text = "跳过",
                textColor = CaptureUi.textMuted(uiCtx),
                bgColor = CaptureUi.bgSubtle(uiCtx),
                radiusDp = 10,
                paddingH = 12,
                paddingV = 8,
                textSizeSp = 12.5f,
                bold = false,
            ) { ignore(item) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        card.addView(actionRow)

        return card
    }

    private fun showMergedDetailsDialog(item: PaymentCapture) {
        val app = CaptureApp.from(this)
        scope.launch {
            val children = withContext(Dispatchers.IO) {
                app.repository.listMergedChildren(item.id)
            }
            val container = LinearLayout(this@PendingListActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(20), dp(16), dp(20), dp(16))
            }

            val descTv = TextView(this@PendingListActivity).apply {
                text = "此账单由多个渠道的记录自动合并而成：\n金额：¥${formatAmount(item.amountCents)}\n合并渠道：${item.channel ?: "多渠道"}"
                textSize = 13.5f
                setTextColor(CaptureUi.textSecondary(uiCtx))
            }
            container.addView(descTv)

            val divider = View(this@PendingListActivity).apply {
                setBackgroundColor(CaptureUi.border(uiCtx))
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply {
                    topMargin = dp(12)
                    bottomMargin = dp(12)
                }
            }
            container.addView(divider)

            val mainHeader = TextView(this@PendingListActivity).apply {
                text = "【主账单记录】"
                textSize = 13f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(CaptureUi.textPrimary(uiCtx))
            }
            container.addView(mainHeader)

            val mainDetail = TextView(this@PendingListActivity).apply {
                text = "来源: ${sourceLabel(item.source)} · 商户: ${item.merchant ?: "未知"} · 资产: ${item.assetName ?: item.paymentMethodRaw ?: "未分配"}\n时间: ${rowTimeFormat.format(Date(item.paidAt))}"
                textSize = 12.5f
                setTextColor(CaptureUi.textMuted(uiCtx))
                setPadding(0, dp(4), 0, dp(12))
            }
            container.addView(mainDetail)

            if (children.isEmpty()) {
                val emptyTv = TextView(this@PendingListActivity).apply {
                    text = "（未查到子记录明细，可能由同渠道并发重发合并）"
                    textSize = 12.5f
                    setTextColor(CaptureUi.textMuted(uiCtx))
                }
                container.addView(emptyTv)
            } else {
                val subHeader = TextView(this@PendingListActivity).apply {
                    text = "【已合并的子记录 (${children.size}笔)】"
                    textSize = 13f
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(CaptureUi.textPrimary(uiCtx))
                }
                container.addView(subHeader)

                for (child in children) {
                    val childRow = LinearLayout(this@PendingListActivity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        background = CaptureUi.roundedBg(CaptureUi.bgSubtle(uiCtx), dp(8))
                        setPadding(dp(10), dp(8), dp(10), dp(8))
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        ).apply { topMargin = dp(6) }
                    }

                    val infoCol = LinearLayout(this@PendingListActivity).apply {
                        orientation = LinearLayout.VERTICAL
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    }
                    val childChan = child.channel ?: sourceLabel(child.source)
                    infoCol.addView(TextView(this@PendingListActivity).apply {
                        text = "渠道: $childChan · ${child.merchant ?: "无商户"}"
                        textSize = 13f
                        setTypeface(typeface, Typeface.BOLD)
                        setTextColor(CaptureUi.textPrimary(uiCtx))
                    })
                    infoCol.addView(TextView(this@PendingListActivity).apply {
                        text = "时间: ${rowTimeFormat.format(Date(child.paidAt))}"
                        textSize = 11.5f
                        setTextColor(CaptureUi.textMuted(uiCtx))
                    })
                    childRow.addView(infoCol)

                    val unmergeBtn = CaptureUi.chip(
                        activity = this@PendingListActivity,
                        text = "解除合并",
                        textColor = CaptureUi.danger(uiCtx),
                        bgColor = CaptureUi.dangerSoft(uiCtx),
                        strokeColor = CaptureUi.dangerBorder(uiCtx),
                    ) {
                        scope.launch {
                            val ok = withContext(Dispatchers.IO) {
                                app.repository.unmerge(child.id)
                            }
                            if (ok) {
                                toast("已解除合并，该记录已恢复到待记")
                                load()
                            }
                        }
                    }
                    childRow.addView(unmergeBtn)

                    container.addView(childRow)
                }
            }

            val scroll = ScrollView(this@PendingListActivity).apply {
                addView(container)
            }

            AlertDialog.Builder(this@PendingListActivity)
                .setTitle("多渠道合并详情")
                .setView(scroll)
                .setPositiveButton("知道了", null)
                .show()
        }
    }

    /**
     * 待记入账/展示用的账本。
     *
     * 还款优先默认账本（用户正在看别的账本也一样），其他类型跟当前选中；
     * 用户手动改过 [PaymentCapture.bookName] 时两种都优先用用户的选择。
     */
    private fun resolveCaptureBook(
        item: PaymentCapture,
        ctx: com.taostudio.tapaccounting.capture.contract.AccountingContext? =
            latestSnapshot?.accountingContext,
    ): String = com.taostudio.tapaccounting.BookAccountManager.resolveImportBook(
        this,
        item.bookName,
        ctx?.books?.map { it.name },
        preferDefaultBook = CaptureTypeRules.isRepayment(item.billType, item.subType),
    )

    private fun showBookPicker(
        item: PaymentCapture,
        ctx: AccountingContext?,
        onResult: ((String) -> Unit)? = null,
    ) {
        val bookNames = ctx?.books?.map { it.name }?.filter { it.isNotBlank() }.orEmpty()
        val availableBooks = (if (bookNames.isNotEmpty()) bookNames
        else com.taostudio.tapaccounting.BookAccountManager.getBookAccounts(this))
            .filter { it != com.taostudio.tapaccounting.BookAccountManager.ALL_BOOK }
        val currentBook = resolveCaptureBook(item, ctx)

        OverlayDialogs.showBookPickerDialog(
            ctx = this,
            books = availableBooks,
            currentBook = currentBook,
        ) { chosenBook ->
            onResult?.invoke(chosenBook)
            updatePendingBook(item.id, chosenBook)
            scope.launch {
                withContext(Dispatchers.IO) {
                    CaptureApp.from(this@PendingListActivity).repository
                        .updateBookName(item.id, chosenBook)
                }
            }
        }
    }

    private fun showAssetPicker(
        item: PaymentCapture,
        ctx: AccountingContext? = null,
        onPicked: ((String) -> Unit)? = null,
    ) {
        val rawChannel = item.paymentMethodRaw?.trim().orEmpty()
        OverlayDialogs.showGridAssetPicker(
            ctx = this,
            currentSelectionText = item.assetName.orEmpty(),
            title = "选择对应账户资产",
            allowClear = true,
        ) { chosenAsset ->
            scope.launch {
                withContext(Dispatchers.IO) {
                    CaptureApp.from(this@PendingListActivity).repository.updateDraft(
                        context = this@PendingListActivity,
                        id = item.id,
                        note = item.note,
                        assetName = chosenAsset,
                        categoryName = item.categoryName,
                        rememberAssetMapping = rawChannel.isNotEmpty() && chosenAsset.isNotBlank(),
                    )
                }
                updatePendingAsset(
                    itemId = item.id,
                    assetName = chosenAsset,
                    rawChannel = rawChannel,
                    isRefund = CaptureTypeRules.isRefundLike(item.subType, item.needsRefundLink),
                )
                applyPendingAssetUpdate(item.id, chosenAsset.takeIf { it.isNotBlank() })
                onPicked?.invoke(chosenAsset)
            }
        }
    }

    private fun showCategoryPicker(
        item: PaymentCapture,
        ctx: AccountingContext? = null,
        title: String = "选择账单分类",
        onResult: ((String?) -> Unit)? = null,
    ) {
        val isIncome = item.billType == LocalBillType.TYPE_INCOME
        val isRefund = item.subType == LocalBillType.SUBTYPE_REFUND || item.needsRefundLink
        val pickerType = if (isIncome || isRefund) Prefs.TYPE_INCOME else Prefs.TYPE_EXPENSE
        val allowClear = item.status != CaptureStatus.RECORDED && onResult == null

        OverlayDialogs.showGridCategoryPicker(
            ctx = this,
            currentSelectionText = item.categoryName.orEmpty(),
            type = pickerType,
            allowClear = allowClear,
            title = title,
            onCancel = { onResult?.invoke(null) },
        ) { chosenCat ->
            if (onResult == null) {
                scope.launch {
                    withContext(Dispatchers.IO) {
                        CaptureApp.from(this@PendingListActivity).repository.updateDraft(
                            context = this@PendingListActivity,
                            id = item.id,
                            note = item.note,
                            assetName = item.assetName,
                            categoryName = chosenCat,
                            categorySource = CategorySource.MANUAL,
                        )
                    }
                    updatePendingCategory(item.id, chosenCat, CategorySource.MANUAL)
                }
            } else {
                scope.launch {
                    val updated = runCatching {
                        withContext(Dispatchers.IO) {
                            CaptureApp.from(this@PendingListActivity).repository.updateDraft(
                                context = this@PendingListActivity,
                                id = item.id,
                                note = item.note,
                                assetName = item.assetName,
                                categoryName = chosenCat,
                                categorySource = CategorySource.MANUAL,
                            )
                        }
                    }.getOrNull()
                    if (updated == null) {
                        toast("保存分类失败")
                    } else {
                        updatePendingCategory(item.id, chosenCat, CategorySource.MANUAL)
                    }
                    onResult.invoke(if (updated != null) chosenCat else null)
                }
            }
        }
    }

    private fun showRefundSourcePicker(item: PaymentCapture) {
        // 全账本近 180 天选择器；选中后账本跟随原支出账单，用户可在账本 chip 再改。
        val alreadyLinked = (item.refundSourceBillId ?: 0L) > 0L
        val currentBook = item.bookName?.takeIf { it.isNotBlank() }.orEmpty()
        OverlayDialogs.showRefundBillPickerDialog(
            ctx = this,
            afterTimeMillis = System.currentTimeMillis() - 180L * 24 * 60 * 60 * 1000,
            showUnlink = alreadyLinked,
            onConfirm = { bill ->
                scope.launch {
                    val targetBook = com.taostudio.tapaccounting.BookAccountManager.resolveWritableBook(
                        this@PendingListActivity, bill.bookName
                    )
                    withContext(Dispatchers.IO) {
                        val repo = CaptureApp.from(this@PendingListActivity).repository
                        if (item.subType != LocalBillType.SUBTYPE_REFUND && !item.needsRefundLink) {
                            repo.markAsRefund(item.id, bill, targetBook)
                        } else {
                            repo.updateRefundSourceBillId(item.id, bill.id)
                            repo.updateBookName(item.id, targetBook)
                        }
                    }
                    if (targetBook != currentBook) {
                        toast(getString(R.string.refund_book_switched_fmt, targetBook))
                    }
                    toast("已关联：${bill.categoryName.ifBlank { "支出" }}")
                    load()
                }
            },
            onUnlink = {
                scope.launch {
                    withContext(Dispatchers.IO) {
                        CaptureApp.from(this@PendingListActivity).repository
                            .unlinkRefundSource(item.id)
                    }
                    toast("已取消关联")
                    load()
                }
            },
        )
    }

    private fun showToAssetPicker(
        item: PaymentCapture,
        onPicked: ((String) -> Unit)? = null,
    ) {
        OverlayDialogs.showGridAssetPicker(
            ctx = this,
            currentSelectionText = item.toAssetName.orEmpty(),
            title = "选择转入账户",
            allowClear = true,
        ) { chosenAsset ->
            scope.launch {
                val correction = resolveTransferCorrection(item, chosenAsset)
                withContext(Dispatchers.IO) {
                    val repository = CaptureApp.from(this@PendingListActivity).repository
                    repository.updateToAssetName(item.id, chosenAsset)
                    if (correction != null) {
                        repository.updateBillTypeAndSubType(item.id, correction.first, correction.second)
                    }
                }
                if (correction != null) {
                    latestSnapshot?.let { snapshot ->
                        val updatedItems = snapshot.pendingItems.map { pending ->
                            if (pending.id == item.id) {
                                pending.copy(
                                    billType = correction.first,
                                    subType = correction.second,
                                    toAssetName = chosenAsset.takeIf { it.isNotBlank() },
                                )
                            } else {
                                pending
                            }
                        }
                        latestSnapshot = snapshot.copy(pendingItems = updatedItems)
                    }
                    toast(if (correction.second == LocalBillType.SUBTYPE_REPAYMENT) "已按还款处理" else "已按转账处理")
                } else {
                    toast(if (chosenAsset.isBlank()) "已清除转入账户" else "转入账户：$chosenAsset")
                }
                if (onPicked != null) onPicked(chosenAsset) else load()
            }
        }
    }

    /**
     * 按转入资产的 `assetCategory` 决定转账/还款（返回 `(billType, subType)`）。
     * ctx 为 null 或资产查不到时返回 null（不猜，保持原样）。
     */
    private fun resolveTransferCorrection(item: PaymentCapture, chosenAsset: String): Pair<Int, Int>? {
        if (chosenAsset.isBlank()) return null
        if (!CaptureTypeRules.isTransferLike(item.billType, item.subType)) return null
        val assets = latestSnapshot?.accountingContext?.assets ?: return null
        val target = assets.firstOrNull { it.name.trim() == chosenAsset.trim() } ?: return null
        val mapped = if (target.assetCategory == "CREDIT_CARD") {
            LocalBillType.TYPE_TRANSFER to LocalBillType.SUBTYPE_REPAYMENT
        } else {
            LocalBillType.TYPE_TRANSFER to LocalBillType.SUBTYPE_NORMAL
        }
        return if (item.billType == mapped.first && item.subType == mapped.second) null else mapped
    }

    /**
     * 转账确认面板统一入口：选转入账户回来重新弹面板核对，不直接入账。
     * 面板 ID 以 updated 为准，保证待记卡和其他入口看到同一个转入值。
     */
    private fun showTransferConfirmSheet(
        item: PaymentCapture,
        asNormalIncome: Boolean = false,
        skipDuplicateConfirm: Boolean = false,
        skipInvestmentConfirm: Boolean = false,
    ) {
        TransferConfirmSheet.show(
            context = this,
            item = item,
            onConfirm = {
                directImport(
                    item,
                    asNormalIncome = asNormalIncome,
                    skipTransferConfirm = true,
                    skipDuplicateConfirm = skipDuplicateConfirm,
                    skipInvestmentConfirm = skipInvestmentConfirm,
                )
            },
            onPickToAsset = {
                showToAssetPicker(item) { chosen ->
                    if (chosen.isNotBlank()) {
                        val updated = correctedImportItem(item.copy(toAssetName = chosen))
                        showTransferConfirmSheet(
                            item = updated,
                            asNormalIncome = asNormalIncome,
                            skipDuplicateConfirm = skipDuplicateConfirm,
                            skipInvestmentConfirm = skipInvestmentConfirm,
                        )
                    }
                }
            },
            onPickBook = {
                showBookPicker(item, latestSnapshot?.accountingContext) { chosen ->
                    if (chosen.isNotBlank()) {
                        showTransferConfirmSheet(
                            item = item.copy(bookName = chosen),
                            asNormalIncome = asNormalIncome,
                            skipDuplicateConfirm = skipDuplicateConfirm,
                            skipInvestmentConfirm = skipInvestmentConfirm,
                        )
                    }
                }
            },
            bookName = resolveCaptureBook(item),
        )
    }

    private fun findNoteInput(root: View?): EditText? {
        if (root == null) return null
        if (root is EditText) return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                val found = findNoteInput(root.getChildAt(i))
                if (found != null) return found
            }
        }
        return null
    }

    private fun focusPendingNote(itemId: String) {
        val card = pendingCardViews[itemId] ?: return
        val scroll = bodyFrame.getChildAt(0) as? ScrollView
        if (scroll != null) {
            scroll.post {
                card.requestFocus()
                val input = findNoteInput(card) ?: return@post
                input.requestFocus()
                input.setSelection(input.text?.length ?: 0)
            }
        } else {
            val input = findNoteInput(card) ?: return
            input.requestFocus()
            input.setSelection(input.text?.length ?: 0)
        }
    }

    /** P1-5/P2-5 批量结果「去卡片检查」入口：滚动到指定待记卡片。 */
    private fun scrollToCard(itemId: String) {
        val card = pendingCardViews[itemId] ?: run {
            toast("该笔已不在待记列表")
            return
        }
        val scroll = bodyFrame.getChildAt(0) as? ScrollView
        if (scroll != null) {
            scroll.post { scroll.smoothScrollTo(0, card.top) }
        }
    }

    // ── P0-7 拆分草稿持久化（进程重建可按 captureId 恢复）──
    // 复用已有的 capture_plugin_prefs（与 CapturePrefs 同文件），只加 split_drafts_v1 键；
    // 不新增 DB 字段/迁移（见报告风险），至少覆盖 Activity 重建与进程被杀场景。
    private fun splitPrefs() =
        applicationContext.getSharedPreferences("capture_plugin_prefs", MODE_PRIVATE)

    private fun persistSplitDraft(captureId: String) {
        val items = splitDrafts[captureId]
        val prefs = splitPrefs()
        if (items.isNullOrEmpty()) {
            prefs.edit().remove("split_draft_$captureId").apply()
            return
        }
        val arr = JSONArray()
        items.forEach { sub ->
            arr.put(
                JSONObject().apply {
                    put("name", sub.name)
                    put("amountCents", sub.amountCents)
                    put("categoryName", sub.categoryName ?: "")
                    put("inferred", sub.inferred)
                },
            )
        }
        prefs.edit().putString("split_draft_$captureId", arr.toString()).apply()
    }

    private fun persistAllSplitDrafts() {
        splitDrafts.keys.toList().forEach { persistSplitDraft(it) }
    }

    private fun loadPersistedSplitDraft(captureId: String): MutableList<CaptureBridgeClient.SplitItem> {
        val raw = splitPrefs().getString("split_draft_$captureId", null) ?: return mutableListOf()
        return runCatching {
            val arr = JSONArray(raw)
            mutableListOf<CaptureBridgeClient.SplitItem>().apply {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    add(
                        CaptureBridgeClient.SplitItem(
                            name = obj.optString("name"),
                            amountCents = obj.optLong("amountCents", 0L),
                            categoryName = obj.optString("categoryName").takeIf { it.isNotBlank() },
                            inferred = obj.optBoolean("inferred", false),
                        ),
                    )
                }
            }
        }.getOrElse { mutableListOf() }
    }

    private fun clearPersistedSplitDraft(captureId: String) {
        splitPrefs().edit().remove("split_draft_$captureId").apply()
    }

    /** 转为普通收入：不再二次确认、不弹分类器，直接转换后聚焦备注走备注链路（P1-4/P2-3 同口径）。 */
    private fun refreshSinglePendingCard(updated: PaymentCapture) {
        val snapshot = latestSnapshot ?: run {
            load()
            return
        }
        latestSnapshot = snapshot.copy(
            pendingItems = snapshot.pendingItems.map { if (it.id == updated.id) updated else it },
        )
        val container = inboxContainer
        val oldCard = pendingCardViews[updated.id]
        if (container == null || oldCard == null || oldCard.parent !== container || currentTab != 0) {
            load()
            return
        }
        val index = container.indexOfChild(oldCard)
        val newCard = buildCaptureCard(updated, snapshot.accountingContext)
        pendingCardViews[updated.id] = newCard
        container.removeView(oldCard)
        container.addView(newCard, index.coerceAtMost(container.childCount))
        refreshSummaryHeroCard()
    }

    private fun convertRefundToNormalIncome(item: PaymentCapture) {
        // 点一下直接转换：repository 已写 billType=收入、subType=普通、needsRefundLink=false、refundSourceBillId=null。
        scope.launch {
            val updated = withContext(Dispatchers.IO) {
                CaptureApp.from(this@PendingListActivity).repository
                    .markAsNormalIncome(item.id)
            } ?: return@launch
            toast("已转普通收入，可以输入备注智能分类")
            refreshSinglePendingCard(updated)
            // 刷新后聚焦备注框，不打开分类选择器；之后打字走备注→规则→AI 链路，点直接入账才入账。
            focusPendingNote(updated.id)
            CaptureNotifier.refreshAll(this@PendingListActivity)
        }
    }

    // ════════════════════════════════════════════════════════
    //  批量一键入账
    // ════════════════════════════════════════════════════════

    /**
     * 批量入账前防护：扫描待入账列表，若存在未指定资产的条目，弹出友好的确认对话框。
     */
    private fun confirmAndBatchImport(
        readyItems: List<PaymentCapture>,
        missingItems: List<PaymentCapture>,
    ) {
        val assetFeatureEnabled = latestSnapshot?.accountingContext?.assetFeatureEnabled != false
        val unmappedAssetItems = readyItems.filter { item ->
            val isLinkedRefund = CaptureTypeRules.isRefundLike(item.subType, item.needsRefundLink) &&
                (item.refundSourceBillId ?: 0L) > 0L
            !isLinkedRefund && (item.assetName ?: item.paymentMethodRaw).isNullOrBlank()
        }
        if (unmappedAssetItems.isNotEmpty()) {
            val readyWithAsset = readyItems.filterNot { it.id in unmappedAssetItems.map { u -> u.id }.toSet() }
            val builder = AlertDialog.Builder(this)
                .setTitle("部分待记未绑定账户")
                .setMessage(
                    if (assetFeatureEnabled) {
                        "待入账记录中有 ${unmappedAssetItems.size} 笔尚未指定账户资产。\n开启资产功能时需绑定账户后再入账，请先去绑定。"
                    } else {
                        "待入账记录中有 ${unmappedAssetItems.size} 笔尚未指定账户资产。\n点「仍然入账」会以空账户记账（账户为空），建议先去绑定。"
                    }
                )
                .setPositiveButton("去绑定") { _, _ ->
                    val first = unmappedAssetItems.first()
                    val targetCard = pendingCardViews[first.id]
                    val scroll = bodyFrame.getChildAt(0) as? ScrollView
                    if (targetCard != null && scroll != null) {
                        scroll.post {
                            scroll.smoothScrollTo(0, targetCard.top)
                        }
                    }
                    showAssetPicker(first)
                }
                .setNeutralButton("取消", null)
            if (!assetFeatureEnabled) {
                builder.setNegativeButton("仍然入账") { _, _ ->
                    batchImportWithMissing(readyItems, missingItems)
                }
            } else if (readyWithAsset.isNotEmpty() || missingItems.isNotEmpty()) {
                builder.setNegativeButton("仅入账已绑定 (${readyWithAsset.size}笔)") { _, _ ->
                    batchImportWithMissing(readyWithAsset, missingItems)
                }
            }
            builder.show()
        } else {
            batchImportWithMissing(readyItems, missingItems)
        }
    }

    /**
     * 一键入账：
     * 1. 有备注、缺分类的先自动跑一次 AI；
     * 2. 没备注、缺分类的不弹窗，留在待记并用 Toast 汇总；
     * 3. 有备注但 AI 仍分不出的，才弹“逐笔补分类”。
     */
    /**
     * Hero 卡的「AI 统一归类」次按钮：只给有备注、还没分类的待记补一次 AI，
     * 不改金额/账户，也不入账；结果直接写回分类 chip 并刷新列表。
     */
    private fun classifyPendingWithAi() {
        if (isAiBusy) return
        val items = latestSnapshot?.pendingItems.orEmpty()
        val targets = items.filter {
            !it.splitRequested &&
                !it.note.isNullOrBlank() &&
                it.categoryName.isNullOrBlank() &&
                !CaptureTypeRules.isTransferLike(it.billType, it.subType) &&
                !it.isRefundCapture()
        }
        if (targets.isEmpty()) {
            toast("没有需要 AI 归类的待记")
            return
        }
        if (Prefs.getAiKey(this).isBlank()) {
            toast("请先在敲敲记账中配置 AI API Key")
            return
        }
        isAiBusy = true
        updateSummaryImportButton()
        scope.launch {
            try {
                val outcome = withContext(Dispatchers.IO) {
                    bridge.classifyNotes(
                        targets.map { item ->
                            CaptureBridgeClient.NoteClassifyInput(
                                captureId = item.id,
                                note = item.note,
                                billType = item.billType,
                            )
                        }
                    )
                }
                if (!outcome.ok) {
                    toast("AI 归类失败，请稍后重试")
                    return@launch
                }
                var applied = 0
                withContext(Dispatchers.IO) {
                    val repo = CaptureApp.from(this@PendingListActivity).repository
                    for (item in targets) {
                        val category = outcome.categories[item.id]?.takeIf { it.isNotBlank() } ?: continue
                        val latest = repo.findById(item.id) ?: continue
                        if (latest.note?.trim() != item.note?.trim()) continue
                        if (!latest.categoryName.isNullOrBlank()) continue
                        val updated = repo.updateDraft(
                            context = this@PendingListActivity,
                            id = latest.id,
                            note = latest.note,
                            assetName = latest.assetName,
                            categoryName = category,
                            categorySource = CategorySource.AI,
                        ) ?: continue
                        if (updated.categoryName.isNullOrBlank()) continue
                        applied++
                    }
                }
                toast(if (applied > 0) "AI 已归类 $applied 笔" else "AI 没给出更合适的分类")
                load()
            } finally {
                isAiBusy = false
                updateSummaryImportButton()
            }
        }
    }

    private fun batchImportWithMissing(
        readyItems: List<PaymentCapture>,
        missingItems: List<PaymentCapture>,
    ) {
        if (isAiBusy) return
        isAiBusy = true
        updateSummaryImportButton()
        scope.launch {
            var noNoteSkipped: List<PaymentCapture> = emptyList()
            var noteMissingForPrompt: List<PaymentCapture> = emptyList()
            try {
                noteSaveJobs.values.forEach { it.join() }
                val repo = CaptureApp.from(this@PendingListActivity).repository
                val requestedIds = (readyItems + missingItems).map { it.id }.distinct()
                var freshItems = withContext(Dispatchers.IO) {
                    requestedIds.mapNotNull { repo.findById(it) }
                }

                // 一键入账前兜底：只给“有备注、还没分类”的条目补一次 AI。
                val aiTargets = freshItems.filter {
                    !it.splitRequested &&
                        !it.note.isNullOrBlank() &&
                        it.categoryName.isNullOrBlank() &&
                        !CaptureTypeRules.isTransferLike(it.billType, it.subType) &&
                        !it.isRefundCapture()
                }
                if (aiTargets.isNotEmpty() && Prefs.getAiKey(this@PendingListActivity).isNotBlank()) {
                    val outcome = withContext(Dispatchers.IO) {
                        bridge.classifyNotes(
                            aiTargets.map { item ->
                                CaptureBridgeClient.NoteClassifyInput(
                                    captureId = item.id,
                                    note = item.note,
                                    billType = item.billType,
                                )
                            }
                        )
                    }
                    if (outcome.ok) {
                        val updates = mutableMapOf<String, Pair<String?, String?>>()
                        withContext(Dispatchers.IO) {
                            for (item in aiTargets) {
                                val category = outcome.categories[item.id]
                                    ?.takeIf { it.isNotBlank() } ?: continue
                                val latest = repo.findById(item.id) ?: continue
                                if (latest.note?.trim() != item.note?.trim()) continue
                                if (!latest.categoryName.isNullOrBlank()) continue
                                val updated = repo.updateDraft(
                                    context = this@PendingListActivity,
                                    id = latest.id,
                                    note = latest.note,
                                    assetName = latest.assetName,
                                    categoryName = category,
                                    categorySource = CategorySource.AI,
                                ) ?: continue
                                updates[latest.id] = updated.categoryName to CategorySource.AI
                            }
                        }
                        if (updates.isNotEmpty()) {
                            applyPendingCategoryUpdates(updates)
                            freshItems = withContext(Dispatchers.IO) {
                                requestedIds.mapNotNull { repo.findById(it) }
                            }
                        }
                    }
                }

                val freshPlan = currentPlan(freshItems)
                val freshReady = freshPlan.ready
                val unlinkedRefunds = freshPlan.unlinkedRefunds
                val allMissing = freshPlan.missingCategory
                noNoteSkipped = allMissing.filter { it.note.isNullOrBlank() }
                noteMissingForPrompt = allMissing.filter { !it.note.isNullOrBlank() }
                val transfersIncompleteList = freshPlan.transfersIncomplete
                val transfersReadyList = freshPlan.transfersReady
                val possibleDuplicatesList = freshPlan.possibleDuplicates
                val splitSkippedList = freshPlan.splits
                val blockedList = freshPlan.blocked

                if (freshReady.isNotEmpty()) {
                    val bills = freshReady.map { item ->
                        val normalized = CaptureTypeRules.normalizeType(item.billType, item.subType)
                            ?: (LocalBillType.TYPE_EXPENSE to LocalBillType.SUBTYPE_NORMAL)
                        ImportBill(
                            captureId = item.id,
                            type = normalized.first,
                            subType = normalized.second,
                            needsRefundLink = item.needsRefundLink,
                            amountCents = item.amountCents ?: 0L,
                            feeCents = com.taostudio.tapaccounting.capture.parse.AutoAccountingRuleEngine.extractFeeCents(item),
                            currency = item.currency,
                            paidAt = item.paidAt,
                            assetName = item.assetName ?: item.paymentMethodRaw,
                            toAssetName = item.toAssetName,
                            categoryName = item.categoryName,
                            remarks = item.note?.takeIf { it.isNotBlank() }.orEmpty(),
                            note = item.note,
                            bookName = resolveCaptureBook(item),
                            relatedBillId = item.refundSourceBillId,
                            excludeFromStats = item.excludeFromStats,
                        )
                    }
                    val result = CaptureInboxEvents.suppressing {
                        bridge.importBills(bills, UUID.randomUUID().toString())
                    }
                    if (result == null) {
                        toast("暂时无法写入账单，已保留在待记")
                        showBatchResultPanel(
                            importedItems = emptyList(),
                            failedItems = freshReady.map { it to "bridge_unavailable" },
                            noNoteSkipped = noNoteSkipped,
                            noteMissing = noteMissingForPrompt,
                            unlinkedRefunds = unlinkedRefunds,
                            transfersIncomplete = transfersIncompleteList,
                            transfersReady = transfersReadyList,
                            possibleDuplicates = possibleDuplicatesList,
                            splits = splitSkippedList,
                            blocked = blockedList,
                        )
                    } else {
                        val resultsArr = result.optJSONArray("results")
                        var successCount = 0
                        var firstError: String? = null
                        val successfulIds = mutableSetOf<String>()
                        val errorsById = mutableMapOf<String, String?>()
                        if (resultsArr != null) {
                            for (i in 0 until resultsArr.length()) {
                                val r = resultsArr.optJSONObject(i) ?: continue
                                val cid = r.optString("captureId")
                                val st = r.optString("status")
                                if (st == ImportItemStatus.CREATED || st == ImportItemStatus.DUPLICATE) {
                                    successfulIds.add(cid)
                                    // 首次成功才学习；duplicate 不重复学习。
                                    if (st == ImportItemStatus.CREATED) {
                                        RuleLearningManager.schedule(this@PendingListActivity, cid)
                                    }
                                    successCount++
                                } else {
                                    val err = r.optString("error").takeIf { it.isNotBlank() }
                                    if (cid.isNotBlank()) errorsById[cid] = err
                                    if (firstError == null) firstError = err
                                }
                            }
                        }
                        val importedItems = freshReady.filter { it.id in successfulIds }
                        val failedItems = freshReady.filter { it.id !in successfulIds }.map { it to errorsById[it.id] }
                        val emptyAssetImportedCount = importedItems.count {
                            (it.assetName ?: it.paymentMethodRaw).isNullOrBlank()
                        }
                        if (importedItems.isNotEmpty()) {
                            // 状态已由 importBills 统一推进；这里只做局部 UI 更新。
                            latestSnapshot?.let { snap ->
                                val recorded = importedItems.map {
                                    it.copy(status = CaptureStatus.RECORDED)
                                }
                                val newHistory = (recorded + snap.historyItems).take(200)
                                latestSnapshot = snap.copy(
                                    historyItems = newHistory,
                                    historyCount = snap.historyCount + recorded.size,
                                )
                                val newHistoryCount = latestSnapshot?.historyCount ?: 0
                                tabViews.getOrNull(3)?.text = if (newHistoryCount > 0) {
                                    "历史 $newHistoryCount"
                                } else {
                                    "历史"
                                }
                            }
                            removePendingCards(successfulIds)
                            val askEntries = importedItems.map {
                                RuleLearningManager.RuleLearnEntry(
                                    note = it.note.orEmpty(),
                                    categoryName = it.categoryName.orEmpty(),
                                    billType = it.billType ?: 0,
                                )
                            }
                            val showPanel = {
                                showBatchResultPanel(
                                    importedItems = importedItems,
                                    failedItems = failedItems,
                                    noNoteSkipped = noNoteSkipped,
                                    noteMissing = noteMissingForPrompt,
                                    unlinkedRefunds = unlinkedRefunds,
                                    transfersIncomplete = transfersIncompleteList,
                                    transfersReady = transfersReadyList,
                                    possibleDuplicates = possibleDuplicatesList,
                                    splits = splitSkippedList,
                                    blocked = blockedList,
                                    emptyAssetImportedCount = emptyAssetImportedCount,
                                )
                            }
                            val asked = com.taostudio.tapaccounting.logic.RuleAskCoordinator
                                .showIfNeeded(this@PendingListActivity, askEntries, showPanel)
                            if (emptyAssetImportedCount > 0) {
                                toast("已入账 $importedItems 笔，其中 $emptyAssetImportedCount 笔账户为空（空账户）")
                            }
                            if (!asked) showPanel()
                        } else {
                            val failCount = bills.size
                            toast("入账失败 $failCount 笔（${humanizeImportError(firstError)}）")
                            showBatchResultPanel(
                                importedItems = emptyList(),
                                failedItems = failedItems,
                                noNoteSkipped = noNoteSkipped,
                                noteMissing = noteMissingForPrompt,
                                unlinkedRefunds = unlinkedRefunds,
                                transfersIncomplete = transfersIncompleteList,
                                transfersReady = transfersReadyList,
                                possibleDuplicates = possibleDuplicatesList,
                                splits = splitSkippedList,
                                blocked = blockedList,
                            )
                        }
                    }
                } else {
                    val hasSkips = noNoteSkipped.isNotEmpty() || noteMissingForPrompt.isNotEmpty() ||
                        unlinkedRefunds.isNotEmpty() || transfersIncompleteList.isNotEmpty() ||
                        transfersReadyList.isNotEmpty() || possibleDuplicatesList.isNotEmpty() ||
                        splitSkippedList.isNotEmpty() || blockedList.isNotEmpty()
                    if (hasSkips) {
                        showBatchResultPanel(
                            importedItems = emptyList(),
                            failedItems = emptyList(),
                            noNoteSkipped = noNoteSkipped,
                            noteMissing = noteMissingForPrompt,
                            unlinkedRefunds = unlinkedRefunds,
                            transfersIncomplete = transfersIncompleteList,
                            transfersReady = transfersReadyList,
                            possibleDuplicates = possibleDuplicatesList,
                            splits = splitSkippedList,
                            blocked = blockedList,
                        )
                    } else {
                        toast("没有可入账的账单")
                    }
                }
            } catch (t: Throwable) {
                if (t is CancellationException) return@launch
                toast("入账失败：${t.message ?: t.javaClass.simpleName}")
            } finally {
                isAiBusy = false
                updateSummaryImportButton()
                CaptureNotifier.refreshAll(this@PendingListActivity)
            }
        }
    }

    private fun toastNoNoteSkipped(items: List<PaymentCapture>) {
        if (items.isEmpty()) return
        val preview = items.take(3).joinToString("、") { item ->
            buildString {
                append(formatAmount(item.amountCents))
                item.merchant?.takeIf { it.isNotBlank() }?.let { append(" ").append(it.take(8)) }
            }
        }
        val suffix = if (items.size > 3) " 等 ${items.size} 笔" else ""
        toast("${items.size} 笔没备注，未入账：$preview$suffix")
    }

    private fun showBatchResultCard(
        items: List<PaymentCapture>,
        onDismiss: (() -> Unit)? = null,
    ) {
        if (items.isEmpty()) {
            onDismiss?.invoke()
            return
        }
        val message = items.take(10).joinToString("\n") { item ->
            val category = item.categoryName?.takeIf { it.isNotBlank() } ?: "未分类"
            "· ${formatAmount(item.amountCents)}  $category"
        } + if (items.size > 10) "\n… 还有 ${items.size - 10} 笔" else ""
        AlertDialog.Builder(this)
            .setTitle("本次入账 ${items.size} 笔")
            .setMessage(message)
            .setPositiveButton("知道了") { _, _ -> onDismiss?.invoke() }
            .setOnCancelListener { onDismiss?.invoke() }
            .show()
    }

    private data class BatchResultEntry(
        val item: PaymentCapture,
        val statusText: String,
        val isOk: Boolean,
        val fixLabel: String? = null,
        val fixAction: ((PaymentCapture) -> Unit)? = null,
    )

    /**
     * P1-5/P2-5 批量结果面板：逐笔列已入账/跳过原因/去补，不再只有 Toast。
     * 每行按钮点后先关面板再执行补动作（补关联/补转入/补分类/补备注/去卡片检查）。
     */
    private fun showBatchResultPanel(
        importedItems: List<PaymentCapture>,
        failedItems: List<Pair<PaymentCapture, String?>>,
        noNoteSkipped: List<PaymentCapture>,
        noteMissing: List<PaymentCapture>,
        unlinkedRefunds: List<PaymentCapture>,
        transfersIncomplete: List<PaymentCapture>,
        transfersReady: List<PaymentCapture>,
        possibleDuplicates: List<PaymentCapture>,
        splits: List<PaymentCapture>,
        blocked: List<PaymentCapture>,
        emptyAssetImportedCount: Int = 0,
    ) {
        if (importedItems.isEmpty() && failedItems.isEmpty() &&
            noNoteSkipped.isEmpty() && noteMissing.isEmpty() && unlinkedRefunds.isEmpty() &&
            transfersIncomplete.isEmpty() && transfersReady.isEmpty() &&
            possibleDuplicates.isEmpty() && splits.isEmpty() && blocked.isEmpty()
        ) {
            toast("没有可入账的账单")
            return
        }
        val entries = mutableListOf<BatchResultEntry>()
        importedItems.forEach { item ->
            entries.add(BatchResultEntry(item, "✓ 已入账", true))
        }
        failedItems.forEach { (item, err) ->
            entries.add(BatchResultEntry(item, "跳过：入账失败${err?.let { "（${humanizeImportError(it)}）" } ?: ""}", false, "去卡片检查") { scrollToCard(it.id) })
        }
        noNoteSkipped.forEach { item ->
            entries.add(BatchResultEntry(item, "跳过：缺备注", false, "去补备注") { focusPendingNote(it.id) })
        }
        noteMissing.forEach { item ->
            entries.add(BatchResultEntry(item, "跳过：有备注无分类", false, "去补分类") { target ->
                showCategoryPicker(target, latestSnapshot?.accountingContext)
            })
        }
        unlinkedRefunds.forEach { item ->
            entries.add(BatchResultEntry(item, "跳过：退款未关联原账单", false, "逐笔补关联") { showRefundSourcePicker(it) })
        }
        transfersIncomplete.forEach { item ->
            val label = if (item.toAssetName.isNullOrBlank()) "逐笔补转入" else if ((item.assetName ?: item.paymentMethodRaw).isNullOrBlank()) "逐笔补转出" else "去卡片检查"
            entries.add(
                BatchResultEntry(item, "跳过：转账/还款信息不完整", false, label) { target ->
                    when (label) {
                        "逐笔补转入" -> showToAssetPicker(target)
                        "逐笔补转出" -> showAssetPicker(target, latestSnapshot?.accountingContext)
                        else -> scrollToCard(target.id)
                    }
                },
            )
        }
        transfersReady.forEach { item ->
            entries.add(BatchResultEntry(item, "待逐笔确认（转账/还款）", false, "去卡片确认") { scrollToCard(it.id) })
        }
        possibleDuplicates.forEach { item ->
            entries.add(BatchResultEntry(item, "跳过：可能已记", false, "逐笔确认") { scrollToCard(it.id) })
        }
        splits.forEach { item ->
            entries.add(BatchResultEntry(item, "跳过：已勾选拆分", false, "去拆分") { scrollToCard(it.id) })
        }
        blocked.forEach { item ->
            entries.add(BatchResultEntry(item, "跳过：金额/币种异常", false, "去检查") { scrollToCard(it.id) })
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(8))
        }
        // 先声明 dialog 容器，行内按钮点击时先关面板再执行补动作（lambda 延迟执行，dialog 已赋值）。
        var dialogRef: AlertDialog? = null
        if (emptyAssetImportedCount > 0) {
            container.addView(
                TextView(this).apply {
                    text = "其中 $emptyAssetImportedCount 笔账户为空（空账户）"
                    textSize = 12.5f
                    setTextColor(CaptureUi.warning(uiCtx))
                    setPadding(0, 0, 0, dp(8))
                },
            )
        }
        entries.forEach { entry ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(6), 0, dp(6))
            }
            val left = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val item = entry.item
            left.addView(
                TextView(this).apply {
                    text = buildString {
                        append(formatAmount(item.amountCents))
                        item.merchant?.takeIf { it.isNotBlank() }?.let { append(" ").append(it.take(12)) }
                        item.note?.takeIf { it.isNotBlank() }?.let { append("（").append(it.take(12)).append("）") }
                    }
                    textSize = 12.5f
                    setTextColor(CaptureUi.textPrimary(uiCtx))
                },
            )
            left.addView(
                TextView(this).apply {
                    text = entry.statusText
                    textSize = 12f
                    setTextColor(if (entry.isOk) CaptureUi.success(uiCtx) else CaptureUi.warning(uiCtx))
                    setPadding(0, dp(2), 0, 0)
                },
            )
            row.addView(left)
            val fixLabel = entry.fixLabel
            val fixAction = entry.fixAction
            if (fixLabel != null && fixAction != null) {
                row.addView(
                    CaptureUi.chip(
                        activity = this,
                        text = fixLabel,
                        textColor = CaptureUi.brand(uiCtx),
                        bgColor = CaptureUi.brandSoft(uiCtx),
                        strokeColor = CaptureUi.brandBorder(uiCtx),
                    ) {
                        dialogRef?.dismiss()
                        fixAction(item)
                    },
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { marginStart = dp(8) },
                )
            }
            container.addView(row)
        }
        val scroll = ScrollView(this).apply { addView(container) }
        dialogRef = AlertDialog.Builder(this)
            .setTitle("本次批量入账结果")
            .setView(scroll)
            .setPositiveButton("知道了", null)
            .create()
        dialogRef?.show()
    }

    private fun promptMissingCategories(items: List<PaymentCapture>) {
        // 没备注的已经用 Toast 汇总，不再弹窗打扰。
        val targets = items.filter { !it.note.isNullOrBlank() }
        if (targets.isEmpty()) return
        val preview = buildString {
            targets.take(8).forEach { item ->
                append("· ").append(formatAmount(item.amountCents))
                item.merchant?.takeIf { it.isNotBlank() }?.let { append(" ").append(it.take(14)) }
                item.note?.takeIf { it.isNotBlank() }?.let {
                    append("（").append(it.take(14)).append("）")
                }
                append('\n')
            }
            if (targets.size > 8) append("… 还有 ${targets.size - 8} 笔")
        }
        AlertDialog.Builder(this)
            .setTitle("${targets.size} 笔有备注但暂未分出分类")
            .setMessage("以下待记仍保留在列表里，需逐笔补分类：\n\n$preview")
            .setPositiveButton("逐笔补分类") { _, _ ->
                promptMissingCategoryAt(targets, 0, 0)
            }
            .setNegativeButton("稍后", null)
            .show()
    }

    private fun promptMissingCategoryAt(
        items: List<PaymentCapture>,
        index: Int,
        addedCount: Int,
    ) {
        if (index >= items.size) {
            if (addedCount > 0) {
                toast("已补 $addedCount 笔分类，可再次点「全部入账」")
            } else {
                toast("未补分类，缺分类账单仍保留在待记")
            }
            refreshSummaryHeroCard()
            return
        }
        val item = items[index]
        showCategoryPicker(
            item = item,
            ctx = latestSnapshot?.accountingContext,
            title = "补分类 ${index + 1}/${items.size}",
            onResult = { selected ->
                promptMissingCategoryAt(
                    items = items,
                    index = index + 1,
                    addedCount = addedCount + if (selected != null) 1 else 0,
                )
            },
        )
    }

    // ════════════════════════════════════════════════════════
    //  单笔操作与模拟调试
    // ════════════════════════════════════════════════════════

    private fun ignore(item: PaymentCapture) {
        if (!statusUpdateInFlightIds.add(item.id)) return
        splitDrafts.remove(item.id)
        clearPersistedSplitDraft(item.id)
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    CaptureApp.from(this@PendingListActivity).repository
                        .updateStatus(item.id, CaptureStatus.IGNORED, notify = false)
                }
                CaptureInboxEvents.notifyChanged(reloadInbox = false)

                val snapshot = latestSnapshot ?: return@launch
                val ignoredItem = item.copy(status = CaptureStatus.IGNORED)
                val newPending = snapshot.pendingItems.filterNot { it.id == item.id }
                val newIgnored = (listOf(ignoredItem) + snapshot.ignoredItems.filterNot { it.id == item.id })
                    .take(50)
                latestSnapshot = snapshot.copy(pendingItems = newPending, ignoredItems = newIgnored)

                val scrollView = bodyFrame.getChildAt(0) as? ScrollView
                val scroll = scrollView?.scrollY ?: 0
                var removedAbove = 0
                pendingCardViews.remove(item.id)?.let { card ->
                    if (card.top < scroll) removedAbove = card.height
                    (card.parent as? ViewGroup)?.removeView(card)
                }
                pendingCategoryChips.remove(item.id)
                pendingCategorySources.remove(item.id)
                pendingAssetChips.remove(item.id)
                pendingBookChips.remove(item.id)

                updateInboxTabCount(newPending)
                refreshSummaryHeroCard()

                val container = inboxContainer
                val existingIgnoredCard = ignoredCardView
                if (existingIgnoredCard != null && existingIgnoredCard.parent == container) {
                    ignoredTitleView?.text = ignoredTitleText(newIgnored.size)
                    if (ignoredExpanded) {
                        val newRow = buildIgnoredRow(ignoredItem)
                        existingIgnoredCard.addView(newRow, 1.coerceAtMost(existingIgnoredCard.childCount))
                        // 超过 50 条时移掉最老一行，保持与 listIgnored(50) 一致
                        while (existingIgnoredCard.childCount > 51) {
                            existingIgnoredCard.removeViewAt(existingIgnoredCard.childCount - 1)
                        }
                    }
                } else if (container != null && currentTab == 0) {
                    val section = buildIgnoredSection(newIgnored)
                    ignoredCardView = section as? ViewGroup
                    container.addView(section)
                }

                if (removedAbove > 0) {
                    scrollView?.scrollTo(0, (scroll - removedAbove).coerceAtLeast(0))
                }
                CaptureNotifier.refreshAllAsync(this@PendingListActivity)
                toast("已跳过，可在待记列表底部恢复")
            } catch (t: Throwable) {
                if (t is CancellationException) return@launch
                toast("操作失败：${t.message ?: t.javaClass.simpleName}")
            } finally {
                statusUpdateInFlightIds.remove(item.id)
            }
        }
    }

    private fun mutate(block: suspend (CaptureRepository) -> Unit) {
        val curScroll = (bodyFrame.getChildAt(0) as? ScrollView)?.scrollY ?: 0
        if (curScroll > 0) savedInboxScrollY = curScroll
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    block(CaptureApp.from(this@PendingListActivity).repository)
                }
                load()
            } catch (t: Throwable) {
                if (t is CancellationException) return@launch
                toast("操作失败：${t.message ?: t.javaClass.simpleName}")
            }
        }
    }

    /** 用 Material 主题包一层：圆角对话框 + 自动跟随深浅色，避免系统直角白底。 */
    private fun softDialog(): AlertDialog.Builder =
        AlertDialog.Builder(android.view.ContextThemeWrapper(this, R.style.Theme_TapAccounting))

    private fun showSplitError(error: String?, message: String?) {
        softDialog()
            .setTitle("拆分未完成")
            .setMessage(humanizeSplitError(error, message))
            .setPositiveButton("知道了", null)
            .show()
    }

    private suspend fun performGroupImport(
        item: PaymentCapture,
        items: List<CaptureBridgeClient.SplitItem>,
    ) {
        val effectiveBookName = resolveCaptureBook(item)
        val captureWithBook = item.copy(bookName = effectiveBookName)
        val result = bridge.importBillGroup(captureWithBook, items, UUID.randomUUID().toString())
        if (result == null) {
            toast("暂时无法写入账单，拆分结果已保留在待记")
            return
        }
        if (result.ok || result.duplicate) {
            splitDrafts.remove(item.id)
            clearPersistedSplitDraft(item.id)
            withContext(Dispatchers.IO) {
                CaptureApp.from(this@PendingListActivity).repository
                    .updateStatus(item.id, CaptureStatus.RECORDED)
            }
            if (result.duplicate) {
                toast("这笔已入账，未重复建单")
            } else {
                val billType = item.billType ?: LocalBillType.TYPE_EXPENSE
                com.taostudio.tapaccounting.logic.RuleAskCoordinator.showIfNeeded(
                    this@PendingListActivity,
                    items.map {
                        RuleLearningManager.RuleLearnEntry(
                            note = it.name,
                            categoryName = it.categoryName.orEmpty(),
                            billType = billType,
                        )
                    },
                )
                toast(splitSuccessToast(items.size, item.amountCents ?: 0L))
            }
            load()
        } else {
            toast("拆分入账失败：${humanizeSplitError(result.error, result.message)}")
        }
    }

    private fun splitSuccessToast(count: Int, totalCents: Long): String =
        "已拆成 $count 笔；账单页显示明细，资产详情按 ${formatAmount(totalCents)} 合并显示"

    private fun humanizeSplitError(error: String?, message: String?): String {
        val code = error?.trim().orEmpty()
        val fallback = message?.trim().orEmpty()
        return when {
            code == "split_empty" -> fallback.ifEmpty {
                "没从备注里拆出条目，请补充明细和金额"
            }
            code == "split_total_exceeds" -> fallback.ifEmpty { "明细合计超过付款，请改备注" }
            code == "split_amount_missing" -> fallback.ifEmpty { "有多项缺金额，请补金额或改备注" }
            code == "split_amount_invalid" -> fallback.ifEmpty { "有条目金额无效，请改备注" }
            code == "split_total_mismatch" -> fallback.ifEmpty { "拆分合计与付款不一致，请重新确认" }
            code == "split_unsupported_type" -> fallback.ifEmpty { "转账/还款/退款不支持文字拆分" }
            code == "ai_not_configured" -> fallback.ifEmpty { "请先在敲敲记账中配置 AI API Key" }
            code == "ai_timeout" -> fallback.ifEmpty { "AI 拆分超时，请重试或改备注" }
            code == "split_ai_failed" -> fallback.ifEmpty { "AI 拆分失败，请检查 AI 设置或改备注" }
            code == "bridge_unavailable" -> "暂时无法写入账单，已保留在待记"
            code == "missing_category" -> fallback.ifEmpty { "有条目缺少分类，请改备注或配置 AI/规则" }
            code == "category_not_found" || code.startsWith("category_not_found:") -> {
                val name = code.removePrefix("category_not_found:")
                    .ifBlank { fallback.removePrefix("category_not_found:") }
                if (name.isNotBlank()) {
                    "敲敲记账中不存在分类「$name」，请改备注或先建分类"
                } else {
                    "敲敲记账中没有对应分类，请改备注或先建分类"
                }
            }
            code == "asset_not_found" || code.startsWith("asset_not_found:") -> {
                val name = code.removePrefix("asset_not_found:")
                    .ifBlank { fallback.removePrefix("asset_not_found:") }
                if (name.isNotBlank()) {
                    "敲敲记账中不存在账户「$name」，请先绑定资产"
                } else {
                    "敲敲记账中没有对应账户，请先绑定资产"
                }
            }
            code == "missing_asset" -> "缺少账户，请先绑定资产"
            code.startsWith("currency_mismatch") -> "账单币种和账户币种不一致，请用悬浮窗确认汇率后再入账"
            fallback.isNotEmpty() -> fallback
            code.isNotEmpty() -> code
            else -> "请检查分类、账户与备注"
        }
    }

    private fun directImport(
        item: PaymentCapture,
        asNormalIncome: Boolean = false,
        skipTransferConfirm: Boolean = false,
        skipDuplicateConfirm: Boolean = false,
        skipInvestmentConfirm: Boolean = false,
    ) {
        if (item.status == CaptureStatus.POSSIBLE_DUPLICATE && !skipDuplicateConfirm) {
            AlertDialog.Builder(this)
                .setTitle("可能已记")
                .setMessage("这笔可能已经记过（同金额、前后 5 分钟内有账单）。仍要再入账一笔吗？")
                .setNegativeButton("取消", null)
                .setPositiveButton("仍然入账") { _, _ ->
                    directImport(
                        item = item,
                        asNormalIncome = asNormalIncome,
                        skipTransferConfirm = skipTransferConfirm,
                        skipDuplicateConfirm = true,
                        skipInvestmentConfirm = skipInvestmentConfirm,
                    )
                }
                .show()
            return
        }
        val corrected = correctedImportItem(item)
        val correctedType = corrected.billType ?: LocalBillType.TYPE_EXPENSE
        val correctedSubType = corrected.subType ?: LocalBillType.SUBTYPE_NORMAL
        val typeCorrection: Pair<Int, Int>? =
            if (correctedType != item.billType || correctedSubType != item.subType) {
                correctedType to correctedSubType
            } else {
                null
            }
        val normalized = CaptureTypeRules.normalizeType(corrected.billType, corrected.subType)
            ?: (LocalBillType.TYPE_EXPENSE to LocalBillType.SUBTYPE_NORMAL)
        if (CaptureTypeRules.isRepayment(normalized.first, normalized.second)) {
            val assets = latestSnapshot?.accountingContext?.assets
            if (assets != null) {
                val sourceName = (corrected.assetName ?: corrected.paymentMethodRaw)?.trim().orEmpty()
                val sourceAsset = if (sourceName.isEmpty()) null else {
                    assets.firstOrNull { it.name.trim() == sourceName }
                }
                if (sourceAsset != null && sourceAsset.assetCategory == "CREDIT_CARD") {
                    toast("还款转出不能是信用卡")
                    return
                }
            }
        }
        val type = if (asNormalIncome) LocalBillType.TYPE_INCOME else normalized.first
        val refund = CaptureTypeRules.isRefundLike(corrected.subType, corrected.needsRefundLink)
        val effectiveSubType = if (asNormalIncome) LocalBillType.SUBTYPE_NORMAL else normalized.second
        val effectiveNeedsRefundLink = if (asNormalIncome) false else corrected.needsRefundLink
        val refundSourceBillId = if (asNormalIncome) null else corrected.refundSourceBillId
        if ((corrected.amountCents ?: 0L) <= 0L) {
            toast("金额缺失，不能直接入账")
            return
        }
        if (CaptureTypeRules.isTransferLike(corrected.billType, corrected.subType) ||
            CaptureTypeRules.isTransferLike(type, effectiveSubType)
        ) {
            if (latestSnapshot?.accountingContext?.assetFeatureEnabled == false) {
                toast("已在敲敲记账设置中关闭资产功能，无法记转账/还款")
                return
            }
            if (!skipInvestmentConfirm) {
                val assets = latestSnapshot?.accountingContext?.assets
                val targetName = corrected.toAssetName?.trim().orEmpty()
                val targetAsset = if (targetName.isEmpty() || assets == null) {
                    null
                } else {
                    assets.firstOrNull { it.name.trim() == targetName }
                }
                if (targetAsset != null && targetAsset.assetCategory == "INVESTMENT") {
                    AlertDialog.Builder(this)
                        .setTitle("转入理财账户")
                        .setMessage("待记页没有收益计划入口，直接入账不会建立理财持仓。建议用悬浮窗确认收益计划。")
                        .setPositiveButton("用悬浮窗记") { _, _ ->
                            openQuickRecord(corrected)
                        }
                        .setNegativeButton("仍然直接入账") { _, _ ->
                            directImport(
                                corrected,
                                asNormalIncome = asNormalIncome,
                                skipTransferConfirm = skipTransferConfirm,
                                skipDuplicateConfirm = skipDuplicateConfirm,
                                skipInvestmentConfirm = true,
                            )
                        }
                        .setNeutralButton("取消", null)
                        .show()
                    return
                }
            }
            if (!skipTransferConfirm) {
                showTransferConfirmSheet(
                    item = corrected,
                    asNormalIncome = asNormalIncome,
                    skipDuplicateConfirm = skipDuplicateConfirm,
                    skipInvestmentConfirm = skipInvestmentConfirm,
                )
                return
            }
            if (corrected.assetName.isNullOrBlank() && corrected.paymentMethodRaw.isNullOrBlank()) {
                toast("缺少转出账户，请先绑定资产")
                showAssetPicker(corrected) { picked ->
                    // P0-5：选完再继续入账，不静默写空账户；清掉选择则停在待记。
                    if (picked.isNotBlank()) {
                        directImport(
                            corrected.copy(assetName = picked),
                            asNormalIncome = asNormalIncome,
                            skipTransferConfirm = skipTransferConfirm,
                            skipDuplicateConfirm = skipDuplicateConfirm,
                            skipInvestmentConfirm = skipInvestmentConfirm,
                        )
                    }
                }
                return
            }
            if (corrected.toAssetName.isNullOrBlank()) {
                toast("请选择转入账户")
                showToAssetPicker(corrected)
                return
            }
        }
        if (refund && !asNormalIncome && (refundSourceBillId ?: 0L) <= 0L) {
            toast("退款需先关联原消费账单")
            showRefundSourcePicker(corrected)
            return
        }
        // P0-5 支出/普通收入缺资产：退款（已关联、走原账单）豁免；转为普通收入后按普通收入校验。
        val isEffectiveRefund = refund && !asNormalIncome
        val isTransferType = CaptureTypeRules.isTransferLike(type, effectiveSubType) ||
            CaptureTypeRules.isTransferLike(corrected.billType, corrected.subType)
        if (!isEffectiveRefund && !isTransferType &&
            type in setOf(LocalBillType.TYPE_EXPENSE, LocalBillType.TYPE_INCOME) &&
            corrected.assetName.isNullOrBlank() && corrected.paymentMethodRaw.isNullOrBlank()
        ) {
            toast("缺少账户，请先绑定资产")
            showAssetPicker(corrected, latestSnapshot?.accountingContext) { picked ->
                if (picked.isNotBlank()) {
                    directImport(
                        corrected.copy(assetName = picked),
                        asNormalIncome = asNormalIncome,
                        skipTransferConfirm = skipTransferConfirm,
                        skipDuplicateConfirm = skipDuplicateConfirm,
                        skipInvestmentConfirm = skipInvestmentConfirm,
                    )
                }
            }
            return
        }
        // 转为普通收入后按普通收入校验：分类必须有，不能靠 refund 绕过（备注无值可商户兜底）。
        // P1-4：有备注无分类先拦并弹分类器（不只 Toast），选完自动续入账；取消则停留在待记。
        val effectiveRefund = refund && !asNormalIncome
        if (!effectiveRefund && type in setOf(LocalBillType.TYPE_EXPENSE, LocalBillType.TYPE_INCOME) &&
            corrected.categoryName.isNullOrBlank()
        ) {
            toast("请先为该笔账单选择分类")
            showCategoryPicker(corrected, latestSnapshot?.accountingContext) { chosen ->
                if (!chosen.isNullOrBlank()) {
                    directImport(
                        corrected.copy(categoryName = chosen),
                        asNormalIncome = asNormalIncome,
                        skipTransferConfirm = skipTransferConfirm,
                        skipDuplicateConfirm = skipDuplicateConfirm,
                        skipInvestmentConfirm = skipInvestmentConfirm,
                    )
                }
            }
            return
        }
        scope.launch {
            val tc = typeCorrection ?: null
            if (tc != null) {
                val fixType = tc.first
                val fixSubType = tc.second
                withContext(Dispatchers.IO) {
                    CaptureApp.from(this@PendingListActivity).repository
                        .updateBillTypeAndSubType(corrected.id, fixType, fixSubType)
                }
                latestSnapshot?.let { snapshot ->
                    val updatedItems = snapshot.pendingItems.map { pending ->
                        if (pending.id == corrected.id) {
                            pending.copy(billType = fixType, subType = fixSubType)
                        } else {
                            pending
                        }
                    }
                    latestSnapshot = snapshot.copy(pendingItems = updatedItems)
                }
                toast(
                    if (fixSubType == LocalBillType.SUBTYPE_REPAYMENT) "已按还款处理" else "已按转账处理"
                )
            }
            // 先把用户刚改的备注持久化到待记表，防止入账失败时草稿丢失
            withContext(Dispatchers.IO) {
                CaptureApp.from(this@PendingListActivity).repository.updateDraft(
                    context = this@PendingListActivity,
                    id = corrected.id,
                    note = corrected.note,
                    assetName = corrected.assetName,
                    categoryName = corrected.categoryName,
                )
            }
            val bill = ImportBill(
                captureId = corrected.id,
                type = type,
                subType = effectiveSubType,
                needsRefundLink = effectiveNeedsRefundLink,
                amountCents = corrected.amountCents ?: 0L,
                feeCents = com.taostudio.tapaccounting.capture.parse.AutoAccountingRuleEngine.extractFeeCents(corrected),
                currency = corrected.currency,
                paidAt = corrected.paidAt,
                assetName = corrected.assetName ?: corrected.paymentMethodRaw,
                toAssetName = corrected.toAssetName,
                categoryName = corrected.categoryName,
                remarks = corrected.note?.takeIf { it.isNotBlank() }.orEmpty(),
                note = corrected.note,
                bookName = resolveCaptureBook(corrected),
                relatedBillId = refundSourceBillId,
                asNormalIncome = asNormalIncome,
                excludeFromStats = corrected.excludeFromStats,
            )
            if (asNormalIncome) {
                withContext(Dispatchers.IO) {
                    CaptureApp.from(this@PendingListActivity).repository.markAsNormalIncome(corrected.id)
                }
            }
            performDirectImport(corrected, bill)
        }
    }

    private fun correctedImportItem(item: PaymentCapture): PaymentCapture {
        val toName = item.toAssetName?.trim().orEmpty()
        if (toName.isEmpty()) return item
        val correction = resolveTransferCorrection(item, toName) ?: return item
        return item.copy(billType = correction.first, subType = correction.second)
    }

    private suspend fun performDirectImport(item: PaymentCapture, bill: ImportBill) {
        val requestId = UUID.randomUUID().toString()
        val result = bridge.importBills(listOf(bill), requestId)
        if (result == null) {
            toast("暂时无法写入账单，已保留在待记")
            return
        }
        val first = result.optJSONArray("results")?.optJSONObject(0)
        when (first?.optString("status")) {
            ImportItemStatus.CREATED -> {
                withContext(Dispatchers.IO) {
                    CaptureApp.from(this@PendingListActivity).repository
                        .updateStatus(item.id, CaptureStatus.RECORDED)
                    RuleLearningManager.schedule(this@PendingListActivity, item.id)
                }
                com.taostudio.tapaccounting.logic.RuleAskCoordinator.showIfNeeded(
                    this@PendingListActivity,
                    listOf(
                        RuleLearningManager.RuleLearnEntry(
                            note = item.note.orEmpty(),
                            categoryName = item.categoryName.orEmpty(),
                            billType = item.billType ?: 0,
                        )
                    ),
                )
                toast("✓ 已入账")
                removePendingCards(setOf(item.id))
            }
            ImportItemStatus.DUPLICATE -> {
                withContext(Dispatchers.IO) {
                    CaptureApp.from(this@PendingListActivity).repository
                        .updateStatus(item.id, CaptureStatus.RECORDED)
                }
                toast("✓ 已入账")
                removePendingCards(setOf(item.id))
            }
            else -> {
                val error = first?.optString("error").orEmpty()
                    .ifBlank { result.optString("error", "未知错误") }
                toast("入账未完成：${humanizeImportError(error)}")
            }
        }
    }

    private fun humanizeImportError(rawError: String?): String {
        val err = rawError?.trim().orEmpty()
        return when {
            err == "missing_category" -> "请先选择分类"
            err == "missing_asset" -> "请先选择账户"
            err.startsWith("category_not_found:") ->
                "敲敲记账中不存在分类「${err.removePrefix("category_not_found:")}」，请点分类标签重选"
            err.startsWith("asset_not_found:") ->
                "敲敲记账中不存在账户「${err.removePrefix("asset_not_found:")}」，请点账户标签绑定真实资产"
            err == "needs_refund_link" -> "退款账单需在悬浮窗关联原消费账单"
            err == "missing_to_asset" -> "转账缺少转入账户，请先在卡片选择"
            err == "same_asset" -> "转出和转入不能是同一个账户"
            err == "asset_feature_disabled" -> "已在设置中关闭资产功能，无法记转账/还款"
            err.startsWith("currency_mismatch") -> "账单币种和账户币种不一致，请用悬浮窗确认汇率后再入账"
            err == "refund_source_not_found" -> "关联的原账单不存在，请重新选择"
            err == "refund_source_not_expense" -> "退款只能关联支出账单"
            err == "invalid_amountCents" -> "金额无效"
            err == "missing_captureId" -> "缺少待记标识，请刷新后重试"
            err.isNotEmpty() -> err
            else -> "请检查分类与账户映射"
        }
    }

    private fun openQuickRecord(item: PaymentCapture) {
        val effectiveBook = resolveCaptureBook(item)
        val (prefillType, prefillSubType) = CaptureTypeRules.normalizeType(item.billType, item.subType)
            ?: (LocalBillType.TYPE_EXPENSE to LocalBillType.SUBTYPE_NORMAL)
        val prefill = JSONObject().apply {
            put("type", prefillType)
            put("subType", prefillSubType)
            put("amount", (item.amountCents ?: 0L) / 100.0)
            put("currency", item.currency)
            (item.assetName ?: item.paymentMethodRaw)?.let { put("asset_name", it) }
            item.toAssetName?.let { put("to_asset_name", it) }
            item.categoryName?.let { put("category_name", it) }
            put("time", prefillTimeFormat.format(Date(item.paidAt)))
            put("remarks", item.note?.takeIf { it.isNotBlank() }.orEmpty())
            put("book_name", effectiveBook)
            put("exclude_from_stats", item.excludeFromStats)
            val feeCents = com.taostudio.tapaccounting.capture.parse.AutoAccountingRuleEngine.extractFeeCents(item)
            if (feeCents > 0L) {
                put("fee", feeCents / 100.0)
            }
            if (item.subType == LocalBillType.SUBTYPE_REFUND || item.needsRefundLink) {
                put("refund_mode", true)
            }
            item.refundSourceBillId?.takeIf { it > 0L }?.let {
                put("refund_source_bill_id", it)
                put("relatedBillId", it)
            }
        }
        val requestId = UUID.randomUUID().toString()
        scope.launch {
            withContext(Dispatchers.IO) {
                CaptureApp.from(this@PendingListActivity).repository.updateDraft(
                    context = this@PendingListActivity,
                    id = item.id,
                    note = item.note,
                    assetName = item.assetName,
                    categoryName = item.categoryName,
                )
            }
            val accepted = bridge.openQuickRecord(prefill, item.id, requestId)
            if (accepted) {
                toast("已拉起敲敲记账悬浮窗")
            } else {
                toast("暂时无法打开记账面板，请检查安装与悬浮窗权限")
            }
        }
    }

    private fun showCustomSimulateDialog(
        initialBillType: Int = LocalBillType.TYPE_EXPENSE,
        initialSubType: Int = LocalBillType.SUBTYPE_NORMAL,
    ) {
        ruleViews.showCustomSimulateDialog({ source, amountCents, merchant, note, billType, subType ->
            val effectiveMerchant = if (merchant == "自定义星巴克") {
                when {
                    billType == LocalBillType.TYPE_TRANSFER && subType == LocalBillType.SUBTYPE_REPAYMENT -> "信用卡还款"
                    billType == LocalBillType.TYPE_TRANSFER -> "示例转账"
                    else -> merchant
                }
            } else {
                merchant
            }
            simulateCapture(amountCents, effectiveMerchant, note, source, billType, subType)
        }, initialBillType, initialSubType)
    }

    private fun simulateCapture(
        amountCents: Long = 300L,
        merchant: String = "示例支出",
        note: String? = null,
        source: String = CaptureSource.WECHAT,
        billType: Int = LocalBillType.TYPE_EXPENSE,
        subType: Int = LocalBillType.SUBTYPE_NORMAL,
    ) {
        val effectiveSubType = if (billType == LocalBillType.TYPE_TRANSFER && subType == LocalBillType.SUBTYPE_REPAYMENT) {
            LocalBillType.SUBTYPE_REPAYMENT
        } else {
            subType
        }
        val effectiveMerchant = if (merchant == "示例支出") {
            when {
                billType == LocalBillType.TYPE_TRANSFER && effectiveSubType == LocalBillType.SUBTYPE_REPAYMENT -> "信用卡还款"
                billType == LocalBillType.TYPE_TRANSFER -> "示例转账"
                else -> merchant
            }
        } else {
            merchant
        }
        val now = System.currentTimeMillis()
        val scopeCtx = applicationContext
        scope.launch {
            try {
                val outcome = withContext(Dispatchers.IO) {
                    val rawMethod = if (source == CaptureSource.ALIPAY) "支付宝余额" else "零钱"
                    val mappedAsset = CaptureRuleMatcher.resolveAssetName(scopeCtx, rawMethod)
                    val payload = CapturePayload(
                        captureId = UUID.randomUUID().toString(),
                        source = source,
                        amountCents = amountCents,
                        currency = "CNY",
                        merchant = effectiveMerchant,
                        paymentMethodRaw = rawMethod,
                        assetName = mappedAsset,
                        categoryName = null,
                        paidAt = now,
                        capturedAt = now,
                        note = note,
                        billType = billType,
                        subType = effectiveSubType,
                        rawJson = JSONObject().apply {
                            put("simulated", true)
                            put("amountCents", amountCents)
                            put("merchant", effectiveMerchant)
                            if (note != null) put("description", note)
                        }.toString(),
                        ruleVersion = "simulated",
                    )
                    val repo = CaptureApp.from(this@PendingListActivity).repository
                    repo.insert(
                        payload,
                        transferIncomeDedupEnabled = CapturePrefs.isTransferIncomeDedupEnabled(scopeCtx),
                        transferIncomeDedupWindowMillis = CapturePrefs.getTransferIncomeDedupWindowMillis(scopeCtx),
                    )
                    val pendingList = repo.listPending(10)
                    Pair(payload, pendingList)
                }
                val saved = outcome.second.firstOrNull { it.id == outcome.first.captureId }
                if (saved != null && CapturePrefs.isDetectVibrateEnabled(this@PendingListActivity)) {
                    Utils.vibrate(
                        this@PendingListActivity,
                        duration = 35L,
                        reason = "capture-simulate",
                        amplitude = 170,
                    )
                }
                if (saved != null && CapturePrefs.getPromptMode(this@PendingListActivity) == CapturePrefs.MODE_BUBBLE) {
                    CaptureBubbleManager.showBubble(this@PendingListActivity, saved, outcome.second.size)
                }
                // 调试模拟不强制跳回「待记」：从设置页点模拟就留在设置页，
                // 只刷新数据；空态按钮本来就在「待记」页，不需要切换。
                load()
            } catch (t: Throwable) {
                if (t is CancellationException) return@launch
                toast("模拟失败：${t.message ?: t.javaClass.simpleName}")
            }
        }
    }

    /** 调试工具箱「模拟收入」：确定性插入一条普通收入待记，气泡模式下直接弹悬浮窗。 */
    private fun simulateIncome() {
        simulateCapture(
            amountCents = 1234L,
            merchant = "微信收款",
            note = null,
            source = CaptureSource.WECHAT,
            billType = LocalBillType.TYPE_INCOME,
        )
    }

    private fun parseSamples() {
        scope.launch {
            val report = withContext(Dispatchers.IO) {
                SAMPLES.joinToString("\n\n") { (label, raw) -> describeSample(label, raw) }
            }
            AlertDialog.Builder(this@PendingListActivity)
                .setTitle("规则解析样本")
                .setMessage(report)
                .setPositiveButton("关闭", null)
                .show()
        }
    }

    private fun describeSample(label: String, rawJson: String): String = try {
        when (val outcome = AutoAccountingRuleEngine.parse(CaptureSource.WECHAT, "DATA", rawJson)) {
            is AutoAccountingRuleEngine.ParseOutcome.NoMatch -> "$label\n→ 未命中任何启用规则"
            is AutoAccountingRuleEngine.ParseOutcome.Matched -> {
                val parsed = outcome.rule
                buildString {
                    append(label).append('\n')
                    append("规则：").append(parsed.ruleName).append('\n')
                    append("金额：").append(formatAmount(parsed.amountCents)).append('\n')
                    append("商户：").append(parsed.merchant ?: "—").append('\n')
                    append("支付方式：").append(parsed.accountNameFrom ?: "—")
                }
            }
        }
    } catch (t: Throwable) {
        "$label\n→ 失败：${t.javaClass.simpleName}: ${t.message}"
    }

    // ════════════════════════════════════════════════════════
    //  UI 工具与数据模型
    // ════════════════════════════════════════════════════════

    private data class Snapshot(
        val pendingItems: List<PaymentCapture>,
        val ignoredItems: List<PaymentCapture> = emptyList(),
        val historyItems: List<PaymentCapture> = emptyList(),
        val historyCount: Int = 0,
        val eventCount: Int = 0,
        val assetRules: List<AssetMappingRule>,
        val accountingRules: List<AccountingRule>,
        val ruleBundle: RuleBundleCodec.Bundle,
        val accountingContext: AccountingContext?,
        val archivedAssets: List<String> = emptyList(),
        val bridgeAvailable: Boolean,
        val aiEnabled: Boolean,
    )

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFICATIONS)
    }

    // ════════════════════════════════════════════════════════
    //  规则 bundle 导入 / 导出（SAF，不申请存储权限）
    // ════════════════════════════════════════════════════════

    private fun exportRuleBundle() {
        scope.launch {
            val exported = withContext(Dispatchers.IO) {
                runCatching { RuleBundleStore.exportJson(this@PendingListActivity) }
            }
            val json = exported.getOrElse { error ->
                toast("导出失败：${error.message ?: error.javaClass.simpleName}")
                return@launch
            }
            pendingExportJson = json
            val fileName = "tap-capture-rule-bundle-" +
                SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date()) + ".json"
            val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "application/json"
                putExtra(Intent.EXTRA_TITLE, fileName)
            }
            runCatching { startActivityForResult(intent, REQUEST_EXPORT_RULES) }
                .onFailure {
                    pendingExportJson = null
                    toast("系统没有可用的文件导出器")
                }
        }
    }

    private fun importRuleBundle() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/json"
            putExtra(
                Intent.EXTRA_MIME_TYPES,
                arrayOf("application/json", "text/plain", "application/octet-stream"),
            )
        }
        runCatching { startActivityForResult(intent, REQUEST_IMPORT_RULES) }
            .onFailure { toast("系统没有可用的文件选择器") }
    }

    @Deprecated("Activity#onActivityResult 在 Android 13 起被标记，但本插件保持零额外依赖，继续沿用。")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_EXPORT_RULES) {
            val json = pendingExportJson
            pendingExportJson = null
            if (resultCode != RESULT_OK || json == null) return
            val uri = data?.data ?: return
            scope.launch {
                val ok = withContext(Dispatchers.IO) {
                    runCatching {
                        contentResolver.openOutputStream(uri)?.use {
                            it.write(json.toByteArray(Charsets.UTF_8))
                        } ?: error("无法打开输出文件")
                    }.isSuccess
                }
                toast(if (ok) "已导出当前规则 JSON" else "导出失败，请换一个保存位置")
            }
            return
        }
        if (requestCode != REQUEST_IMPORT_RULES || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        scope.launch {
            val text = withContext(Dispatchers.IO) {
                runCatching {
                    contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                }.getOrNull()
            }
            if (text.isNullOrBlank()) {
                toast("读取规则文件失败")
                return@launch
            }
            val imported = withContext(Dispatchers.IO) {
                runCatching { RuleBundleStore.importJson(this@PendingListActivity, text) }
            }
            imported.onSuccess { bundle ->
                AlertDialog.Builder(this@PendingListActivity)
                    .setTitle("导入成功")
                    .setMessage(
                        "已导入 ${bundle.rules.size} 条规则（我的 ${bundle.userCount} 条）。\n" +
                            "原有规则已被这份文件替换；规则已立即生效。",
                    )
                    .setPositiveButton("好的", null)
                    .show()
                rulesSection = 0
                load()
            }.onFailure { error ->
                AlertDialog.Builder(this@PendingListActivity)
                    .setTitle("导入失败")
                    .setMessage(
                        "规则文件未通过校验，现有规则没有被修改。\n\n" +
                            (error.message ?: error.javaClass.simpleName),
                    )
                    .setPositiveButton("知道了", null)
                    .show()
            }
        }
    }

    private fun sourceLabel(source: String): String = CaptureSources.displayName(source)

    private fun formatAmount(cents: Long?): String {
        if (cents == null) return "¥0.00"
        return "¥" + String.format(Locale.CHINA, "%.2f", cents / 100.0)
    }

    /** 转入/还款不需要消费分类；退款由原账单继承分类，也不在这里补分类。 */
    private fun PaymentCapture.needsCategory(): Boolean =
        CaptureTypeRules.needsCategory(billType, subType, needsRefundLink, categoryName, refundSourceBillId)

    /** 已关联原账单的退款：分类由原账单继承，视为已就绪，不再占"待分类"。 */
    private fun PaymentCapture.isLinkedRefund(): Boolean =
        CaptureTypeRules.isRefundLike(subType, needsRefundLink) && (refundSourceBillId ?: 0L) > 0L

    private fun PaymentCapture.isRefundCapture(): Boolean =
        CaptureTypeRules.isRefundLike(subType, needsRefundLink)

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private companion object {
        const val REQUEST_NOTIFICATIONS = 1001
        const val REQUEST_EXPORT_RULES = 1002
        const val REQUEST_IMPORT_RULES = 1003

        const val SAMPLE_WECHAT_PAY =
            """{"mMap":{"description":"使用招商银行储蓄卡(4852)支付￥9.00","source":"微信支付","title":"已支付¥9.00","display_name":"同程旅行","cachedPayTools":"","cachedPayMoney":"","cachedPayShop":"","t":1770696436886}}"""

        val SAMPLES: List<Pair<String, String>> = listOf(
            "样本 1：${CaptureSources.displayName(CaptureSource.WECHAT)}支付 mMap ¥9.00 同程旅行" to SAMPLE_WECHAT_PAY,
        )
    }
}


