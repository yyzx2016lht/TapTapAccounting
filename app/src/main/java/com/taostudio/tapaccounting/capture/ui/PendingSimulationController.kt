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
 * 设置页调试工具（自 [PendingListActivity] 原样抽出）：模拟支出/收入、规则样本自检。
 * 仅用于调试，不参与真实入账判定。
 */

private const val SAMPLE_WECHAT_PAY =
    """{"mMap":{"description":"使用招商银行储蓄卡(4852)支付￥9.00","source":"微信支付","title":"已支付¥9.00","display_name":"同程旅行","cachedPayTools":"","cachedPayMoney":"","cachedPayShop":"","t":1770696436886}}"""

private val SAMPLES: List<Pair<String, String>> = listOf(
    "样本 1：${CaptureSources.displayName(CaptureSource.WECHAT)}支付 mMap ¥9.00 同程旅行" to SAMPLE_WECHAT_PAY,
)

internal fun PendingListActivity.showCustomSimulateDialog(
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

internal fun PendingListActivity.simulateCapture(
    amountCents: Long = 300L,
    merchant: String = "示例支出",
    note: String? = null,
    source: String = CaptureSource.WECHAT,
    billType: Int = LocalBillType.TYPE_EXPENSE,
    subType: Int = LocalBillType.SUBTYPE_NORMAL,
) {
    val self = this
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
                val repo = CaptureApp.from(self).repository
                repo.insert(
                    payload,
                    transferIncomeDedupEnabled = CapturePrefs.isTransferIncomeDedupEnabled(scopeCtx),
                    transferIncomeDedupWindowMillis = CapturePrefs.getTransferIncomeDedupWindowMillis(scopeCtx),
                )
                val pendingList = repo.listPending(10)
                Pair(payload, pendingList)
            }
            val saved = outcome.second.firstOrNull { it.id == outcome.first.captureId }
            if (saved != null && CapturePrefs.isDetectVibrateEnabled(self)) {
                Utils.vibrate(
                    self,
                    duration = 35L,
                    reason = "capture-simulate",
                    amplitude = 170,
                )
            }
            if (saved != null && CapturePrefs.getPromptMode(self) == CapturePrefs.MODE_BUBBLE) {
                CaptureBubbleManager.showBubble(self, saved, outcome.second.size)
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
internal fun PendingListActivity.simulateIncome() {
    simulateCapture(
        amountCents = 1234L,
        merchant = "微信收款",
        note = null,
        source = CaptureSource.WECHAT,
        billType = LocalBillType.TYPE_INCOME,
    )
}

internal fun PendingListActivity.parseSamples() {
    val self = this
    scope.launch {
        val report = withContext(Dispatchers.IO) {
            SAMPLES.joinToString("\n\n") { (label, raw) -> describeSample(label, raw) }
        }
        AlertDialog.Builder(self)
            .setTitle("规则解析样本")
            .setMessage(report)
            .setPositiveButton("关闭", null)
            .show()
    }
}

internal fun PendingListActivity.describeSample(label: String, rawJson: String): String = try {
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

