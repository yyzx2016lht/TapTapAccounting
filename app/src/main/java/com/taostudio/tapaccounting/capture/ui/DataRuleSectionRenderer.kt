package com.taostudio.tapaccounting.capture.ui

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Typeface
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.taostudio.tapaccounting.capture.CaptureApp
import com.taostudio.tapaccounting.capture.data.CaptureEvent
import com.taostudio.tapaccounting.capture.data.RuleBundleCodec
import com.taostudio.tapaccounting.capture.data.RuleBundleStore
import com.taostudio.tapaccounting.capture.history.AutoAccountingRuleSync
import com.taostudio.tapaccounting.capture.parse.AutoAccountingRuleEngine
import com.taostudio.tapaccounting.capture.parse.RuleJsBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

// ════════════════════════════════════════════════════════
//  同步 / 复制 / 删除
// ════════════════════════════════════════════════════════

internal fun DataRuleViews.syncFromLocalImpl() {
    val progress = AlertDialog.Builder(activity)
        .setTitle("正在同步本机规则")
        .setMessage("正在读取自动记账 127.0.0.1:52045 的数据规则与 common 脚本…")
        .setCancelable(false)
        .create()
    progress.show()

    scope.launch {
        val result = try {
            AutoAccountingRuleSync.sync(activity)
        } catch (t: Throwable) {
            AutoAccountingRuleSync.Result(
                success = false,
                error = "同步失败：${t.message ?: t.javaClass.simpleName}\n\n请先打开自动记账。",
            )
        } finally {
            runCatching { progress.dismiss() }
        }
        if (result.success) {
            AlertDialog.Builder(activity)
                .setTitle("同步成功")
                .setMessage(
                    "已同步 ${result.ruleCount} 条系统规则。\n" +
                        "保留我的自定义规则 ${result.userCount} 条。\n" +
                        "common 脚本 ${result.commonChars} 字符，分类脚本 ${result.categoryChars} 字符。\n\n" +
                        "规则已立即生效，不需要重启 App。",
                )
                .setPositiveButton("好的", null)
                .show()
            reloadBundleAndRefreshInPlace()
        } else {
            AlertDialog.Builder(activity)
                .setTitle("同步失败")
                .setMessage(result.error ?: "请先打开自动记账，再重试。")
                .setPositiveButton("知道了", null)
                .show()
        }
    }
}

internal fun DataRuleViews.copyAsMineImpl(
    rule: RuleBundleCodec.Rule,
    bundle: RuleBundleCodec.Bundle,
    editAfter: Boolean = false,
) {
    val newName = nextRuleName(bundle, RuleJsBuilder.newRuleName())
    val copy = rule.copy(
        systemRuleName = newName,
        js = RuleJsBuilder.renameRuleVariable(rule.js, rule.systemRuleName, newName),
        name = "${rule.name}（副本）",
        source = RuleBundleCodec.SOURCE_USER,
        creator = RuleBundleCodec.CREATOR_USER,
        enabled = true,
        id = 0L,
        updateAt = System.currentTimeMillis(),
        meta = rule.meta?.let { copyJson(it) },
    )
    persistRule(copy, "已复制为我的规则") {
        if (editAfter) openRuleEditor(copy, bundle)
    }
}

internal fun DataRuleViews.editRuleImpl(rule: RuleBundleCodec.Rule, bundle: RuleBundleCodec.Bundle) {
    openRuleEditor(rule, bundle)
}

internal fun DataRuleViews.copyAndEditImpl(rule: RuleBundleCodec.Rule, bundle: RuleBundleCodec.Bundle) {
    copyAsMine(rule, bundle, editAfter = true)
}

internal fun DataRuleViews.openRuleEditor(rule: RuleBundleCodec.Rule, bundle: RuleBundleCodec.Bundle) {
    if (RuleJsBuilder.RuleForm.fromMeta(rule.meta) != null) {
        scope.launch {
            val sample = recentEventForRule(rule)?.rawJson
            showRuleForm(rule, bundle, sampleJson = sample)
        }
    } else {
        showJsRuleSettings(rule, bundle)
    }
}

internal suspend fun DataRuleViews.recentEventForRule(rule: RuleBundleCodec.Rule): CaptureEvent? =
    withContext(Dispatchers.IO) {
        runCatching {
            val events = CaptureApp.from(activity).eventRepository.listRecent(200)
                .filter { candidate ->
                    AutoAccountingRuleEngine.packageForSource(candidate.source)
                        ?.equals(rule.app, ignoreCase = true) == true &&
                        candidate.rawType.equals(rule.type, ignoreCase = true)
                }
            val needsMMap = rule.js.contains("parseWechat") ||
                (rule.type == RuleBundleCodec.TYPE_DATA &&
                    rule.app.contains("tencent", ignoreCase = true) &&
                    (rule.name.contains("退款") || rule.name.contains("支付") || rule.name.contains("消费")))
            val prefersTransfer = rule.name.contains("转账") || rule.name.contains("红包")
            val titles = RuleJsBuilder.extractWechatTitles(rule.js).orEmpty()
            events.firstOrNull { event ->
                val mMap = runCatching {
                    JSONObject(event.rawJson).optJSONObject("mMap")
                }.getOrNull()
                if (needsMMap && mMap == null) return@firstOrNull false
                if (prefersTransfer &&
                    !event.rawJson.contains("\"type\":\"transfer\"") &&
                    !event.rawJson.contains("\"type\":\"red_package\"") &&
                    !event.rawJson.contains("\"type\":\"aa\"")
                ) {
                    return@firstOrNull false
                }
                if (titles.isEmpty()) return@firstOrNull true
                val title = mMap?.optString("title").orEmpty()
                titles.any { title.startsWith(it) }
            } ?: events.firstOrNull { event ->
                !needsMMap || event.rawJson.contains("\"mMap\"")
            }
        }.getOrNull()
    }

/**
 * 复制/导入来的系统 JS 规则没有表单 meta；这里提供名称和标题匹配的结构化入口，
 * 标题数组仍写回 JS，保证测试与生产执行同一份代码。
 */

internal fun DataRuleViews.confirmDelete(rule: RuleBundleCodec.Rule) {
    AlertDialog.Builder(activity)
        .setTitle("删除我的规则")
        .setMessage("确定删除「${rule.name}」？删除后付款解析不再使用这条规则。")
        .setPositiveButton("删除") { _, _ -> deleteRule(rule) }
        .setNegativeButton("取消", null)
        .show()
}

internal fun DataRuleViews.deleteRule(rule: RuleBundleCodec.Rule) {
    scope.launch {
        try {
            withContext(Dispatchers.IO) {
                RuleBundleStore.delete(activity, rule)
            }
            toast("已删除「${rule.name}」")
            reloadBundleAndRefreshInPlace()
        } catch (t: Throwable) {
            toast("删除失败：${t.message ?: t.javaClass.simpleName}")
        }
    }
}

// ════════════════════════════════════════════════════════
//  保存与 UI 工具
// ════════════════════════════════════════════════════════

internal fun DataRuleViews.persistRule(
    rule: RuleBundleCodec.Rule,
    successMessage: String,
    onSaved: (() -> Unit)? = null,
) {
    scope.launch {
        try {
            withContext(Dispatchers.IO) {
                RuleBundleStore.upsert(activity, rule)
            }
            toast(successMessage)
            onSaved?.invoke()
            reloadBundleAndRefreshInPlace()
        } catch (t: Throwable) {
            toast("保存失败：${t.message ?: t.javaClass.simpleName}")
        }
    }
}

internal suspend fun DataRuleViews.reloadBundleAndRefreshInPlace() {
    val updatedBundle = withContext(Dispatchers.IO) {
        RuleBundleStore.load(activity)
    }
    currentBundle = updatedBundle
    onRuleBundleMutated?.invoke(updatedBundle)
    if (isBundleViewAttached()) {
        onLocalBundleStructureChanged?.invoke()
    } else if (onRuleBundleMutated == null) {
        onDataChanged()
    }
}

internal fun DataRuleViews.nextRuleName(bundle: RuleBundleCodec.Bundle, base: String): String {
    val used = bundle.rules.mapTo(HashSet()) { it.systemRuleName }
    if (base !in used) return base
    var index = 1
    while ("${base}_$index" in used) index++
    return "${base}_$index"
}

internal fun DataRuleViews.addField(
    container: LinearLayout,
    label: String,
    hint: String,
    initial: String,
    singleLine: Boolean = true,
): EditText {
    container.addView(fieldLabel(label))
    return EditText(activity).apply {
        this.hint = hint
        setText(initial)
        textSize = 13f
        isSingleLine = singleLine
        if (singleLine) {
            inputType = InputType.TYPE_CLASS_TEXT
        } else {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 3
            maxLines = 6
            gravity = Gravity.TOP
            typeface = Typeface.MONOSPACE
        }
        setTextColor(CaptureUi.textPrimary(activity))
        setHintTextColor(CaptureUi.textMuted(activity))
        setPadding(dp(12), dp(9), dp(12), dp(9))
        background = CaptureUi.roundedBg(CaptureUi.bgSubtle(activity), dp(9), dp(1), CaptureUi.border(activity))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
    }.also { container.addView(it) }
}

internal fun DataRuleViews.fieldLabel(text: String): TextView = TextView(activity).apply {
    this.text = text
    textSize = 11.5f
    setTextColor(CaptureUi.textSecondary(activity))
    setPadding(0, dp(8), 0, dp(4))
}

internal fun DataRuleViews.choiceChip(text: String, onClick: () -> Unit): TextView =
    CaptureUi.chip(
        activity = activity,
        text = text,
        textColor = CaptureUi.textSecondary(activity),
        bgColor = CaptureUi.bgSubtle(activity),
        strokeColor = CaptureUi.border(activity),
        onClick = onClick,
    )

internal fun DataRuleViews.styleChoice(tv: TextView, selected: Boolean) {
    tv.setTextColor(if (selected) CaptureUi.brand(activity) else CaptureUi.textSecondary(activity))
    tv.background = CaptureUi.rippleBg(
        fillColor = if (selected) CaptureUi.brandSoft(activity) else CaptureUi.bgSubtle(activity),
        radiusPx = dp(8),
        strokeWidthPx = dp(1),
        strokeColor = if (selected) CaptureUi.brandBorder(activity) else CaptureUi.border(activity),
    )
}
