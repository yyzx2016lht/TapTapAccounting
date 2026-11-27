package com.taostudio.tapaccounting.capture.hook

/**
 * 数据关键词过滤（白名单），等价于 AutoAccounting 的 DefaultData.DATA_FILTER 与 AnalysisUtils。
 *
 * 在 Hook 捕获的最源头执行过滤：
 * 绝大多数普通聊天消息、群消息、朋友圈互动、公众号新闻推文、内部状态同步等，
 * 根本不包含任何动账记账关键词。直接在源头拦截丢弃，绝不上报、不跨进程唤醒、不写入数据库。
 */
internal object DataFilter {

    /**
     * 与 AutoAccounting DefaultData.DATA_FILTER 完全一致的关键词白名单。
     * 内容包含其中任意一个关键词才被视为“疑似与资金动账/账单相关”，允许进入后续规则匹配。
     */
    val KEYWORDS: List<String> = listOf(
        "银行", "信用卡", "借记卡", "公积金",
        "元", "￥", "¥", "人民币",
        "消费", "支付", "支出", "转出", "取出", "取款",
        "收入", "转入", "存入", "存款", "退款",
        "还款", "贷款", "借款", "逾期",
        "转账", "付款", "收款", "扣费", "扣款",
        "账户", "余额",
        "交易", "动账", "账单",
    )

    /**
     * 检查文本是否命中账单白名单关键词。
     */
    fun matches(text: String?): Boolean {
        if (text.isNullOrBlank()) return false
        for (keyword in KEYWORDS) {
            if (text.contains(keyword)) return true
        }
        return false
    }

    /**
     * 针对微信系统通知栏（com.tencent.mm）的专用校验：
     *
     * 微信普通好友聊天、群聊在后台时的系统通知标题为“好友名/群名”，内容为纯文本聊天内容。
     * AutoAccounting 的微信规则集里仅有两条 NOTICE 规则：
     * 1) 微信支付 (rule_269，expectedTitle="微信支付")
     * 2) 微信抢红包 (rule_268，"已存入零钱")
     *
     * 因此来自微信的通知：只允许官方“微信支付”、零钱入账或转账通知通过，100% 阻断普通聊天与群聊通知。
     */
    fun isWechatNoticeAllowed(title: String?, text: String?): Boolean {
        val t = title.orEmpty()
        val b = text.orEmpty()
        if (t == "微信支付" || t.contains("微信支付") || b.contains("微信支付")) return true
        if (b.contains("已存入零钱") || b.contains("微信支付凭证")) return true
        if (b.contains("微信转账") || (b.contains("转账") && b.contains("已收"))) return true
        return false
    }

    /**
     * OPPO / 一加钱包（com.finshell.wallet）交通卡“消费成功”通知的金额。
     *
     * 通知历史里真正扣费的那条长这样：
     *   消费成功 / 本次消费：3.00 元
     *
     * 而“刷卡成功 / 当前余额：30.40 元”只是过闸/读卡，没有本次金额，
     * 不能当消费投递，否则只会生成 needsAmount 的待记。
     */
    fun parseWalletConsumeCents(text: String?): Long? {
        val match = WALLET_CONSUME_PATTERN.find(text.orEmpty()) ?: return null
        return yuanToCents(match.groupValues[1])
    }

    private val WALLET_CONSUME_PATTERN =
        Regex("""本次消费(?:金额)?\s*[：:]?\s*([0-9]+(?:\.[0-9]{1,2})?)\s*元""")

    /**
     * OPPO / 一加钱包（com.finshell.wallet）交通卡“充值成功”通知的金额。
     *
     * 通知历史里长这样：
     *   充值成功 / 本次充值：50.00 元，当前余额：60.40 元
     *
     * 充值不是消费：调用方按“转账（转入卡资产）”投递，付款账户由同金额的支出补齐。
     */
    fun parseWalletRechargeCents(text: String?): Long? {
        val match = WALLET_RECHARGE_PATTERN.find(text.orEmpty()) ?: return null
        return yuanToCents(match.groupValues[1])
    }

    private val WALLET_RECHARGE_PATTERN =
        Regex("""本次充值(?:金额)?\s*[：:]?\s*([0-9]+(?:\.[0-9]{1,2})?)\s*元""")

    private fun yuanToCents(value: String): Long? {
        val parts = value.trim().split('.')
        val yuan = parts.getOrNull(0)?.toLongOrNull() ?: return null
        val fraction = parts.getOrNull(1).orEmpty()
        val fen = when (fraction.length) {
            0 -> 0L
            1 -> fraction.toLongOrNull()?.times(10) ?: return null
            else -> fraction.take(2).toLongOrNull() ?: return null
        }
        return yuan * 100 + fen
    }
}
