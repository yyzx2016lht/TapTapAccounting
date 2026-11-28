package com.taostudio.tapaccounting

import android.app.Application
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import com.taostudio.tapaccounting.data.local.AppDatabase
import com.taostudio.tapaccounting.data.local.DataRepair
import com.taostudio.tapaccounting.data.local.MigrationManager
import com.taostudio.tapaccounting.data.repository.AssetRepository
import com.taostudio.tapaccounting.data.repository.BillRepository
import com.taostudio.tapaccounting.data.repository.CategoryRepository
import com.taostudio.tapaccounting.logic.CurrencyManager
import com.taostudio.tapaccounting.logic.InvestmentInterestService
import com.taostudio.tapaccounting.logic.InvestmentInterestWorker
import com.taostudio.tapaccounting.ui.main.SharedYearMonthSession
import com.taostudio.tapaccounting.data.backup.BackupInitHelper
import com.taostudio.tapaccounting.data.backup.BackupCacheCleaner
import com.taostudio.tapaccounting.data.sync.SharedSyncScheduler
import com.taostudio.tapaccounting.data.sync.SharedSyncPolicy
import com.taostudio.tapaccounting.data.sync.SharedMutationHooks
import com.taostudio.tapaccounting.capture.notify.CaptureNotificationSync
import com.taostudio.tapaccounting.capture.notify.CaptureNotifier
import com.taostudio.tapaccounting.capture.parse.AutoAccountingRuleEngine
import com.taostudio.tapaccounting.capture.rule.CaptureLegacyImporter
import com.taostudio.tapaccounting.capture.rule.CaptureRuleBundleBootstrap

class TapApplication : Application() {

    companion object {
        @Volatile
        private var instance: TapApplication? = null

        fun app(): TapApplication =
            instance ?: error("TapApplication has not been initialized yet")
    }

    // 懒加载数据库和 Repository
    val database by lazy { AppDatabase.getDatabase(this) }
    val billRepository by lazy { BillRepository(database.billDao()) }
    val assetRepository by lazy { AssetRepository(database.assetDao()) }
    val categoryRepository by lazy { CategoryRepository(database.categoryDao()) }

    override fun onCreate() {
        super.onCreate()
        instance = this

        // 图标优先从 APK 内置资源加载（远程 CDN 只有明文 HTTP，已被 cleartext 策略拦截）。
        // 必须早于任何图片请求，故同步注册。
        BundledIcons.install(this)

        BackupCacheCleaner.cleanupAtProcessStart(this)
        ProcessExitLogger.onAppCreate(this)
        SharedYearMonthSession.resetToCurrentMonth()
        installCrashHandler()
        CurrencyManager.init(this)
        ChatMarkdownFormatter.init(this)
        InvestmentInterestWorker.schedule(this)

        // 手势服务看门狗：进程被 ColorOS 清掉后靠它自愈（WorkManager 在这台设备上实测可靠）
        OverlayWatchdogWorker.schedule(this)

        // 首次启动：初始化默认备份目录并启用自动备份
        BackupInitHelper.initializeIfNeeded(this)

        // 待记收件箱：通知渠道 + 规则包引导。
        // 优先从已安装插件导出到 filesDir/rule_bundle.json；插件不可用时用 APK 内置规则资产兜底。
        CaptureNotifier.ensureChannel(this)
        // 待记状态任何变化都重算通知栏（敲击悬浮窗、批量入账、拆单、图片记账等路径以前会漏刷）。
        CaptureNotificationSync.start(this)
        CoroutineScope(Dispatchers.IO).launch {
            CaptureRuleBundleBootstrap.ensureImported(this@TapApplication)
            CaptureLegacyImporter.importIfNeeded(this@TapApplication)
            // 老用户已有的待记也算 hook 过；否则全部记完后入口会突然消失。
            com.taostudio.tapaccounting.capture.CaptureEntryGate
                .backfillHookDelivered(this@TapApplication)
            com.taostudio.tapaccounting.capture.data.CaptureEventRepository(
                database.captureEventDao()
            ).trimToLatest(2000)
            AutoAccountingRuleEngine.init(this@TapApplication)
        }

        // 启动时在后台协程检查并执行数据迁移
        CoroutineScope(Dispatchers.IO).launch {
            try {
                MigrationManager.migrateIfNecessary(this@TapApplication, database)
                DataRepair.runIfNeeded(this@TapApplication)
                database.sharedLedgerDao().getAll().forEach { ledger ->
                    if (database.budgetDao().getAllByBookId(ledger.bookId).isNotEmpty()) {
                        database.bookDao().getById(ledger.bookId)?.name?.let { bookName ->
                            Prefs.enableSharedBudgetDisplayDefaultsIfUnset(this@TapApplication, bookName)
                        }
                    }
                }
                SharedMutationHooks.repairMovedSharedBills(database)
                if (SharedSyncPolicy.shouldScheduleSync(database.sharedLedgerDao().getAll().size)) {
                    SharedSyncScheduler.enqueueNow(this@TapApplication)
                }
                InvestmentInterestService.settleDueInterest(database)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Logger.w(this@TapApplication, "AppStartup", "启动期后台任务失败：${e.message}")
            }
        }

        // 后台预热分类图标缓存，确保断网时也能显示
        CoroutineScope(Dispatchers.IO).launch {
            Prefs.ensureCategorySchemaVersion(this@TapApplication)
            JsonUtils.warmUp(this@TapApplication)
            BundledIcons.warmUp(this@TapApplication)
            CategoryIconPreloader.preloadAll(this@TapApplication)
        }

        // P1-3: 后台周期账单检测（低优先级，失败静默忽略）
        CoroutineScope(Dispatchers.IO).launch {
            if (!Prefs.isRecurringAutoDetectEnabled(this@TapApplication)) return@launch
            try {
                com.taostudio.tapaccounting.logic.RecurringBillingService(database)
                    .scanRecentBills(amountTolerance = Prefs.getRecurringDetectAmountTolerance(this@TapApplication))
            } catch (_: Exception) { /* 静默忽略 */ }
        }
    }

    /**
     * 注册全局未捕获异常处理器。
     * 崩溃堆栈会写入 crash_logs.txt（与 app_logs.txt 同目录），
     * 可在 App 内"日志查看器"页面查看和分享。
     * 写完后仍调用系统默认处理器，保证系统崩溃对话框正常弹出。
     */
    private fun installCrashHandler() {
        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                Logger.crash(applicationContext, thread, throwable)
            } catch (_: Exception) {
                // 崩溃处理本身不能再抛异常
            }
            defaultHandler?.uncaughtException(thread, throwable)
        }
    }
}
