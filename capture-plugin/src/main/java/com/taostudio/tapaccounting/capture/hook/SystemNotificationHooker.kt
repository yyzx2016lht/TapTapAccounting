package com.taostudio.tapaccounting.capture.hook

import android.app.AndroidAppHelper
import android.app.Notification
import android.content.Context
import android.service.notification.StatusBarNotification
import com.taostudio.tapaccounting.capture.contract.CaptureSource
import com.taostudio.tapaccounting.capture.contract.LocalBillType
import com.taostudio.tapaccounting.capture.relay.RelayServer
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import org.json.JSONObject
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * 系统通知 hook，等价于 AutoAccounting 的 AndroidHooker + NotificationHooker。
 *
 * 运行在 system_server（packageName=android）。微信/支付宝/银行 App 的“已支付”
 * 通知在这里统一截获，规则按 NOTICE 解析。它不依赖插件 App 进程，也不依赖
 * 通知使用权，是自动记账“开机即可用”的关键通道。
 *
 * 注意：所有回调都必须吞掉 Throwable，绝不能影响 system_server。
 */
internal object SystemNotificationHooker {

    private const val TAG = "TapCaptureNotice"
    private const val DEDUP_TTL_MS = 60_000L
    private const val MAX_SEEN = 2048

    /** 本机 OPPO/一加钱包的实际包名。 */
    private const val WALLET_PACKAGE = "com.finshell.wallet"

    /**
     * 钱包充值通知没有卡名，只给一个稳定的“转入资产键”。
     * 主应用通过「资产映射」把它解析成用户自己的卡资产（如 公交卡），
     * 资产改名只需改映射，不需要改代码。
     */
    private const val WALLET_RECHARGE_ASSET_KEY = "OPPO/一加钱包"

    /** AutoAccounting DefaultData.APP_FILTER 的完整白名单。 */
    private val WHITELIST: Set<String> = setOf(
        "cmb.pb",
        "cn.gov.pbc.dcep",
        "com.sankuai.meituan",
        "com.unionpay",
        "com.tencent.mm",
        "com.eg.android.AlipayGphone",
        "com.jingdong.app.mall",
        "com.taobao.taobao",
        "com.xunmeng.pinduoduo",
        "com.sankuai.waimai",
        "me.ele",
        "com.icbc",
        "com.huawei.wallet",
        "com.mipay.wallet",
        "com.oppo.wallet",
        "com.coloros.wallet",
        // ColorOS 15 / 一加 13 之后钱包改成了 com.finshell.wallet。
        "com.finshell.wallet",
        "com.vivo.wallet",
        "com.google.android.apps.walletnfcrel",
        "com.paypal.android.p2pmobile",
        "com.sdu.didi.psnger",
        "com.wudaokou.hippo",
        "com.ss.android.ugc.aweme",
        "com.smile.gifmaker",
        "com.achievo.vipshop",
        "com.suning.mobile.ebuy",
        "com.xiaomi.youpin",
        "com.jd.jrapp",
        "com.baidu.wallet",
        "com.greenpoint.android.mc10086",
        "com.sinovatech.unicom.ui",
        "com.ct.client",
        "com.chinamworld.main",
        "com.android.bankabc",
        "com.chinamworld.bocmbci",
        "com.bankcomm.Bankcomm",
        "com.yitong.mbank.psbc",
        "com.pingan.papd",
        "com.ecitic.bank.mobile",
        "cn.com.cmbc.newmbank",
        "com.cebbank.mobile.cemb",
        "com.cib.cibmb",
        "cn.com.spdb.mobilebank.per",
        "com.spdbccc.app",
        "com.cgbchina.xpt",
        "com.hxb.mobile.client",
        "com.bankofbeijing.mobilebanking",
        "cn.com.shbank.mper",
        "com.nbbank.mobilebank",
        "com.webank.wemoney",
        "com.mybank.android.phone",
    )

    private val seen = ConcurrentHashMap<String, Long>()

    fun install(lpparam: XC_LoadPackage.LoadPackageParam) {
        hookEnqueueNotification(lpparam)
        hookNotificationPosted(lpparam)
    }

    /** Android 8+ 的通知入队入口。 */
    private fun hookEnqueueNotification(lpparam: XC_LoadPackage.LoadPackageParam) {
        try {
            val clazz = XposedHelpers.findClassIfExists(
                "com.android.server.notification.NotificationManagerService",
                lpparam.classLoader,
            ) ?: run {
                log("NotificationManagerService not found")
                return
            }
            var count = 0
            clazz.declaredMethods
                .filter { it.name == "enqueueNotificationInternal" }
                .forEach { method ->
                    try {
                        XposedBridge.hookMethod(method, object : XC_MethodHook() {
                            override fun beforeHookedMethod(param: MethodHookParam) {
                                try {
                                    val pkg = param.args.firstOrNull { it is String } as? String
                                        ?: return
                                    val notification = param.args
                                        .firstOrNull { it is Notification } as? Notification
                                        ?: return
                                    process(pkg, notification, notification.`when`)
                                } catch (t: Throwable) {
                                    log("enqueue handle failed: ${t.javaClass.simpleName}: ${t.message}")
                                }
                            }
                        })
                        count++
                    } catch (_: Throwable) {
                        // 单个重载失败不影响其他版本。
                    }
                }
            log("hook installed: enqueueNotificationInternal methods=$count")
        } catch (t: Throwable) {
            log("hook unavailable: enqueueNotificationInternal (${t.javaClass.simpleName}: ${t.message})")
        }
    }

    /** 通知发布给 listener 的入口；不同 Android 版本都存在。 */
    private fun hookNotificationPosted(lpparam: XC_LoadPackage.LoadPackageParam) {
        try {
            val clazz = XposedHelpers.findClassIfExists(
                "com.android.server.notification.NotificationManagerService",
                lpparam.classLoader,
            ) ?: return
            var count = 0
            clazz.declaredMethods
                .filter { it.name == "notifyCallNotificationEventListenerOnPosted" }
                .forEach { method ->
                    try {
                        XposedBridge.hookMethod(method, object : XC_MethodHook() {
                            override fun beforeHookedMethod(param: MethodHookParam) {
                                try {
                                    val record = param.args.firstOrNull() ?: return
                                    val sbn = XposedHelpers.getObjectField(record, "sbn")
                                        as? StatusBarNotification
                                        ?: return
                                    val notification = sbn.notification ?: return
                                    process(sbn.packageName, notification, sbn.postTime)
                                } catch (t: Throwable) {
                                    log("posted handle failed: ${t.javaClass.simpleName}: ${t.message}")
                                }
                            }
                        })
                        count++
                    } catch (_: Throwable) {
                        // 忽略单个重载。
                    }
                }
            log("hook installed: notifyCallNotificationEventListenerOnPosted methods=$count")
        } catch (t: Throwable) {
            log("hook unavailable: notifyCallNotificationEventListenerOnPosted (${t.javaClass.simpleName}: ${t.message})")
        }
    }

    private fun process(pkg: String, notification: Notification, postTime: Long) {
        val normalizedPkg = pkg.trim()
        if (normalizedPkg.isEmpty() || normalizedPkg !in WHITELIST) return

        val extras = notification.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty().trim()
        val text = (
            extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
                ?: extras.getCharSequence(Notification.EXTRA_TEXT)
                ?: extras.getCharSequence(Notification.EXTRA_SUB_TEXT)
                ?: ""
            ).toString().trim()
        if (title.isEmpty() && text.isEmpty()) return

        // 1. 微信通知专用拦截：只允许官方微信支付、转账、零钱入账通知，100% 阻断普通聊天与群聊
        if (normalizedPkg == "com.tencent.mm") {
            if (!DataFilter.isWechatNoticeAllowed(title, text)) {
                return
            }
        }

        // 2. OPPO/一加钱包：
        //    - “消费成功 / 本次消费：3.00 元” → 支出（由主应用规则识别）；
        //    - “充值成功 / 本次充值：50.00 元” → 转账（转入卡资产，付款账户由同金额支出补齐）；
        //    - “刷卡成功 / 当前余额：30.40 元”没有本次金额，直接跳过，避免生成 needsAmount 的假待记。
        var walletAmountCents: Long? = null
        var walletRecharge = false
        if (normalizedPkg == WALLET_PACKAGE) {
            walletAmountCents = DataFilter.parseWalletConsumeCents("$title $text")
            if (walletAmountCents == null) {
                walletAmountCents = DataFilter.parseWalletRechargeCents("$title $text")
                if (walletAmountCents == null) {
                    log(
                        "wallet notice skipped (no consume/recharge amount) " +
                            "title=${title.take(40)} text=${text.take(80)}",
                    )
                    return
                }
                walletRecharge = true
            }
        }

        // 3. 通用账单关键词白名单（等价于 AutoAccounting DATA_FILTER）：
        // 排除营销通知、快递物流、外卖骑手进度等不含动账金额的通知
        val combined = "$title $text"
        if (!DataFilter.matches(combined)) {
            return
        }

        val key = md5("$normalizedPkg|$title|$text")
        if (!markSeen(key)) {
            log("skip duplicate pkg=$normalizedPkg")
            return
        }

        val source = when (normalizedPkg) {
            "com.tencent.mm" -> CaptureSource.WECHAT
            "com.eg.android.AlipayGphone" -> CaptureSource.ALIPAY
            else -> normalizedPkg.lowercase(Locale.US)
        }
        val raw = JSONObject()
            .put("title", title)
            .put("text", text)
            .put("t", System.currentTimeMillis())
        walletAmountCents?.let { raw.put("amountCents", it) }
        if (walletRecharge) raw.put("walletKind", "recharge")
        val rawJson = raw.toString()

        // 钱包通知本身不带卡名；消费统一记成“钱包交通卡”，主应用里可再用资产映射改成“岭南通·羊城通”。
        // 充值只带稳定的转入资产键，由主应用的资产映射解析成用户自己的卡资产（改名只改映射）。
        val merchant = when {
            normalizedPkg == WALLET_PACKAGE && walletRecharge -> null
            normalizedPkg == WALLET_PACKAGE -> "钱包交通卡"
            else -> title.takeIf { it.isNotBlank() }
        }
        val paymentMethod = if (normalizedPkg == WALLET_PACKAGE && !walletRecharge) "OPPO钱包" else null

        log(
            "notification pkg=$normalizedPkg title=${title.take(60)} text=${text.take(100)} " +
                "amount=${walletAmountCents ?: "-"} walletRecharge=$walletRecharge",
        )
        val eventTime = notification.`when`.takeIf { it > 0L } ?: postTime
        CaptureForwarder.forward(
            source = source,
            rawJson = rawJson,
            merchant = merchant,
            paymentMethodRaw = paymentMethod,
            amountCents = walletAmountCents,
            dataType = "NOTICE",
            billType = if (walletRecharge) LocalBillType.TYPE_TRANSFER else null,
            subType = if (walletRecharge) LocalBillType.SUBTYPE_NORMAL else null,
            toAssetName = if (walletRecharge) WALLET_RECHARGE_ASSET_KEY else null,
            channel = if (walletRecharge) "OPPO/一加钱包[充值]" else null,
            contextOverride = systemContext() ?: AndroidAppHelper.currentApplication(),
            paidAt = eventTime,
        )
    }

    /**
     * system_server 没有 AndroidAppHelper.currentApplication()，用
     * ActivityThread.getSystemContext() 取一个系统 Context 来发广播。
     */
    private fun systemContext(): Context? = try {
        val activityThreadClass = Class.forName("android.app.ActivityThread")
        val thread = XposedHelpers.callStaticMethod(activityThreadClass, "currentActivityThread")
            ?: XposedHelpers.callStaticMethod(activityThreadClass, "systemMain")
        XposedHelpers.callMethod(thread, "getSystemContext") as? Context
    } catch (_: Throwable) {
        null
    }

    private fun markSeen(key: String): Boolean {
        val now = System.currentTimeMillis()
        if (seen.size > MAX_SEEN) {
            seen.entries.removeAll { now - it.value > DEDUP_TTL_MS }
        }
        val previous = seen.put(key, now)
        return previous == null || now - previous > DEDUP_TTL_MS
    }

    private fun md5(value: String): String =
        MessageDigest.getInstance("MD5")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }

    private fun log(message: String) {
        try {
            XposedBridge.log("[$TAG] $message")
        } catch (_: Throwable) {
            // ignore
        }
    }
}
