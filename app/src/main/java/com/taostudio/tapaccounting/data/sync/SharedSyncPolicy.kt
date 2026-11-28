package com.taostudio.tapaccounting.data.sync

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 所有共享账本共用同一扇门，避免后台任务、页面刷新和手动同步互相重叠。
 * 账本数量很少，串行执行比并发打满 WebDAV 更合适。
 */
class SharedSyncGate {
    private val mutex = Mutex()

    suspend fun <T> run(block: suspend () -> T): T = mutex.withLock { block() }

    companion object {
        val global = SharedSyncGate()
    }
}

object SharedSyncPolicy {
    /** 后台完整远端轮询间隔；ETag 304 保护下几乎 0 流量。 */
    const val BACKGROUND_QUIET_PERIOD_MS = 2 * 60_000L

    enum class BackgroundMode { SKIP, UPLOAD_ONLY, FULL }

    fun backgroundMode(
        pendingUploadCount: Int,
        lastSyncTime: Long,
        now: Long,
        forceFull: Boolean = false,
        hasLastError: Boolean = false
    ): BackgroundMode = when {
        forceFull || hasLastError -> BackgroundMode.FULL
        lastSyncTime <= 0L || now - lastSyncTime >= BACKGROUND_QUIET_PERIOD_MS -> BackgroundMode.FULL
        pendingUploadCount > 0 -> BackgroundMode.UPLOAD_ONLY
        else -> BackgroundMode.SKIP
    }

    fun shouldRunBackgroundSync(pendingUploadCount: Int, lastSyncTime: Long, now: Long): Boolean =
        backgroundMode(pendingUploadCount, lastSyncTime, now) != BackgroundMode.SKIP

    fun shouldRetryWorker(failedLedgerCount: Int, pendingUploadCount: Int): Boolean =
        failedLedgerCount > 0 || pendingUploadCount > 0

    /**
     * 没有共享账本时不应产生任何同步调度：否则每次页面 resume 都会留下
     * 主任务 + 15 秒安全网两条空跑 Worker，纯耗电。
     */
    fun shouldScheduleSync(sharedLedgerCount: Int): Boolean = sharedLedgerCount > 0
}
