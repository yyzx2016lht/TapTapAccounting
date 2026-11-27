package com.taostudio.tapaccounting.capture.rule

import android.content.Context
import android.net.Uri
import android.util.Log
import com.taostudio.tapaccounting.capture.contract.CaptureContract
import com.taostudio.tapaccounting.capture.data.RuleBundleCodec
import com.taostudio.tapaccounting.capture.data.RuleBundleStore
import org.json.JSONObject

/**
 * 主应用规则包引导：
 * - 优先从已安装插件导出最新规则包（filesDir/rule_bundle.json 或 Provider）；
 * - 插件不可用/导出失败时，回退到 APK 内置的 assets/autoaccounting_rules.json；
 * - 无论哪条路径都保留“我的”规则和本地启停状态。
 *
 * 内置资产只包含 App 规则引擎能执行的 DATA/NOTICE（268 条）；OCR 规则仍由图片记账链路处理。
 */
object CaptureRuleBundleBootstrap {

    private const val TAG = "TapCaptureRuleImport"
    private const val BUNDLED_RULE_ASSET = "autoaccounting_rules.json"

    @Synchronized
    fun ensureImported(context: Context, force: Boolean = false): Boolean {
        val app = context.applicationContext ?: context
        // 只有用户规则、没有系统规则时也要重新导入，修复旧版本/迁移失败的手机。
        val existing = RuleBundleStore.load(app)
        if (!force && existing.systemCount > 0) return true

        if (isPluginInstalled(app)) {
            val fromFile = runCatching { readRuleBundleFile(app) }.getOrNull()
            if (!fromFile.isNullOrBlank() && install(app, fromFile, "openFile")) return true

            val fromCall = runCatching { readRuleBundleByCall(app) }.getOrNull()
            if (!fromCall.isNullOrBlank() && install(app, fromCall, "call")) return true
        }

        val bundled = runCatching { readBundledRuleBundle(app) }.getOrNull()
        if (!bundled.isNullOrBlank() && install(app, bundled, "asset")) return true

        Log.w(TAG, "rule bundle import failed: plugin provider and bundled asset unavailable")
        return false
    }

    private fun isPluginInstalled(context: Context): Boolean = runCatching {
        context.packageManager.getPackageInfo(CaptureContract.PLUGIN_PACKAGE, 0) != null
    }.getOrDefault(false)

    private fun readRuleBundleFile(context: Context): String? {
        val uri = Uri.parse("content://${CaptureContract.INGEST_AUTHORITY}/${CaptureContract.LEGACY_RULE_BUNDLE_PATH}")
        return context.contentResolver.openInputStream(uri)?.use { input ->
            input.bufferedReader(Charsets.UTF_8).readText()
        }
    }

    private fun readBundledRuleBundle(context: Context): String =
        context.assets.open(BUNDLED_RULE_ASSET)
            .bufferedReader(Charsets.UTF_8)
            .use { it.readText() }

    private fun readRuleBundleByCall(context: Context): String? {
        val uri = Uri.parse("content://${CaptureContract.INGEST_AUTHORITY}")
        // 旧插件没有这个方法时会返回 null/异常，回退为空即可。
        val bundle = context.contentResolver.call(
            uri,
            CaptureContract.METHOD_EXPORT_LEGACY_RULE_BUNDLE,
            null,
            null,
        ) ?: return null
        val raw = bundle.getString(CaptureContract.ACK_RESULT)?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val json = JSONObject(raw)
        if (!json.optBoolean("ok", false)) return null
        return json.optString("json", "").takeIf { it.isNotBlank() }
    }

    private fun install(context: Context, json: String, source: String): Boolean = try {
        // 先严格校验：插件/资产里可能混有 OCR 规则或半截 JSON，不能覆盖已有的系统规则。
        val decoded = RuleBundleCodec.decode(json)
        if (decoded.systemCount == 0) {
            Log.w(TAG, "rule bundle from $source has no system rules; skip")
            false
        } else {
            val bundle = RuleBundleStore.importPreservingUser(context, json)
            Log.i(
                TAG,
                "rule bundle imported from $source: rules=${bundle.rules.size} " +
                    "user=${bundle.userCount} enabled=${bundle.enabledCount} source=${bundle.source}",
            )
            true
        }
    } catch (t: Throwable) {
        Log.w(TAG, "rule bundle install failed from $source: ${t.javaClass.simpleName}: ${t.message}")
        false
    }
}
