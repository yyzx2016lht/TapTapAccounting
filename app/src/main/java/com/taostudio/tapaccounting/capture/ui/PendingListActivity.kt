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

    internal val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    /** 颜色 token 统一从这个入口取，跟随系统深浅色。 */
    internal val uiCtx: Context get() = this
    internal val bridge by lazy { CaptureBridgeClient(this) }
    internal val billDetailSheetController by lazy(LazyThreadSafetyMode.NONE) {
        com.taostudio.tapaccounting.ui.billdetail.BillDetailSheetController(
            androidx.appcompat.view.ContextThemeWrapper(this, R.style.Theme_TapAccounting),
            scope,
        )
    }
    internal val ruleViews by lazy {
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
    internal val dataRuleViews by lazy {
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
    internal val rowTimeFormat = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
    internal val prefillTimeFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())

    internal var currentTab = 0
    /** 规则页内分段：0 数据规则 / 1 分类规则 / 2 资产映射。 */
    internal var rulesSection = 0
    internal var latestSnapshot: Snapshot? = null
    internal var pendingTabNeedsReload = false
    internal var isAiBusy = false
    internal var ignoredExpanded = false
    internal var hasAnimatedInboxOnce = false
    /** null=全部；否则是 CaptureStatus.RECORDED / IGNORED / DUPLICATE。 */
    internal var historyFilter: String? = null
    internal var pendingExportJson: String? = null
    internal val noteSaveJobs = mutableMapOf<String, Job>()
    /**
     * 拆分草稿两级存储（内存 + SharedPreferences），见 [SplitDraftStore]。
     * P0-7：进程重建可按 captureId 恢复；键格式与既有落盘兼容。
     */
    internal val splitDraftStore = SplitDraftStore(
        prefsRead = { key -> splitPrefs().getString(key, null) },
        prefsWrite = { key, value ->
            if (value == null) splitPrefs().edit().remove(key).apply()
            else splitPrefs().edit().putString(key, value).apply()
        },
    )
    internal var skipNextResumeLoad = false
    internal var loadJob: Job? = null
    internal var inboxEventsJob: Job? = null
    internal var imeWasVisible = false
    internal var savedInboxScrollY: Int = 0
    internal var savedRulesScrollY: Int = 0
    internal var savedSettingsScrollY: Int = 0
    internal val pendingCardViews = mutableMapOf<String, View>()
    internal val pendingCategoryChips = mutableMapOf<String, TextView>()
    internal val pendingCategorySources = mutableMapOf<String, String?>()
    internal val pendingAssetChips = mutableMapOf<String, TextView>()
    internal val pendingBookChips = mutableMapOf<String, TextView>()
    internal val pendingMergeTransferChips = mutableMapOf<String, TextView>()
    internal var inboxContainer: LinearLayout? = null
    internal var summaryHeroCardView: View? = null
    internal var summaryStatsTitleView: TextView? = null
    internal var summaryStatsSubView: TextView? = null
    internal var summaryAmountView: TextView? = null
    internal var summaryAmountLabelView: TextView? = null
    internal var summaryImportButton: TextView? = null
    internal var emptyStateCardView: View? = null
    internal var ignoredCardView: ViewGroup? = null
    internal var ignoredTitleView: TextView? = null
    internal val ignoredItemRowViews = mutableMapOf<String, View>()
    internal val statusUpdateInFlightIds = mutableSetOf<String>()

    internal lateinit var bridgeDot: View
    internal lateinit var bridgeBadge: TextView
    internal lateinit var tabViews: List<TextView>
    internal lateinit var bodyFrame: FrameLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildRoot())
        CaptureUi.applySystemBars(this)
        requestNotificationPermissionIfNeeded()
        installImeHideWatcher()
    }

    override fun onResume() {
        super.onResume()
        // 气泡可能刚写入/更新过拆分草稿；丢弃内存缓存，保证下次 drafts() 读到磁盘最新值。
        splitDraftStore.invalidateMemory()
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
        splitDraftStore.persistAll()
        super.onPause()
    }

    override fun onDestroy() {
        noteSaveJobs.values.forEach { it.cancel() }
        scope.cancel()
        super.onDestroy()
    }

    /** 按返回键收起输入法时，输入框通常不会失焦；这里主动清焦点，触发 AI 归类。 */
    internal fun installImeHideWatcher() {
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

    internal fun findInnerScrollView(v: View?): ScrollView? {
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

    internal fun load() {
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
    internal fun mutate(block: suspend (CaptureRepository) -> Unit) {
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
    internal fun softDialog(): AlertDialog.Builder =
        AlertDialog.Builder(android.view.ContextThemeWrapper(this, R.style.Theme_TapAccounting))
    internal fun requestNotificationPermissionIfNeeded() {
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

    internal fun exportRuleBundle() {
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

    internal fun importRuleBundle() {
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

    internal fun sourceLabel(source: String): String = CaptureUi.friendlySourceLabel(source)

    /** 分转元统一出口：经 [AmountFormatHelper.formatCents]，与旧 `"¥%.2f"` 同口径。 */
    internal fun formatAmount(cents: Long?): String {
        if (cents == null) return "¥0.00"
        return com.taostudio.tapaccounting.AmountFormatHelper.formatCents(cents)
    }

    /** 转入/还款不需要消费分类；退款由原账单继承分类，也不在这里补分类。 */
    internal fun PaymentCapture.needsCategory(): Boolean =
        CaptureTypeRules.needsCategory(billType, subType, needsRefundLink, categoryName, refundSourceBillId)

    /** 已关联原账单的退款：分类由原账单继承，视为已就绪，不再占"待分类"。实现见 [RefundLinkController]。 */
    internal fun PaymentCapture.isLinkedRefund(): Boolean =
        RefundLinkController.isLinkedRefund(this)

    internal fun PaymentCapture.isRefundCapture(): Boolean =
        RefundLinkController.isRefundCapture(this)

    internal fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    internal fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    internal companion object {
        const val REQUEST_NOTIFICATIONS = 1001
        const val REQUEST_EXPORT_RULES = 1002
        const val REQUEST_IMPORT_RULES = 1003

    }
}


