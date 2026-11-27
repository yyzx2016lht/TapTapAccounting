package com.taostudio.tapaccounting.capture.parse

import android.content.Context
import android.util.Log
import com.shiqi.quickjs.JSContext
import com.shiqi.quickjs.QuickJS
import com.taostudio.tapaccounting.capture.contract.BillTypeLocalizer
import com.taostudio.tapaccounting.capture.contract.CaptureSource
import com.taostudio.tapaccounting.capture.contract.LocalBillType
import com.taostudio.tapaccounting.capture.contract.LocalBillTypeMapping
import com.taostudio.tapaccounting.capture.data.CapturePrefs
import com.taostudio.tapaccounting.capture.data.RuleBundleCodec
import com.taostudio.tapaccounting.capture.data.RuleBundleStore
import org.json.JSONObject
import java.util.Locale
import kotlin.math.roundToLong

/**
 * 原样执行 AutoAccounting 云端规则（QuickJS）。
 *
 * 规则在主应用进程里跑；hook 进程只投递原始 JSON，不加载本类。
 * 规则内容来自 `assets/autoaccounting_rules.json`（随包内置的 AutoAccounting 规则）。
 *
 * 设计取舍：
 * - 每次 parse() 建一个 JSRuntime/JSContext，同一个 context 里依次跑候选规则；
 *   不逐条重建 context，避免 85 条规则时把开销放大 85 倍。
 * - 单条规则任何异常都只记日志并跳过，绝不影响整条链路。
 * - 阶段一（组合 B）返回 [ParseOutcome]：命中规则就带回 AutoAccounting 类型、
 *   本地类型/子类型和退款关联标记；本地类型无法判断时 `localType=null`（待分类），
 *   不再像 P0 那样对非支出直接返回 null。规则未命中用 [ParseOutcome.NoMatch] 区分。
 */
object AutoAccountingRuleEngine {

    /** 写入 CapturePayload.ruleVersion 的标记。 */
    const val RULE_VERSION: String = "autoaccounting-1"

    private const val TAG = "TapCaptureRule"
    private const val SECONDS_THRESHOLD = 10_000_000_000L
    private const val DEFAULT_CURRENCY = "CNY"
    private const val MAX_FAILURE_LOGS = 3
    /** 单条 JS 规则最大执行时长（500ms），超时立即通过 QuickJS InterruptHandler 中断防死锁/ANR。 */
    internal const val RULE_EVAL_TIMEOUT_NANOS = 500_000_000L
    private val SYSTEM_RULE_NAME = Regex("^[A-Za-z_$][A-Za-z0-9_$]*$")
    private val FEE_TEXT_REGEX = Regex("""(?:手续费|服务费)[:：\s]*[￥¥]?\s*([0-9]+(?:\.[0-9]{1,2})?)\s*元?""")

    private const val PACKAGE_WECHAT = "com.tencent.mm"
    private const val PACKAGE_ALIPAY = "com.eg.android.AlipayGphone"

    /** 规则 JS 里可能调到 console.log（错误分支），给它一个空实现。 */
    private const val CONSOLE_SHIM =
        "var console={log:function(){},warn:function(){},error:function(){},info:function(){}};"

    /** 规则执行结果：区分“没命中”和“命中但本地类型待确认”。 */
    sealed interface ParseOutcome {
        /**
         * 规则命中并得到了可用的金额/时间等字段。
         * [ParsedRule.localType] / [ParsedRule.localSubType] 为 null 表示本地类型无法判断，
         * 导入方应把它当“待分类”，不要按金额/商户猜类型。
         */
        data class Matched(val rule: ParsedRule) : ParseOutcome

        /** 没有启用规则返回可解析结果（规则未命中/规则失败/来源不支持）。 */
        data object NoMatch : ParseOutcome
    }

    data class ParsedRule(
        val ruleName: String,
        /** AutoAccounting 原始类型：Expend / Income / Transfer。 */
        val type: String,
        /** 本地主类型：0 支出 / 1 收入 / 2 转账；无法判断为 null（待分类）。 */
        val localType: Int?,
        /** 本地子类型：0 普通 / 1 还款 / 2 退款；无法判断为 null。 */
        val localSubType: Int?,
        /** 退款需要关联原支出账单。 */
        val needsRefundLink: Boolean,
        val amountCents: Long,
        val paidAt: Long,
        val merchant: String?,
        val shopItem: String?,
        val accountNameFrom: String?,
        val accountNameTo: String?,
        val feeCents: Long,
        val currency: String,
        val channel: String?,
    )

    private data class RuleDef(
        val name: String,
        val systemRuleName: String,
        /** 用户规则需要 rawJson + 扁平文本两遍尝试。 */
        val isUser: Boolean,
        /** rule.js + `JSON.stringify(rule_x.get(data))`，加载时拼一次。 */
        val code: String,
    )

    private data class RuleSet(
        val common: String,
        /** key = "$app|$type"（type 已是 DATA/NOTICE）。 */
        val byKey: Map<String, List<RuleDef>>,
    )

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var ruleSet: RuleSet? = null

    /** 规则写入/同步/启停时递增，防止预热线程把旧规则重新写回缓存。 */
    @Volatile
    private var generation = 0

    /** QuickJS 实例本身无状态；runtime/context 每次 parse 新建。 */
    private val quickJs: QuickJS by lazy {
        QuickJS.init()
        QuickJS.Builder().build()
    }

    /** 在 TapApplication.onCreate / Provider 里调用；只接受 application context。 */
    fun init(context: Context) {
        val app = context.applicationContext ?: context
        val firstInit = appContext == null
        appContext = app
        if (firstInit) {
            Thread({
                try {
                    quickJs
                    ruleSetOrNull()
                } catch (_: Throwable) {
                }
            }, "TapCaptureRuleWarmup").apply {
                isDaemon = true
                start()
            }
        }
    }

    /**
     * 规则 bundle 写入、本机同步、导入、启停后调用。
     * 下一次 parse 会从 `filesDir/rule_bundle.json` 重新加载，无需重启 App。
     */
    fun invalidate() {
        generation++
        ruleSet = null
        log("rule set invalidated")
    }

    /** 规则页“样本测试”的结果；[fields] 已按中文标签排好，UI 直接展示。 */
    data class RuleTestResult(
        val matched: Boolean,
        val output: String? = null,
        val fields: List<Pair<String, String>> = emptyList(),
        val error: String? = null,
        /** 规则输出是否能被生产链路接受（type 非空、money > 0）。 */
        val valid: Boolean = matched,
        /** 测试命中但生产会被丢弃/待分类的原因。 */
        val warning: String? = null,
        /** raw / converted / text；用户规则按 raw → DataConvert → 正文投影 尝试。 */
        val matchedInput: String? = null,
        val localTypeLabel: String? = null,
    )

    internal data class OutputInspection(
        val type: String,
        val money: Double,
        val valid: Boolean,
        val warning: String?,
        val localTypeLabel: String?,
    )

    /** 测试/生产共用的输出判定，避免测试说通过、生产又丢弃。 */
    internal fun inspectOutput(obj: JSONObject, ruleName: String): OutputInspection {
        val type = normalizeAutoType(obj.optString("type"))
        val money = obj.optDouble("money", Double.NaN)
        val valid = type.isNotBlank() && !money.isNaN() && money > 0.0
        val local = BillTypeLocalizer.localize(type, ruleName)
        val warning = buildList {
            if (type.isBlank()) add("输出缺少 type，生产环境会丢弃")
            if (money.isNaN() || money <= 0.0) add("金额无效（${obj.opt("money")}），生产环境会丢弃")
            if (local == null) add("规则名不含“退款/还款”等关键词，生产环境会按待分类处理")
        }.joinToString("；").takeIf { it.isNotBlank() }
        return OutputInspection(
            type = type,
            money = money,
            valid = valid,
            warning = warning,
            localTypeLabel = localTypeLabel(local),
        )
    }

    /**
     * 用 QuickJS 单独跑一条规则，不写入任何状态；供规则页样本测试使用。
     * 与 [parse] 共用 common.js、console shim 与 data 全局变量，命中字段含义完全一致。
     */
    @Synchronized
    fun testRule(
        common: String,
        js: String,
        systemRuleName: String,
        rawJson: String,
        ruleName: String = "",
        isUser: Boolean = false,
    ): RuleTestResult {
        if (js.isBlank()) return RuleTestResult(false, error = "规则 JS 为空")
        if (!SYSTEM_RULE_NAME.matches(systemRuleName)) {
            return RuleTestResult(false, error = "规则变量名非法：$systemRuleName")
        }
        val converted = if (isUser) RuleDataConvert.convert(rawJson) else rawJson
        val projected = if (isUser) RuleTextProjection.extract(rawJson) else null
        return try {
            quickJs.createJSRuntime().use { runtime ->
                var evalDeadlineNanos = Long.MAX_VALUE
                runtime.setInterruptHandler {
                    System.nanoTime() > evalDeadlineNanos
                }
                runtime.createJSContext().use { ctx ->
                    installGlobals(ctx, rawJson)
                    // console shim 必须先于 common.js（与 parse 路径一致）。
                    try {
                        evalDeadlineNanos = System.nanoTime() + RULE_EVAL_TIMEOUT_NANOS
                        ctx.evaluate(CONSOLE_SHIM, "console.js")
                    } catch (t: Throwable) {
                        return RuleTestResult(false, error = "console shim 执行失败：${describe(t)}")
                    } finally {
                        evalDeadlineNanos = Long.MAX_VALUE
                    }
                    try {
                        if (common.isNotBlank()) {
                            evalDeadlineNanos = System.nanoTime() + RULE_EVAL_TIMEOUT_NANOS
                            ctx.evaluate(common, "common.js")
                        }
                    } catch (t: Throwable) {
                        return RuleTestResult(false, error = "common.js 执行失败：${describe(t)}")
                    } finally {
                        evalDeadlineNanos = Long.MAX_VALUE
                    }

                    var output: String? = null
                    var matchedInput: String? = null
                    var lastError: String? = null
                    val inputs = if (isUser) {
                        buildList {
                            add("raw" to rawJson)
                            if (converted != rawJson) add("converted" to converted)
                            if (projected != null && projected != rawJson && projected != converted) {
                                add("text" to projected)
                            }
                        }
                    } else {
                        listOf("raw" to rawJson)
                    }
                    for ((kind, text) in inputs) {
                        var timedOut = false
                        try {
                            setData(ctx, text)
                            evalDeadlineNanos = System.nanoTime() + RULE_EVAL_TIMEOUT_NANOS
                            output = ctx.evaluate(
                                js + "\nJSON.stringify(" + systemRuleName + ".get(data))",
                                "rule_test.js",
                                String::class.java,
                            )
                        } catch (_: ClassCastException) {
                            output = null
                        } catch (t: Throwable) {
                            timedOut = System.nanoTime() > evalDeadlineNanos
                            lastError = if (timedOut) "规则执行超时（>500ms）" else describe(t)
                            if (timedOut) {
                                Log.w(TAG, "testRule timeout (>500ms) rule=$systemRuleName input=$kind")
                            }
                            output = null
                        } finally {
                            evalDeadlineNanos = Long.MAX_VALUE
                        }
                        if (!output.isNullOrBlank() && output != "null" && output != "undefined") {
                            matchedInput = kind
                            break
                        }
                    }

                    if (output.isNullOrBlank() || output == "null" || output == "undefined") {
                        return RuleTestResult(
                            matched = false,
                            error = lastError?.let { "规则执行失败：$it" },
                            matchedInput = null,
                        )
                    }

                    val obj = try {
                        JSONObject(output)
                    } catch (t: Throwable) {
                        return RuleTestResult(
                            false,
                            output = output,
                            error = "规则输出不是 JSON 对象",
                            matchedInput = matchedInput,
                        )
                    }

                    val inspection = inspectOutput(obj, ruleName.ifBlank { systemRuleName })
                    val fields = describeFields(obj).toMutableList()
                    inspection.localTypeLabel?.let { fields.add("本地类型" to it) }
                    RuleTestResult(
                        matched = true,
                        output = obj.toString(),
                        fields = fields,
                        valid = inspection.valid,
                        warning = inspection.warning,
                        matchedInput = matchedInput,
                        localTypeLabel = inspection.localTypeLabel,
                    )
                }
            }
        } catch (t: Throwable) {
            RuleTestResult(false, error = "测试失败：${describe(t)}")
        }
    }

    /**
     * @param source WECHAT / ALIPAY（也接受包名）
     * @param dataType DATA / NOTICE
     * @param rawJson hook 投递的原始 JSON 字符串
     * @return 命中结果或 [ParseOutcome.NoMatch]；非支出不再返回 null，
     *   而是带回 AutoAccounting 类型和本地类型（无法判断时 localType=null）。
     */
    @Synchronized
    fun parse(source: String, dataType: String, rawJson: String): ParseOutcome {
        if (rawJson.isBlank()) return ParseOutcome.NoMatch
        if (appContext?.let { !CapturePrefs.isDataRulesEnabled(it) } == true) {
            log("data rules disabled by master switch")
            return ParseOutcome.NoMatch
        }
        // 包名统一小写：资产里的支付宝包名是 com.eg.android.AlipayGphone，而用户/同步规则
        // 可能大小写不统一；key 两侧必须同一口径，否则会漏掉全部支付宝规则。
        val pkg = packageForSource(source)?.lowercase(Locale.US) ?: run {
            log("unknown source: $source")
            return ParseOutcome.NoMatch
        }
        val type = dataType.trim().uppercase(Locale.US).ifEmpty { "DATA" }
        val rules = ruleSetOrNull() ?: return ParseOutcome.NoMatch
        val candidates = rules.byKey["$pkg|$type"].orEmpty()
        if (candidates.isEmpty()) {
            log("no rules pkg=$pkg type=$type")
            return ParseOutcome.NoMatch
        }

        val startedAt = System.currentTimeMillis()
        var executed = 0
        var failures = 0
        var failureLogs = 0

        fun logFailure(message: String) {
            failureLogs++
            if (failureLogs <= MAX_FAILURE_LOGS) log(message)
        }

        return try {
            quickJs.createJSRuntime().use { runtime ->
                var evalDeadlineNanos = Long.MAX_VALUE
                runtime.setInterruptHandler {
                    System.nanoTime() > evalDeadlineNanos
                }
                runtime.createJSContext().use { ctx ->
                    installGlobals(ctx, rawJson)
                    // console shim 必须先于 common.js：common.js 里一句 console.log
                    // 在 shim 安装前执行就会抛错，导致整包 NoMatch。
                    try {
                        evalDeadlineNanos = System.nanoTime() + RULE_EVAL_TIMEOUT_NANOS
                        ctx.evaluate(CONSOLE_SHIM, "console.js")
                    } catch (t: Throwable) {
                        log("console shim failed: ${describe(t)}")
                        return ParseOutcome.NoMatch
                    } finally {
                        evalDeadlineNanos = Long.MAX_VALUE
                    }
                    try {
                        if (rules.common.isNotBlank()) {
                            evalDeadlineNanos = System.nanoTime() + RULE_EVAL_TIMEOUT_NANOS
                            ctx.evaluate(rules.common, "common.js")
                        }
                    } catch (t: Throwable) {
                        log("common.js failed: ${describe(t)}")
                        return ParseOutcome.NoMatch
                    } finally {
                        evalDeadlineNanos = Long.MAX_VALUE
                    }

                    val converted = if (candidates.any { it.isUser }) {
                        RuleDataConvert.convert(rawJson)
                    } else {
                        rawJson
                    }
                    val projected = if (candidates.any { it.isUser }) {
                        RuleTextProjection.extract(rawJson)
                    } else {
                        null
                    }
                    for (rule in candidates) {
                        executed++
                        var output: String? = null
                        var matchedInput: String? = null
                        val inputs = if (rule.isUser) {
                            buildList {
                                add("raw" to rawJson)
                                if (converted != rawJson) add("converted" to converted)
                                if (projected != null && projected != rawJson && projected != converted) {
                                    add("text" to projected)
                                }
                            }
                        } else {
                            listOf("raw" to rawJson)
                        }
                        for ((kind, text) in inputs) {
                            try {
                                setData(ctx, text)
                                evalDeadlineNanos = System.nanoTime() + RULE_EVAL_TIMEOUT_NANOS
                                output = ctx.evaluate(rule.code, "rule.js", String::class.java)
                            } catch (_: ClassCastException) {
                                // JSON.stringify(undefined) 得到 undefined，String adapter 无法转换；
                                // 语义上等同“该规则没命中”，不当作故障。
                                output = null
                            } catch (t: Throwable) {
                                failures++
                                val timedOut = System.nanoTime() > evalDeadlineNanos
                                if (timedOut) {
                                    Log.w(TAG, "rule timeout (>500ms) skipped id=${rule.systemRuleName} name=${rule.name} input=$kind")
                                }
                                logFailure("rule failed id=${rule.systemRuleName} name=${rule.name} input=$kind: ${if (timedOut) "timeout >500ms" else describe(t)}")
                                output = null
                            } finally {
                                evalDeadlineNanos = Long.MAX_VALUE
                            }
                            if (!output.isNullOrBlank() && output != "null" && output != "undefined") {
                                matchedInput = kind
                                break
                            }
                        }

                        if (output.isNullOrBlank() || output == "null" || output == "undefined") {
                            continue
                        }

                        val obj = try {
                            JSONObject(output)
                        } catch (t: Throwable) {
                            failures++
                            logFailure("rule output not json name=${rule.name}: ${output.take(200)}")
                            continue
                        }

                        val billType = normalizeAutoType(obj.optString("type"))
                        if (billType.isEmpty()) {
                            failures++
                            logFailure("rule output missing type name=${rule.name}: ${output.take(200)}")
                            continue
                        }
                        // 本地化：AA 只有 3 种类型，还款/退款/收入关键词要额外识别；
                        // local 为 null 只表示“待分类”，不影响金额/商户等字段入库。
                        var local = BillTypeLocalizer.localize(billType, rule.name)
                        // 微信“转账退款”和普通转账共用规则名“微信转账”，
                        // 但规则生成的 channel 会带“退款”；以 channel 纠正为退款子类型。
                        val channel = obj.optString("channel", "").trim()
                        if (local?.type == LocalBillType.TYPE_INCOME &&
                            local.subType != LocalBillType.SUBTYPE_REFUND &&
                            channel.contains("退款")
                        ) {
                            local = LocalBillTypeMapping(
                                type = LocalBillType.TYPE_INCOME,
                                subType = LocalBillType.SUBTYPE_REFUND,
                                needsRefundLink = true,
                            )
                        }

                        val money = obj.optDouble("money", Double.NaN)
                        if (money.isNaN() || money <= 0.0) {
                            log("rule ${rule.name} matched but money invalid: ${obj.opt("money")} type=$billType")
                            continue
                        }

                        val parsed = buildParsed(rule.name, billType, obj, money, local)
                        if (parsed == null) {
                            log("rule ${rule.name} matched but amount rounded to 0")
                            continue
                        }
                        if (local == null) {
                            log(
                                "matched-but-unclassified rule=${rule.name} type=$billType input=$matchedInput " +
                                    "money=${parsed.amountCents} merchant=${parsed.merchant ?: "-"} " +
                                    "channel=${parsed.channel ?: "-"}",
                            )
                        } else {
                            log(
                                "matched rule=${rule.name} type=$billType input=$matchedInput money=${parsed.amountCents} " +
                                    "local=${parsed.localType}/${parsed.localSubType} " +
                                    "refundLink=${parsed.needsRefundLink} " +
                                    "merchant=${parsed.merchant ?: "-"} channel=${parsed.channel ?: "-"}",
                            )
                        }
                        return ParseOutcome.Matched(parsed)
                    }
                    ParseOutcome.NoMatch
                }
            }
        } catch (t: Throwable) {
            log("engine failed: ${describe(t)}")
            ParseOutcome.NoMatch
        } finally {
            log(
                "parse done pkg=$pkg type=$type rules=${candidates.size} " +
                    "executed=$executed failures=$failures cost=${System.currentTimeMillis() - startedAt}ms",
            )
        }
    }

    // ---------------- 内部 ----------------

    private fun installGlobals(ctx: JSContext, rawJson: String) {
        val global = ctx.globalObject
        global.setProperty("print", ctx.createJSFunction { _, _ -> ctx.createJSUndefined() })
        setData(ctx, rawJson)
    }

    private fun setData(ctx: JSContext, text: String) {
        ctx.globalObject.setProperty("data", ctx.createJSString(text))
    }

    private fun normalizeAutoType(raw: String): String = when (raw.trim().lowercase(Locale.US)) {
        "income" -> "Income"
        "transfer" -> "Transfer"
        "expend" -> "Expend"
        else -> raw.trim()
    }

    private fun localTypeLabel(mapping: LocalBillTypeMapping?): String? {
        if (mapping == null) return null
        return when (mapping.type) {
            LocalBillType.TYPE_EXPENSE -> "支出"
            LocalBillType.TYPE_INCOME -> if (mapping.subType == LocalBillType.SUBTYPE_REFUND) "收入/退款" else "收入"
            LocalBillType.TYPE_TRANSFER -> when (mapping.subType) {
                LocalBillType.SUBTYPE_REPAYMENT -> "转账/还款"
                else -> "转账"
            }
            else -> null
        }
    }

    private fun normalizeCurrency(raw: String?): String {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return DEFAULT_CURRENCY
        return when (text.uppercase(Locale.US)) {
            "RMB", "人民币", "￥", "¥", "CNY" -> "CNY"
            "USD", "美元", "$" -> "USD"
            "EUR", "欧元", "€" -> "EUR"
            "JPY", "日元", "円" -> "JPY"
            "HKD", "港币", "港元" -> "HKD"
            else -> text.uppercase(Locale.US)
        }
    }

    private fun buildParsed(
        ruleName: String,
        autoType: String,
        obj: JSONObject,
        money: Double,
        local: LocalBillTypeMapping?,
    ): ParsedRule? {
        val cents = (money * 100.0).roundToLong()
        if (cents <= 0L) return null

        val rawTime = obj.optLong("time", 0L)
        val parsedTextTime = if (rawTime <= 0L) {
            RuleDateParser.parseMillis(obj.stringOrNull("timeText")) ?: 0L
        } else {
            0L
        }
        val effectiveTime = if (rawTime > 0L) rawTime else parsedTextTime
        val paidAt = when {
            effectiveTime <= 0L -> System.currentTimeMillis()
            effectiveTime < SECONDS_THRESHOLD -> effectiveTime * 1000L
            else -> effectiveTime
        }
        val feeCents = (obj.optDouble("fee", 0.0) * 100.0).roundToLong()

        val rawShopName = obj.stringOrNull("shopName")
        val cleanedShopName = rawShopName?.let { raw ->
            Regex("""^待(.+?)确认收款$""").matchEntire(raw)?.groupValues?.getOrNull(1)?.trim()
                ?: raw
        }

        return ParsedRule(
            ruleName = ruleName,
            type = autoType,
            localType = local?.type,
            localSubType = local?.subType,
            needsRefundLink = local?.needsRefundLink ?: false,
            amountCents = cents,
            paidAt = paidAt,
            merchant = cleanedShopName,
            shopItem = obj.stringOrNull("shopItem"),
            accountNameFrom = obj.stringOrNull("accountNameFrom"),
            accountNameTo = obj.stringOrNull("accountNameTo"),
            feeCents = feeCents,
            currency = normalizeCurrency(obj.stringOrNull("currency")),
            channel = obj.stringOrNull("channel"),
        )
    }

    private fun ruleSetOrNull(): RuleSet? {
        ruleSet?.let { return it }
        return try {
            val startGeneration = generation
            val loaded = loadRuleSet()
            // 加载期间用户可能刚保存了规则：旧结果不能覆盖 invalidate 后的空缓存。
            synchronized(this) {
                if (generation == startGeneration) ruleSet = loaded
            }
            loaded
        } catch (t: Throwable) {
            log("load rules failed: ${describe(t)}")
            null
        }
    }

    private fun loadRuleSet(): RuleSet {
        val context = appContext ?: throw IllegalStateException("AutoAccountingRuleEngine.init not called")
        // bundle 存在时以 bundle 为准；不存在/损坏时 RuleBundleStore 回退内置资产。
        val bundle = RuleBundleStore.load(context)
        val common = bundle.common
        if (common.isBlank()) {
            log("common.js is empty; self-contained user rules can still run")
        }

        val byKey = LinkedHashMap<String, MutableList<RuleDef>>()
        var skipped = 0
        var userRules = 0
        // 用户规则优先执行：先匹配“我的”，再匹配系统/导入规则。
        for (rule in RuleBundleCodec.orderedForEngine(bundle.rules)) {
            if (!rule.enabled) continue
            val app = rule.app.trim().lowercase(Locale.US)
            val type = rule.type.trim().uppercase(Locale.US)
            val js = rule.js
            val systemRuleName = rule.systemRuleName
            if (app.isBlank() || type.isBlank() || js.isBlank() ||
                !SYSTEM_RULE_NAME.matches(systemRuleName)
            ) {
                skipped++
                continue
            }
            if (rule.isUser) userRules++
            val code = js + "\nJSON.stringify(" + systemRuleName + ".get(data))"
            byKey.getOrPut("$app|$type") { ArrayList() }
                .add(
                    RuleDef(
                        name = rule.name,
                        systemRuleName = systemRuleName,
                        isUser = rule.isUser,
                        code = code,
                    ),
                )
        }
        log(
            "rules loaded total=${bundle.rules.size} user=$userRules " +
                "enabled=${bundle.enabledCount} skipped=$skipped source=${bundle.source}",
        )
        return RuleSet(common = common, byKey = byKey)
    }

    private fun describeFields(obj: JSONObject): List<Pair<String, String>> {
        val fields = ArrayList<Pair<String, String>>()
        fun add(label: String, key: String) {
            if (!obj.has(key) || obj.isNull(key)) return
            val value = obj.opt(key)
            val text = when (value) {
                null, JSONObject.NULL -> return
                is String -> value.trim()
                else -> value.toString()
            }
            if (text.isNotEmpty()) fields.add(label to text)
        }
        add("类型", "type")
        add("金额", "money")
        add("商户", "shopName")
        add("商品", "shopItem")
        add("转出账户", "accountNameFrom")
        add("转入账户", "accountNameTo")
        add("手续费", "fee")
        add("币种", "currency")
        add("时间", "time")
        add("时间文本", "timeText")
        add("渠道", "channel")
        return fields
    }

    /**
     * 从待记记录的 rawJson 提取真实手续费（单位：分）。
     * 优先读取入库时规则引擎写入的 `_parsedFeeCents` / `feeCents` / `fee`，
     * 其次对转账类待记按明确「手续费/服务费」字段提取或回跑一次规则引擎；无手续费返回 0L。
     */
    fun extractFeeCents(capture: com.taostudio.tapaccounting.capture.data.PaymentCapture): Long {
        val raw = capture.rawJson?.trim().orEmpty()
        if (raw.isEmpty()) return 0L
        runCatching {
            val obj = JSONObject(raw)
            if (obj.has("_parsedFeeCents")) {
                val parsed = obj.optLong("_parsedFeeCents", 0L)
                if (parsed > 0L) return parsed
            }
            if (obj.has("feeCents")) {
                val feeCents = obj.optLong("feeCents", 0L)
                if (feeCents > 0L) return feeCents
            }
            if (obj.has("fee")) {
                val feeVal = obj.optDouble("fee", 0.0)
                if (!feeVal.isNaN() && feeVal > 0.0) {
                    return (feeVal * 100.0).roundToLong().coerceAtLeast(0L)
                }
            }
        }
        val match = FEE_TEXT_REGEX.find(raw)
        if (match != null) {
            val yuan = match.groupValues.getOrNull(1)?.toDoubleOrNull() ?: 0.0
            if (yuan > 0.0) {
                return (yuan * 100.0).roundToLong().coerceAtLeast(0L)
            }
        }
        if (capture.billType == LocalBillType.TYPE_TRANSFER) {
            val rawType = if (raw.contains("\"type\":\"NOTICE\"") || capture.source.contains('.')) "NOTICE" else "DATA"
            val outcome = runCatching { parse(capture.source, rawType, raw) }.getOrNull()
            if (outcome is ParseOutcome.Matched && outcome.rule.feeCents > 0L) {
                return outcome.rule.feeCents
            }
        }
        return 0L
    }

    internal fun packageForSource(source: String): String? {
        val raw = source.trim()
        return when (raw.uppercase(Locale.US)) {
            CaptureSource.WECHAT -> PACKAGE_WECHAT
            CaptureSource.ALIPAY -> PACKAGE_ALIPAY
            // 通知/短信 hook 直接使用真实包名（cmb.pb、com.android.phone 等），
            // 规则资产的 app 字段是小写包名，这里统一小写。
            else -> raw.lowercase(Locale.US).takeIf { it.contains('.') }
        }
    }

    private fun JSONObject.stringOrNull(key: String): String? {
        if (!has(key) || isNull(key)) return null
        return optString(key, "").trim().takeIf { it.isNotEmpty() }
    }

    private fun describe(t: Throwable): String =
        "${t.javaClass.simpleName}: ${t.message}".take(300)

    private fun log(message: String) {
        Log.i(TAG, message)
    }
}
