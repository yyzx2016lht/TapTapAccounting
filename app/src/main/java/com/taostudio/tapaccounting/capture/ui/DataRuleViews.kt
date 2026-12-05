package com.taostudio.tapaccounting.capture.ui

import android.app.Activity
import android.view.Gravity
import android.view.View
import android.widget.TextView
import android.widget.Toast
import com.taostudio.tapaccounting.capture.data.RuleBundleCodec
import com.taostudio.tapaccounting.capture.data.RuleBundleStore
import com.taostudio.tapaccounting.capture.parse.AutoAccountingRuleEngine
import com.taostudio.tapaccounting.capture.parse.RuleJsBuilder
import kotlinx.coroutines.CoroutineScope
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 规则页 -> 数据规则分段。
 *
 * 系统规则只读（可测试、可复制、可启停）；用户规则可编辑/删除。
 * 新建/编辑弹窗按字段生成 AutoAccounting 规则 JS，也可直接改原始 JS。
 */
internal class DataRuleViews(
    internal val activity: Activity,
    internal val scope: CoroutineScope,
    internal val onDataChanged: () -> Unit,
    internal val onExport: () -> Unit = {},
    internal val onImport: () -> Unit = {},
) {
    /** 当规则包结构发生增删改同步时通知宿主更新快照，避免整页重刷。 */
    var onRuleBundleMutated: ((RuleBundleCodec.Bundle) -> Unit)? = null
    internal val density = activity.resources.displayMetrics.density
    internal val dateFormat = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
    internal var visibleLimit = 50
    /** 本页当前的规则包副本：启停/增删改同步只改这里，不整页 reload。 */
    internal var currentBundle: RuleBundleCodec.Bundle? = null
    /** 局部更新回调：只刷新页头/分类计数，不重建整页。 */
    internal var onLocalBundleChanged: (() -> Unit)? = null
    /** 规则增删改/同步后的局部更新回调：刷新页头、分类计数与当前筛选列表。 */
    internal var onLocalBundleStructureChanged: (() -> Unit)? = null
    internal var isBundleViewAttached: () -> Boolean = { false }

    internal fun dp(value: Int): Int = (value * density + 0.5f).toInt()

    enum class RuleCategory(val id: String, val title: String) {
        ALL("all", "全部"),
        USER("user", "我的规则"),
        WECHAT("wechat", "微信"),
        ALIPAY("alipay", "支付宝"),
        SMS("sms", "短信动账"),
        BANK("bank", "手机银行"),
        COMMERCE("commerce", "电商生活"),
        UNIONPAY("unionpay", "云闪付/数币"),
        OTHER("other", "其他");

        fun matches(rule: RuleBundleCodec.Rule): Boolean {
            if (this == ALL) return true
            if (this == USER) return rule.isUser
            if (rule.isUser) return false
            val app = rule.app.lowercase(Locale.US)
            return when (this) {
                WECHAT -> app == "com.tencent.mm"
                ALIPAY -> app == "com.eg.android.alipaygphone"
                SMS -> app == "com.android.phone"
                UNIONPAY -> app == "com.unionpay" || app == "cn.gov.pbc.dcep" || app.contains("wallet") || app.contains("tsmclient")
                BANK -> app.contains("bank") || app.contains("cmb") || app.contains("icbc") || app.contains("chinamworld") || app.contains("spdb") || app.contains("yitong") || app.contains("cib")
                COMMERCE -> app.contains("meituan") || app.contains("jd") || app.contains("jingdong") || app.contains("pinduoduo") || app.contains("didi") || app.contains("aweme") || app.contains("lifeservices")
                OTHER -> !WECHAT.matches(rule) && !ALIPAY.matches(rule) && !SMS.matches(rule) && !UNIONPAY.matches(rule) && !BANK.matches(rule) && !COMMERCE.matches(rule)
                else -> false
            }
        }
    }


    internal fun updateLocalRuleEnabled(rule: RuleBundleCodec.Rule, enabled: Boolean) {
        val bundle = currentBundle ?: return
        val updated = bundle.copy(
            rules = bundle.rules.map {
                if (it.systemRuleName == rule.systemRuleName) it.copy(enabled = enabled) else it
            },
        )
        currentBundle = updated
        onRuleBundleMutated?.invoke(updated)
        onLocalBundleChanged?.invoke()
    }

    internal fun bundleSourceLine(bundle: RuleBundleCodec.Bundle): String {
        val source = when (bundle.source) {
            RuleBundleCodec.SOURCE_BUILTIN -> "APK 内置规则"
            RuleBundleCodec.SOURCE_LOCAL -> "本机规则（同步/自定义）"
            RuleBundleCodec.SOURCE_IMPORT -> "导入的规则文件"
            else -> bundle.sourceLabel
        }
        return if (bundle.date > 0L) {
            "来源：$source · 更新于 ${dateFormat.format(Date(bundle.date))}"
        } else {
            "来源：$source · 尚未生成本机规则文件，同步/新建后自动生成"
        }
    }

    // ════════════════════════════════════════════════════════
    //  对外入口：实现位于 DataRuleCatalogAndChips / DataRuleEditorDialogs / DataRuleSectionRenderer
    // ════════════════════════════════════════════════════════

    fun buildDataRuleTab(bundle: RuleBundleCodec.Bundle): View = renderDataRuleTab(bundle)

    internal fun syncFromLocal() = syncFromLocalImpl()

    internal fun copyAsMine(
        rule: RuleBundleCodec.Rule,
        bundle: RuleBundleCodec.Bundle,
        editAfter: Boolean = false,
    ) = copyAsMineImpl(rule, bundle, editAfter)

    internal fun editRule(rule: RuleBundleCodec.Rule, bundle: RuleBundleCodec.Bundle) = editRuleImpl(rule, bundle)

    internal fun copyAndEdit(rule: RuleBundleCodec.Rule, bundle: RuleBundleCodec.Bundle) = copyAndEditImpl(rule, bundle)

    internal fun showRuleFormForSample(
        sampleJson: String,
        targetApp: String? = null,
        targetType: String? = null,
        targetName: String? = null,
        presetForm: RuleJsBuilder.RuleForm? = null,
        aiNotice: String? = null,
        testResult: AutoAccountingRuleEngine.RuleTestResult? = null,
        bundle: RuleBundleCodec.Bundle = RuleBundleStore.load(activity),
    ) = showRuleFormForSampleImpl(sampleJson, targetApp, targetType, targetName, presetForm, aiNotice, testResult, bundle)

    internal fun generateRuleWithAi(
        sampleJson: String,
        targetApp: String? = null,
        targetType: String? = null,
        userInstruction: String? = null,
        currentPattern: String? = null,
        bundle: RuleBundleCodec.Bundle = RuleBundleStore.load(activity),
    ) = generateRuleWithAiImpl(sampleJson, targetApp, targetType, userInstruction, currentPattern, bundle)

    internal fun buildEmptyHint(text: String): View = TextView(activity).apply {
        this.text = text
        textSize = 13f
        gravity = Gravity.CENTER
        setTextColor(CaptureUi.textMuted(activity))
        setPadding(dp(16), dp(24), dp(16), dp(24))
    }

    /** JSONObject 没有公开的复制构造，用序列化做一次隔离，避免副本与源共享 meta。 */
    internal fun copyJson(source: org.json.JSONObject): org.json.JSONObject =
        org.json.JSONObject(source.toString())

    internal fun toast(message: String) {
        Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
    }
}
