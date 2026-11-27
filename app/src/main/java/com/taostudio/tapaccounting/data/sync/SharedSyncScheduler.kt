package com.taostudio.tapaccounting.data.sync

import android.content.Context
import androidx.work.*
import com.taostudio.tapaccounting.data.local.AppDatabase
import java.util.concurrent.TimeUnit

class SharedSyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = try {
        val db = AppDatabase.getDatabase(applicationContext)
        val engine = SharedSyncEngine(applicationContext, db)
        val requestedFullSync = inputData.getBoolean(KEY_FORCE_FULL, false)
        var retryFailedPull = false
        repeat(2) {
            val run = engine.syncAll(forceFull = requestedFullSync || retryFailedPull)
            val pendingUploadCount = db.syncQueueDao().countAll()
            if (!SharedSyncPolicy.shouldRetryWorker(run.failedLedgerCount, pendingUploadCount)) {
                return Result.success()
            }
            retryFailedPull = run.failedLedgerCount > 0
        }
        Result.retry()
    } catch (_: Exception) {
        Result.retry()
    }

    companion object {
        const val KEY_FORCE_FULL = "force_full"
    }
}

object SharedSyncScheduler {
    private const val PRIMARY_WORK = "shared-ledger-sync"
    private const val SAFETY_NET_WORK = "shared-ledger-sync-safety-net"
    private const val FULL_REFRESH_WORK = "shared-ledger-sync-full-refresh"
    private const val FULL_REFRESH_DEBOUNCE_MS = 15_000L
    private const val PRIMARY_UPLOAD_DELAY_SECONDS = 45L
    private const val SAFETY_NET_DELAY_SECONDS = 60L
    private val network = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
    private var lastFullRefreshEnqueuedAt = 0L

    fun enqueueNow(context: Context) {
        val workManager = WorkManager.getInstance(context)
        workManager.enqueueUniqueWork(
            PRIMARY_WORK,
            ExistingWorkPolicy.KEEP,
            request(initialDelaySeconds = PRIMARY_UPLOAD_DELAY_SECONDS)
        )
        // KEEP can ignore a request arriving while the primary worker is finishing.
        // A replaceable delayed tail coalesces bursts and guarantees one pass after
        // the final mutation without increasing WebDAV traffic during the quiet period.
        workManager.enqueueUniqueWork(
            SAFETY_NET_WORK,
            ExistingWorkPolicy.REPLACE,
            request(initialDelaySeconds = SAFETY_NET_DELAY_SECONDS)
        )
    }

    /** Coalesced user-visible refresh; the global gate still serializes it with uploads. */
    @Synchronized
    fun enqueueFullNow(context: Context) {
        val now = System.currentTimeMillis()
        if (now - lastFullRefreshEnqueuedAt < FULL_REFRESH_DEBOUNCE_MS) return
        lastFullRefreshEnqueuedAt = now
        WorkManager.getInstance(context).enqueueUniqueWork(
            FULL_REFRESH_WORK,
            ExistingWorkPolicy.KEEP,
            request(initialDelaySeconds = 0, forceFull = true)
        )
    }

    private fun request(initialDelaySeconds: Long, forceFull: Boolean = false): OneTimeWorkRequest =
        OneTimeWorkRequestBuilder<SharedSyncWorker>()
            .setConstraints(network)
            .setInputData(workDataOf(SharedSyncWorker.KEY_FORCE_FULL to forceFull))
            .setInitialDelay(initialDelaySeconds, TimeUnit.SECONDS)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS)
            .build()

    fun cancelPending(context: Context) {
        WorkManager.getInstance(context).apply {
            cancelUniqueWork(PRIMARY_WORK)
            cancelUniqueWork(SAFETY_NET_WORK)
            cancelUniqueWork(FULL_REFRESH_WORK)
        }
    }
}
