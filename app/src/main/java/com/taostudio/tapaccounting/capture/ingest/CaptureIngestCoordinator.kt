package com.taostudio.tapaccounting.capture.ingest

import android.content.Context
import android.util.Log
import com.taostudio.tapaccounting.BuildConfig
import com.taostudio.tapaccounting.Utils
import com.taostudio.tapaccounting.capture.contract.CaptureContract
import com.taostudio.tapaccounting.capture.contract.CapturePayload
import com.taostudio.tapaccounting.capture.contract.CaptureStatus
import com.taostudio.tapaccounting.capture.contract.LocalBillType
import com.taostudio.tapaccounting.capture.data.CaptureEventRepository
import com.taostudio.tapaccounting.capture.data.CaptureMerchant
import com.taostudio.tapaccounting.capture.data.CapturePrefs
import com.taostudio.tapaccounting.capture.data.CaptureRepository
import com.taostudio.tapaccounting.capture.data.CaptureTypeRules
import com.taostudio.tapaccounting.capture.data.FilteredCaptureStore
import com.taostudio.tapaccounting.capture.data.PaymentCapture
import com.taostudio.tapaccounting.capture.notify.CaptureNotifier
import com.taostudio.tapaccounting.capture.parse.AutoAccountingRuleEngine
import com.taostudio.tapaccounting.capture.parse.CaptureRuleMatcher
import com.taostudio.tapaccounting.capture.refund.RefundSignalDetector
import com.taostudio.tapaccounting.capture.rule.CaptureRuleBundleBootstrap
import com.taostudio.tapaccounting.data.local.AppDatabase
import com.taostudio.tapaccounting.data.local.entity.Asset
import com.taostudio.tapaccounting.data.local.entity.Bill
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * 主应用侧的唯一待记入库入口。
 *
 * 流程与插件版 `CaptureIngestHandler` 保持一致：规则解析 → 资产映射 → 去重 → 落库 → 通知。
 * 区别是这里不再有跨进程桥接：通知直接读本地 DB，入账由主应用自己的
 * [com.taostudio.tapaccounting.capturebridge.CaptureImportService] 完成。
 *
 * P1 过渡期默认静默（见 [CapturePrefs.getPromptMode]），旧插件仍然负责它自己的气泡/通知；
 * 主应用只做双写落库，避免同一条支付弹两次。
 */
internal object CaptureIngestCoordinator {

    private const val TAG = "TapCaptureIngestApp"
    private const val DEDUP_TTL_MS = 60_000L
    private const val MAX_SEEN = 512
    private const val POSSIBLE_DUPLICATE_WINDOW_MS = 5 * 60_000L

    private val ingestMutex = Mutex()
    private val recentIngestedIds = ConcurrentHashMap<String, Long>()
    private val eventInsertCounter = AtomicInteger(0)
    private var bubbleJob: Job? = null
    private val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    suspend fun ingest(context: Context, token: String?, payloadJson: String?): String {
        val expectedToken = BuildConfig.CAPTURE_INGEST_TOKEN
        if (expectedToken.isBlank() || token != expectedToken) {
            return ackError("invalid token")
        }
        if (payloadJson.isNullOrBlank()) {
            return ackError("missing payload")
        }

        val app = context.applicationContext ?: context
        return try {
            val payload = CapturePayloadParser.parse(payloadJson)
            ingestMutex.withLock {
                val now = System.currentTimeMillis()
                recentIngestedIds[payload.captureId]?.let { previous ->
                    if (now - previous < DEDUP_TTL_MS) {
                        CaptureRelayAck.ack(payload.captureId)
                        return@withLock ackOk(payload.captureId, inserted = false, count = 0)
                    }
                }
                if (recentIngestedIds.size > MAX_SEEN) {
                    // 先清过期，仍超限则按时间淘汰最旧，保证 MAX_SEEN 硬上限生效。
                    recentIngestedIds.entries.removeAll { now - it.value > DEDUP_TTL_MS }
                    if (recentIngestedIds.size > MAX_SEEN) {
                        recentIngestedIds.entries
                            .sortedBy { it.value }
                            .take(recentIngestedIds.size - MAX_SEEN)
                            .forEach { recentIngestedIds.remove(it.key) }
                    }
                }

                AutoAccountingRuleEngine.init(app)
                // 主 APK 不内置规则包；首次入库前确保已经从插件/文件导入。
                CaptureRuleBundleBootstrap.ensureImported(app)

                val analysis = enrichWithRules(payload)
                val db = AppDatabase.getDatabase(app)
                val creditCardNames = runCatching {
                    db.assetDao().getAllAssetsList()
                        .filter { it.assetCategory == Asset.CATEGORY_CREDIT_CARD }
                        .map { it.name }
                }.getOrDefault(emptyList())
                // 充值账户（公交卡/话费/储值卡）用于识别“充值到账 + 付款支出”的转账合并。
                val rechargeAssetNames = runCatching {
                    db.assetDao().getAllAssetsList()
                        .filter { it.assetCategory == Asset.CATEGORY_RECHARGE }
                        .map { it.name }
                        .toSet()
                }.getOrDefault(emptySet())
                val enriched = analysis.payload?.let { item ->
                    val mappedAsset = item.assetName
                        ?: CaptureRuleMatcher.resolveAssetName(app, item.paymentMethodRaw)
                    val mappedToAsset = item.toAssetName?.let { rawTo ->
                        CaptureRuleMatcher.resolveAssetName(app, rawTo) ?: rawTo
                    }
                    // 分类只认用户备注/规则/AI；hook 入库不推断分类。
                    item.copy(
                        assetName = mappedAsset,
                        toAssetName = mappedToAsset,
                        // 转入花呗/白条/月付等信用卡账户的“转账”就是还款：
                        // 规则或气泡只给 2/0 时在这里纠正，避免落成普通转账。
                        subType = CaptureTypeRules.correctedSubTypeForCreditCardTarget(
                            billType = item.billType,
                            subType = item.subType,
                            toAssetName = mappedToAsset,
                            creditCardNames = creditCardNames,
                        ),
                        categoryName = null,
                        status = CaptureStatus.PENDING,
                        channel = item.channel ?: analysis.channel,
                    )
                }

                val repository = CaptureRepository(db.paymentCaptureDao())
                val eventRepository = CaptureEventRepository(db.captureEventDao())

                // 退款状态消息本身没有资产；如果原转账是银行卡，不能默认成零钱。
                val resolvedEnriched = enriched?.let { item ->
                    val txn = item.sourceTxnId
                    if (item.subType == LocalBillType.SUBTYPE_REFUND &&
                        txn != null &&
                        txn.endsWith(":4")
                    ) {
                        val base = txn.removeSuffix(":4")
                        val original = db.paymentCaptureDao()
                            .findBySourceTxn(item.source, "$base:1")
                        RefundAssetInheritance.inherit(item, original)
                    } else {
                        item
                    }
                }?.let { item ->
                    // 规则没识别退款时，用原文兜底；排除返利/返现/红包。
                    RefundSignalDetector.apply(item, ruleName = analysis.ruleName)
                }

                // 未命中规则的事件也可以进历史，但必须有金额：
                // - 规则命中 / 插件已解析金额 → 保留；
                // - 银行/通知里的 `交易金额:26.61`、`￥12.34` 等文本金额 → 保留，方便补规则；
                // - 普通聊天没有金额 → 不落库，避免把历史塞满。
                // 表内只保留最近 2000 条。
                val rawJson = payload.rawJson
                val knownAmountCents = resolvedEnriched?.amountCents ?: payload.amountCents
                val allowlisted = !rawJson.isNullOrBlank() && runCatching {
                    FilteredCaptureStore.matchesAllowlist(
                        app,
                        payload.source,
                        resolvedEnriched?.merchant ?: payload.merchant,
                        rawJson,
                    )
                }.getOrDefault(false)
                val worthHistory = analysis.matched ||
                    enriched != null ||
                    (knownAmountCents ?: 0L) > 0L ||
                    RawAmountDetector.hasAmount(rawJson) ||
                    allowlisted
                if (!rawJson.isNullOrBlank()) {
                    if (worthHistory) {
                        eventRepository.insert(
                            source = payload.source,
                            rawType = payload.rawType,
                            rawJson = rawJson,
                            receivedAt = payload.capturedAt,
                            matched = analysis.matched,
                            ruleName = analysis.ruleName,
                            autoType = analysis.autoType,
                            localType = resolvedEnriched?.billType ?: payload.billType,
                            localSubType = resolvedEnriched?.subType ?: payload.subType,
                            amountCents = resolvedEnriched?.amountCents ?: payload.amountCents,
                            merchant = resolvedEnriched?.merchant ?: payload.merchant,
                            categoryName = null,
                            channel = analysis.channel,
                        )
                        // 原始报文只做诊断，保留最近 2000 条，避免 JSON 无限占空间。
                        if (eventInsertCounter.incrementAndGet() % 100 == 0) {
                            runCatching { eventRepository.trimToLatest(2000) }
                        }
                    } else {
                        runCatching {
                            FilteredCaptureStore.record(
                                app,
                                source = payload.source,
                                rawType = payload.rawType,
                                rawJson = rawJson,
                                merchant = payload.merchant,
                                receivedAt = payload.capturedAt,
                                reason = "未命中规则且未识别到金额",
                            )
                        }.onFailure {
                            Log.w(TAG, "record filtered event failed: ${it.message}")
                        }
                    }
                }

                val outcome = resolvedEnriched?.let {
                    repository.insert(
                        it,
                        transferIncomeDedupEnabled = CapturePrefs.isTransferIncomeDedupEnabled(app),
                        transferIncomeDedupWindowMillis = CapturePrefs.getTransferIncomeDedupWindowMillis(app),
                        ruleName = analysis.ruleName,
                        rechargeAssetNames = rechargeAssetNames,
                    )
                }
                // 手动关联：入库后不自动猜原账单，等待用户在气泡/待记页选择。
                val onlyExpense = CapturePrefs.isOnlyExpense(app)
                val pendingItems = repository.listPending(50, onlyExpense = onlyExpense)
                val count = pendingItems.size

                if (outcome != null && outcome.inserted) {
                    if (CapturePrefs.isDetectVibrateEnabled(app)) {
                        Utils.vibrate(
                            app,
                            duration = 35L,
                            reason = "capture-detect",
                            amplitude = 170,
                        )
                    }
                    maybeNotify(app, pendingItems)
                    maybeCheckPossibleDuplicate(app, outcome.capture)
                } else if (outcome != null && outcome.mergedIntoRecorded) {
                    // 晚到的重复报文被已记账的父单吸收：给一次轻提示，避免用户以为漏记。
                    runCatching { CaptureNotifier.showMergeHint(app, outcome.capture) }
                        .onFailure { Log.w(TAG, "merge hint failed: ${it.message}") }
                }

                val ack = if (outcome == null) {
                    ackIgnored(payload.captureId, count)
                } else {
                    ackOk(outcome.capture.id, outcome.inserted, count)
                }
                CaptureRelayAck.ack(payload.captureId)
                // 幂等标记必须在写库成功（或 outcome == null 已 ACK）之后：
                // DB 以 captureId 为主键幂等，第一次写库失败时不标记，
                // 重试会重新走写库由主键兜底，不会被缓存直接 ACK 丢账。
                // 并发重复投递由 ingestMutex 串行化：第一个成功后第二个才会看到标记。
                recentIngestedIds[payload.captureId] = System.currentTimeMillis()
                ack
            }
        } catch (t: Throwable) {
            Log.w(TAG, "ingest failed", t)
            ackError(t.message ?: t.javaClass.simpleName)
        }
    }

    private fun maybeNotify(app: Context, pendingItems: List<PaymentCapture>) {
        val bubbleEnabled = CapturePrefs.isBubbleEnabled(app)
        val notifEnabled = CapturePrefs.isNotificationEnabled(app)
        if (!bubbleEnabled && !notifEnabled) {
            return
        }

        if (notifEnabled) {
            CaptureNotifier.refreshWithItems(app, pendingItems)
        }

        if (bubbleEnabled) {
            val latest = pendingItems.firstOrNull()
            if (latest == null ||
                !com.taostudio.tapaccounting.capture.notify.CaptureBubbleManager
                    .canDrawOverlays(app)
            ) {
                if (!notifEnabled) {
                    CaptureNotifier.refreshWithItems(app, pendingItems)
                }
                return
            }
            // 屏幕上已经有气泡：完整卡片只更新笔数；胶囊态先 pulse，再弹最新一笔摘要。
            val bubble = com.taostudio.tapaccounting.capture.notify.CaptureBubbleManager
            var peeking = false
            if (bubble.isShowing()) {
                bubble.updatePendingCount(pendingItems.size)
                if (bubble.isPeeking()) {
                    bubble.pulsePeek(app)
                    peeking = true
                } else {
                    return
                }
            }
            // 同一笔支付可能连续到达 WCDB/AppMessage/到账通知多条事件；
            // 450ms 内只保留最后一次，避免一个动作连弹多个气泡。
            // 胶囊态多等一点，先让 1.35 倍 pulse + 「新待记」文案演完再顶掉它。
            bubbleJob?.cancel()
            bubbleJob = bgScope.launch {
                delay(if (peeking) 700L else 450L)
                val intent = android.content.Intent(
                    app,
                    com.taostudio.tapaccounting.OverlayService::class.java,
                ).apply {
                    action = com.taostudio.tapaccounting.OverlayService.ACTION_SHOW_CAPTURE_BUBBLE
                    putExtra(
                        com.taostudio.tapaccounting.OverlayService.EXTRA_CAPTURE_ID,
                        latest.id,
                    )
                }
                // 后台起 FGS 可能被 ROM 拒绝；失败时至少保留通知，不静默丢提醒。
                runCatching {
                    com.taostudio.tapaccounting.OverlayService.startCompat(app, intent)
                }.onFailure {
                    Log.w(TAG, "start bubble service failed: ${it.message}")
                    if (!notifEnabled) {
                        CaptureNotifier.refreshWithItems(app, pendingItems)
                    }
                }
            }
        }
    }

    private fun maybeCheckPossibleDuplicate(app: Context, capture: PaymentCapture) {
        val amountCents = capture.amountCents ?: return
        if (amountCents <= 0L) return
        bgScope.launch {
            val matched = runCatching {
                hasRecentMatchingBill(app, capture)
            }.getOrDefault(false)
            if (!matched) return@launch
            runCatching {
                val repository = CaptureRepository(AppDatabase.getDatabase(app).paymentCaptureDao())
                val current = repository.findById(capture.id)
                if (current != null && current.status == CaptureStatus.PENDING) {
                    repository.updateStatus(capture.id, CaptureStatus.POSSIBLE_DUPLICATE)
                }
            }.onFailure {
                Log.w(TAG, "possible duplicate check failed: ${it.message}")
            }
        }
    }

    private suspend fun hasRecentMatchingBill(
        context: Context,
        capture: PaymentCapture,
    ): Boolean {
        val amountCents = capture.amountCents ?: return false
        if (amountCents <= 0L) return false
        val startTime = capture.paidAt - POSSIBLE_DUPLICATE_WINDOW_MS
        val endTime = capture.paidAt + POSSIBLE_DUPLICATE_WINDOW_MS
        val db = AppDatabase.getDatabase(context)
        val bills = db.billDao().getBillsBetweenTimesList(startTime, endTime)
        if (!CaptureBillMatch.matches(bills, amountCents)) return false

        // 账单本身没有商户字段，回查同一时间窗内已入账的待记：
        // 只有全部已入账记录都和本次商户明显不同，才确认是另一笔同金额消费。
        val recorded = db.paymentCaptureDao().findPotentialDuplicates(
            amountCents = amountCents,
            startTime = startTime,
            endTime = endTime,
            statuses = listOf(CaptureStatus.RECORDED),
        ).filter { it.id != capture.id }
        return CaptureBillMatch.hasPossiblySameRecord(
            recorded = recorded,
            incoming = capture,
        )
    }

    private data class Enriched(
        val payload: CapturePayload?,
        val matched: Boolean,
        val ruleName: String?,
        val autoType: String?,
        val channel: String?,
    )

    /** 插件缓存可能把上一笔的收款方带进来；原始报文里的 display_name 更可信。 */
    private fun withDisplayMerchant(payload: CapturePayload): CapturePayload {
        val display = CaptureMerchant.rawDisplayName(payload.rawJson)
            ?.takeIf { CaptureMerchant.isUsable(it) }
            ?: return payload
        return if (display == payload.merchant) payload else payload.copy(merchant = display)
    }

    private fun enrichWithRules(payload: CapturePayload): Enriched {
        val raw = payload.rawJson
        if (raw.isNullOrBlank()) {
            return Enriched(payload, matched = false, ruleName = null, autoType = null, channel = null)
        }

        val outcome = try {
            AutoAccountingRuleEngine.parse(payload.source, payload.rawType, raw)
        } catch (t: Throwable) {
            Log.w(TAG, "rule engine failed", t)
            return Enriched(
                payload.takeIf { it.billType != null }?.let(::withDisplayMerchant),
                matched = false,
                ruleName = null,
                autoType = null,
                channel = null,
            )
        }

        return when (outcome) {
            is AutoAccountingRuleEngine.ParseOutcome.NoMatch -> {
                if (payload.billType == null) {
                    Log.i(TAG, "rule no match, no pending bill (raw kept only when it contains an amount)")
                    Enriched(null, matched = false, ruleName = null, autoType = null, channel = null)
                } else {
                    Log.i(TAG, "rule no match, keep explicit type=${payload.billType}")
                    Enriched(
                        withDisplayMerchant(payload),
                        matched = false,
                        ruleName = null,
                        autoType = null,
                        channel = null,
                    )
                }
            }

            is AutoAccountingRuleEngine.ParseOutcome.Matched -> {
                val parsed = outcome.rule
                val updatedRawJson = if (parsed.feeCents > 0L) {
                    runCatching {
                        JSONObject(raw).put("_parsedFeeCents", parsed.feeCents).toString()
                    }.getOrDefault(payload.rawJson)
                } else {
                    payload.rawJson
                }
                val enriched = withDisplayMerchant(payload.copy(
                    amountCents = parsed.amountCents,
                    paidAt = parsed.paidAt.takeIf { it > 0L } ?: payload.paidAt,
                    merchant = parsed.merchant ?: payload.merchant,
                    paymentMethodRaw = parsed.accountNameFrom ?: payload.paymentMethodRaw,
                    toAssetName = parsed.accountNameTo ?: payload.toAssetName,
                    currency = parsed.currency,
                    billType = parsed.localType ?: payload.billType,
                    subType = parsed.localSubType ?: payload.subType,
                    needsRefundLink =
                        if (parsed.localType != null) parsed.needsRefundLink else payload.needsRefundLink,
                    rawJson = updatedRawJson,
                    ruleVersion = AutoAccountingRuleEngine.RULE_VERSION,
                    needsAmount = false,
                    channel = parsed.channel ?: payload.channel,
                ))
                Log.i(
                    TAG,
                    "rule matched rule=${parsed.ruleName} auto=${parsed.type} " +
                        "local=${parsed.localType ?: "-"}/${parsed.localSubType ?: "-"} " +
                        "refundLink=${enriched.needsRefundLink} amount=${parsed.amountCents}",
                )
                Enriched(
                    payload = enriched,
                    matched = true,
                    ruleName = parsed.ruleName,
                    autoType = parsed.type,
                    channel = parsed.channel,
                )
            }
        }
    }

    private fun ackOk(captureId: String, inserted: Boolean, count: Int): String =
        JSONObject()
            .put("ok", true)
            .put("contractVersion", CaptureContract.VERSION)
            .put("captureId", captureId)
            .put("duplicate", !inserted)
            .put("count", count)
            .toString()

    private fun ackIgnored(captureId: String, count: Int): String =
        JSONObject()
            .put("ok", true)
            .put("contractVersion", CaptureContract.VERSION)
            .put("captureId", captureId)
            .put("ignored", true)
            .put("count", count)
            .toString()

    private fun ackError(message: String): String =
        JSONObject()
            .put("ok", false)
            .put("contractVersion", CaptureContract.VERSION)
            .put("error", message)
            .toString()
}
