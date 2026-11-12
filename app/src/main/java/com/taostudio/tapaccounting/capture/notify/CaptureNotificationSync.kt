package com.taostudio.tapaccounting.capture.notify

import android.content.Context
import com.taostudio.tapaccounting.capture.CaptureInboxEvents
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch

/**
 * 通知栏待记的单一刷新入口。
 *
 * 以前只有通知栏按钮、待记页、气泡各自记得调 [CaptureNotifier.refreshAll]；
 * 敲击悬浮窗记账（[com.taostudio.tapaccounting.logic.AccountingFormController]）、
 * 悬浮窗批量/拆单（[com.taostudio.tapaccounting.capturebridge.OverlayPendingCaptureController]）、
 * 图片记账等路径只推进数据库状态，不刷新通知，汇总通知（ongoing）就一直挂在状态栏。
 *
 * 这里订阅 [CaptureInboxEvents.changes]，所有待记状态变化都统一重算一次通知；
 * 各处已有的显式刷新保留即可（幂等）。
 */
object CaptureNotificationSync {

    @Volatile
    private var started = false

    @Synchronized
    fun start(context: Context) {
        if (started) return
        started = true
        val app = context.applicationContext ?: context
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        scope.launch {
            // 批量入账会连续发多次变化信号，conflate 只保留最新一次重算。
            CaptureInboxEvents.changes.conflate().collect {
                runCatching { CaptureNotifier.refreshAll(app) }
            }
        }
    }
}
