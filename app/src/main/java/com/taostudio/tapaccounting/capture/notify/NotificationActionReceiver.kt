package com.taostudio.tapaccounting.capture.notify

import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.widget.Toast
import com.taostudio.tapaccounting.capture.CaptureInboxEvents
import com.taostudio.tapaccounting.capture.bridge.CaptureBridgeClient
import com.taostudio.tapaccounting.capture.bridge.CaptureNoteClassifier
import com.taostudio.tapaccounting.capture.contract.CaptureStatus
import com.taostudio.tapaccounting.capture.contract.ImportItemStatus
import com.taostudio.tapaccounting.capture.data.CaptureRepository
import com.taostudio.tapaccounting.capture.ui.PendingListActivity
import com.taostudio.tapaccounting.capturebridge.CaptureImportService
import com.taostudio.tapaccounting.data.local.AppDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.util.UUID

/**
 * 处理通知栏快捷操作：
 * 1. RemoteInput 直接输入备注（免打开 App）；
 * 2. 「✓ 记这笔」在分类/资产/转入/退款关联齐全时直接入账，不打开 App；
 * 3. 一键标记最新待记为不计。
 */
class NotificationActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context?, intent: Intent?) {
        val ctx = context?.applicationContext ?: return
        val action = intent?.action ?: return
        val captureId = intent.getStringExtra(EXTRA_CAPTURE_ID)?.trim().orEmpty()
        if (captureId.isEmpty()) return

        val pendingResult = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).launch {
            try {
                val repo = CaptureRepository(AppDatabase.getDatabase(ctx).paymentCaptureDao())
                when (action) {
                    ACTION_REPLY_NOTE -> {
                        val remoteBundle = RemoteInput.getResultsFromIntent(intent)
                        val note = remoteBundle?.getCharSequence(KEY_REMOTE_NOTE)?.toString()?.trim().orEmpty()
                        if (note.isNotEmpty()) {
                            val reclassified = withContext(Dispatchers.IO) {
                                repo.updateNoteAndReclassify(ctx, captureId, note)
                            }
                            // 本地备注规则没命中时补一次 AI 归类，和气泡「只存备注」保持一致。
                            val classified = if (reclassified != null &&
                                reclassified.categoryName.isNullOrBlank()
                            ) {
                                withContext(Dispatchers.IO) {
                                    CaptureNoteClassifier.classifyAndApply(
                                        context = ctx,
                                        client = CaptureBridgeClient(ctx),
                                        repository = repo,
                                        captureId = captureId,
                                    )
                                }
                            } else {
                                reclassified
                            }
                            val catHint = classified
                                ?.categoryName
                                ?.takeIf { it.isNotBlank() }
                                ?.let { " → $it" }
                                .orEmpty()
                            Toast.makeText(ctx, "已补备注：$note$catHint", Toast.LENGTH_SHORT).show()
                        }
                    }

                    ACTION_RECORD_CAPTURE -> recordFromNotification(
                        ctx,
                        repo,
                        captureId,
                        intent.getStringExtra(EXTRA_BOOK_NAME),
                    )

                    ACTION_IGNORE_CAPTURE -> {
                        CaptureNotifier.cancelItem(ctx, captureId)
                        withContext(Dispatchers.IO) {
                            repo.updateStatus(captureId, CaptureStatus.IGNORED)
                        }
                        CaptureInboxEvents.notifyChanged()
                        Toast.makeText(ctx, "已标记该笔为不计", Toast.LENGTH_SHORT).show()
                    }
                }
                CaptureNotifier.refreshAll(ctx)
            } finally {
                pendingResult.finish()
            }
        }
    }

    /**
     * 「✓ 记这笔」：永远用数据库里的最新待记（含刚补的备注），
     * 齐全就直接入账；缺东西就打开待记页定位这笔，绝不半截入账。
     */
    private suspend fun recordFromNotification(
        ctx: Context,
        repo: CaptureRepository,
        captureId: String,
        bookSnapshot: String?,
    ) {
        val capture = withContext(Dispatchers.IO) { repo.findById(captureId) }
        if (capture == null) {
            CaptureNotifier.cancelItem(ctx, captureId)
            Toast.makeText(ctx, "这笔待记已不存在", Toast.LENGTH_SHORT).show()
            return
        }
        if (capture.status == CaptureStatus.IGNORED) {
            CaptureNotifier.cancelItem(ctx, captureId)
            Toast.makeText(ctx, "这笔已标记不计，没有入账", Toast.LENGTH_SHORT).show()
            return
        }
        if (capture.splitRequested) {
            openPendingList(ctx, captureId)
            Toast.makeText(ctx, "已勾选拆分记账，请打开逐项确认", Toast.LENGTH_LONG).show()
            return
        }

        val bridgeOk = withContext(Dispatchers.IO) { CaptureBridgeClient(ctx).pingDetail().ok }
        val block = BubbleRecordPolicy.importBlock(capture, bridgeAvailable = bridgeOk)
        if (block != null) {
            openPendingList(ctx, captureId)
            Toast.makeText(ctx, describeBlock(block), Toast.LENGTH_LONG).show()
            return
        }

        val payload = CaptureImportService.captureImportPayload(capture)
        // 通知上展示的账本优先，保证「所见即所记」；不写回待记，不变成永久手动覆盖。
        bookSnapshot?.trim()?.takeIf { it.isNotEmpty() }?.let {
            payload.put("bookName", it)
        }
        val result = withContext(Dispatchers.IO) {
            try {
                CaptureImportService.importBills(
                    ctx,
                    JSONArray().put(payload),
                    UUID.randomUUID().toString(),
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (t: Throwable) {
                null
            }
        }
        val first = result?.optJSONArray("results")?.optJSONObject(0)
        when (first?.optString("status").orEmpty()) {
            ImportItemStatus.CREATED, ImportItemStatus.DUPLICATE -> {
                withContext(Dispatchers.IO) {
                    repo.updateStatus(captureId, CaptureStatus.RECORDED)
                }
                Toast.makeText(ctx, "✓ 已记账", Toast.LENGTH_SHORT).show()
            }

            else -> {
                val error = first?.optString("error").orEmpty()
                    .ifBlank { result?.optString("error").orEmpty() }
                openPendingList(ctx, captureId)
                Toast.makeText(
                    ctx,
                    "入账未完成：${humanizeImportError(error)}",
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
    }

    /** 通知栏里不能提「悬浮窗」，按缺什么说人话。 */
    private fun describeBlock(block: BubbleRecordPolicy.Block): String = when (block) {
        BubbleRecordPolicy.Block.BRIDGE_UNAVAILABLE -> "敲敲记账桥接不可用，已打开待记"
        BubbleRecordPolicy.Block.AMOUNT_MISSING -> "缺金额，已打开待记"
        BubbleRecordPolicy.Block.UNSAFE_BILL_TYPE -> "退款还没关联原账单，已打开待记"
        BubbleRecordPolicy.Block.ASSET_UNMAPPED -> "缺资产，已打开待记"
        BubbleRecordPolicy.Block.MISSING_TO_ASSET -> "缺转入账户，已打开待记"
        BubbleRecordPolicy.Block.POSSIBLE_DUPLICATE -> "可能已记过，请先确认是否重复"
        BubbleRecordPolicy.Block.MISSING_CATEGORY -> "还没有分类，已打开待记"
    }

    /** 缺内容时打开待记页，并带上 captureId 让页面定位这一笔。 */
    private fun openPendingList(ctx: Context, captureId: String) {
        val intent = Intent(ctx, PendingListActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra(CaptureNotifier.EXTRA_OPEN_CAPTURE_INBOX, true)
            putExtra(EXTRA_TARGET_CAPTURE_ID, captureId)
        }
        runCatching { ctx.startActivity(intent) }
    }

    private fun humanizeImportError(rawError: String?): String {
        val code = rawError?.trim().orEmpty()
        return when {
            code.isEmpty() -> "请到待记页检查分类、账户与备注"
            code == "missing_category" -> "缺分类，请手动选择"
            code == "missing_asset" -> "缺资产，请先选择账户"
            code == "missing_to_asset" -> "缺转入账户，请先选择"
            code == "same_asset" -> "转入和转出是同一个账户"
            code == "needs_refund_link" -> "退款还没关联原账单"
            code == "refund_source_not_found" -> "退款原账单已不存在"
            code == "refund_source_not_expense" -> "退款原账单不是支出"
            code.startsWith("category_not_found") -> "分类在敲敲记账里找不到，请重新选择"
            code.startsWith("asset_not_found") -> "账户在敲敲记账里找不到，请重新绑定"
            code.startsWith("currency_mismatch") -> "账单币种和账户币种不一致"
            else -> code
        }
    }

    companion object {
        const val ACTION_REPLY_NOTE = "com.taostudio.tapaccounting.capture.action.REPLY_NOTE"
        const val ACTION_RECORD_CAPTURE = "com.taostudio.tapaccounting.capture.action.RECORD_CAPTURE"
        const val ACTION_IGNORE_CAPTURE = "com.taostudio.tapaccounting.capture.action.IGNORE_CAPTURE"
        const val EXTRA_CAPTURE_ID = "capture_id"
        const val EXTRA_BOOK_NAME = "book_name"
        const val EXTRA_TARGET_CAPTURE_ID = "target_capture_id"
        const val KEY_REMOTE_NOTE = "key_remote_note"
    }
}
