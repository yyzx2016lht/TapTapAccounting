package com.taostudio.tapaccounting.capture.dedup

import com.taostudio.tapaccounting.capture.contract.CapturePayload
import com.taostudio.tapaccounting.capture.contract.CaptureStatus
import com.taostudio.tapaccounting.capture.contract.LocalBillType
import com.taostudio.tapaccounting.capture.data.CaptureRepository
import com.taostudio.tapaccounting.capture.data.PaymentCapture
import com.taostudio.tapaccounting.capture.data.PaymentCaptureDao
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DuplicateDetectorTest {

    private fun createCapture(
        id: String,
        amountCents: Long = 1000L,
        paidAt: Long = 100000L,
        source: String = "WECHAT",
        sourceTxnId: String? = null,
        channel: String? = "微信支付",
        merchant: String? = "瑞幸咖啡",
        assetName: String? = "微信零钱",
        toAssetName: String? = null,
        paymentMethodRaw: String? = null,
        billType: Int? = LocalBillType.TYPE_EXPENSE,
        status: String = CaptureStatus.PENDING,
        groupId: String? = null,
        excludeFromStats: Boolean = false,
        note: String? = null,
        rawJson: String? = null,
    ): PaymentCapture = PaymentCapture(
        id = id,
        source = source,
        sourceTxnId = sourceTxnId,
        amountCents = amountCents,
        currency = "CNY",
        merchant = merchant,
        categoryName = "餐饮",
        paymentMethodRaw = paymentMethodRaw,
        assetName = assetName,
        toAssetName = toAssetName,
        billType = billType,
        subType = null,
        needsRefundLink = false,
        paidAt = paidAt,
        capturedAt = paidAt,
        bookName = "日常账本",
        note = note,
        status = status,
        needsAmount = false,
        rawJson = rawJson,
        ruleVersion = null,
        sourceAppVersion = null,
        excludeFromStats = excludeFromStats,
        groupId = groupId,
        channel = channel,
        createdAt = paidAt,
        updatedAt = paidAt,
    )

    @Test
    fun `exact timestamp is always duplicate when txn id is absent`() {
        val c1 = createCapture(id = "1", paidAt = 100000L, channel = "微信支付")
        val c2 = createCapture(id = "2", paidAt = 100000L, channel = "微信支付")
        assertTrue(DuplicateDetector.isDuplicate(c1, c2))
    }

    @Test
    fun `consecutive red packets with different txn ids are NOT duplicate even if sent in same second`() {
        val packet1 = createCapture(id = "1", amountCents = 5200L, paidAt = 100000L, sourceTxnId = "wx_redpack_1001", channel = "微信支付")
        val packet2 = createCapture(id = "2", amountCents = 5200L, paidAt = 100500L, sourceTxnId = "wx_redpack_1002", channel = "微信支付") // 0.5s apart, diff txnId
        assertFalse(DuplicateDetector.isDuplicate(packet1, packet2))
    }

    @Test
    fun `same channel within 2 seconds is NOT duplicate without content fingerprint`() {
        // 自动记账口径：同渠道一律视为两笔连续付款。
        // 真正的重复广播由上游内容指纹（同 t / 同 rawJson）拦截。
        val c1 = createCapture(id = "1", paidAt = 100000L, channel = "微信支付")
        val c2 = createCapture(id = "2", paidAt = 101500L, channel = "微信支付") // 1.5s difference
        assertFalse(DuplicateDetector.isDuplicate(c1, c2))
    }

    @Test
    fun `same channel over 2 seconds is consecutive payment NOT duplicate`() {
        val c1 = createCapture(id = "1", paidAt = 100000L, channel = "微信支付")
        val c2 = createCapture(id = "2", paidAt = 103000L, channel = "微信支付") // 3s difference
        assertFalse(DuplicateDetector.isDuplicate(c1, c2))
    }

    @Test
    fun `merged parent containing incoming channel over 2 seconds is NOT duplicate`() {
        val parent = createCapture(id = "1", paidAt = 100000L, channel = "微信支付 + 招商银行短信")
        val incoming = createCapture(id = "2", paidAt = 105000L, channel = "微信支付") // 5s later WeChat payment
        assertFalse(DuplicateDetector.isDuplicate(incoming, parent))
    }

    @Test
    fun `different channel within 300s window is duplicate`() {
        val wechat = createCapture(id = "1", paidAt = 100000L, channel = "微信支付", source = "WECHAT")
        val bankSms = createCapture(id = "2", paidAt = 105000L, channel = "招商银行短信", source = "SMS") // 5s difference
        assertTrue(DuplicateDetector.isDuplicate(bankSms, wechat))
    }

    @Test
    fun `different channel beyond 300s window is NOT duplicate`() {
        val wechat = createCapture(id = "1", paidAt = 100000L, channel = "微信支付", source = "WECHAT")
        val bankSms = createCapture(id = "2", paidAt = 450000L, channel = "招商银行短信", source = "SMS") // 350s difference
        assertFalse(DuplicateDetector.isDuplicate(bankSms, wechat))
    }

    @Test
    fun `different amounts are NOT duplicate`() {
        val c1 = createCapture(id = "1", amountCents = 1000L)
        val c2 = createCapture(id = "2", amountCents = 2000L)
        assertFalse(DuplicateDetector.isDuplicate(c1, c2))
    }

    @Test
    fun `different bill types are NOT duplicate`() {
        val expense = createCapture(id = "1", billType = LocalBillType.TYPE_EXPENSE)
        val income = createCapture(id = "2", billType = LocalBillType.TYPE_INCOME)
        assertFalse(DuplicateDetector.isDuplicate(expense, income))
    }

    @Test
    fun `withdrawal start and arrival with different ids and bill types are duplicate`() {
        // 真机数据（2026-11-05）：微信零钱提现先后两条报文，流水号不同、类型分别被识别成支出与转账
        val start = createCapture(
            id = "1",
            amountCents = 100L,
            paidAt = 1793884293000L,
            source = "WECHAT",
            sourceTxnId = "2038841640456576481",
            channel = "微信[微信支付-提现]",
            merchant = "零钱提现发起",
            billType = LocalBillType.TYPE_EXPENSE,
        )
        val arrived = createCapture(
            id = "2",
            amountCents = 100L,
            paidAt = 1793884294000L,
            source = "WECHAT",
            sourceTxnId = "5963871767958470803",
            channel = "微信[微信支付-零钱提现到账]",
            merchant = "零钱提现已到账",
            billType = LocalBillType.TYPE_TRANSFER,
        )
        assertTrue(DuplicateDetector.isDuplicate(arrived, start))
        assertEquals(LocalBillType.TYPE_TRANSFER, DuplicateDetector.merge(start, arrived).billType)
    }

    @Test
    fun `withdrawal start and arrival beyond 5 minutes are NOT duplicate`() {
        val start = createCapture(
            id = "1",
            sourceTxnId = "a",
            merchant = "零钱提现发起",
            billType = LocalBillType.TYPE_EXPENSE,
        )
        val arrived = createCapture(
            id = "2",
            paidAt = 100000L + DuplicateDetector.DEFAULT_WINDOW_MILLIS + 1L,
            sourceTxnId = "b",
            merchant = "零钱提现已到账",
            billType = LocalBillType.TYPE_TRANSFER,
        )
        assertFalse(DuplicateDetector.isDuplicate(arrived, start))
    }

    @Test
    fun `two real transfers to same person without stage keywords are NOT duplicate`() {
        val first = createCapture(
            id = "1",
            sourceTxnId = "t1",
            merchant = "转账-张三",
            channel = "微信[微信支付-转账]",
            billType = LocalBillType.TYPE_TRANSFER,
        )
        val second = createCapture(
            id = "2",
            paidAt = 130000L,
            sourceTxnId = "t2",
            merchant = "转账-张三",
            channel = "微信[微信支付-转账]",
            billType = LocalBillType.TYPE_TRANSFER,
        )
        assertFalse(DuplicateDetector.isDuplicate(second, first))
    }

    @Test
    fun `findDuplicate correctly picks root candidate and ignores children`() {
        val parent = createCapture(id = "1", paidAt = 100000L, channel = "微信支付")
        val child = createCapture(id = "2", paidAt = 101000L, channel = "招商银行短信", groupId = "1", status = CaptureStatus.DUPLICATE)
        val incoming = createCapture(id = "3", paidAt = 102000L, channel = "掌上生活APP")

        val candidates = listOf(child, parent)
        val found = DuplicateDetector.findDuplicate(incoming, candidates)
        assertNotNull(found)
        assertEquals("1", found!!.id)
    }

    @Test
    fun `transfer income after wechat withdrawal is duplicate`() {
        // 真机数据（2026-11-05 22:02）：微信零钱提现到招商银行，2 秒后招行再推送收款。
        val transfer = createCapture(
            id = "transfer",
            amountCents = 1000L,
            paidAt = 1793887365000L,
            source = "WECHAT",
            channel = "微信[微信支付-零钱提现到账]",
            merchant = "零钱提现已到账",
            assetName = "微信",
            toAssetName = "招商银行",
            billType = LocalBillType.TYPE_TRANSFER,
        )
        val bankIncome = createCapture(
            id = "income",
            amountCents = 1000L,
            paidAt = 1793887367023L,
            source = "cmb.pb",
            channel = "招商银行[收款]",
            merchant = "招商银行",
            assetName = "招商银行",
            billType = LocalBillType.TYPE_INCOME,
        )
        assertTrue(DuplicateDetector.isTransferIncomeDuplicate(bankIncome, transfer))
    }

    @Test
    fun `transfer income beyond configured window is NOT duplicate`() {
        val transfer = createCapture(
            id = "transfer",
            amountCents = 1000L,
            paidAt = 100000L,
            assetName = "微信",
            toAssetName = "招商银行",
            billType = LocalBillType.TYPE_TRANSFER,
        )
        val bankIncome = createCapture(
            id = "income",
            amountCents = 1000L,
            paidAt = 100000L + 301_000L,
            assetName = "招商银行",
            billType = LocalBillType.TYPE_INCOME,
        )
        assertFalse(DuplicateDetector.isTransferIncomeDuplicate(bankIncome, transfer))
    }

    @Test
    fun `income to a different asset than transfer target is NOT duplicate`() {
        val transfer = createCapture(
            id = "transfer",
            amountCents = 1000L,
            assetName = "微信",
            toAssetName = "招商银行",
            billType = LocalBillType.TYPE_TRANSFER,
        )
        val bankIncome = createCapture(
            id = "income",
            amountCents = 1000L,
            paidAt = 100500L,
            assetName = "建设银行",
            billType = LocalBillType.TYPE_INCOME,
        )
        assertFalse(DuplicateDetector.isTransferIncomeDuplicate(bankIncome, transfer))
    }

    @Test
    fun `income without matching amount is NOT duplicate`() {
        val transfer = createCapture(
            id = "transfer",
            amountCents = 1000L,
            assetName = "微信",
            toAssetName = "招商银行",
            billType = LocalBillType.TYPE_TRANSFER,
        )
        val bankIncome = createCapture(
            id = "income",
            amountCents = 1200L,
            paidAt = 100500L,
            assetName = "招商银行",
            billType = LocalBillType.TYPE_INCOME,
        )
        assertFalse(DuplicateDetector.isTransferIncomeDuplicate(bankIncome, transfer))
    }

    @Test
    fun `income to same bank with parenthesized card suffix still matches`() {
        val transfer = createCapture(
            id = "transfer",
            amountCents = 1000L,
            assetName = "微信",
            toAssetName = "招商银行(4852)",
            billType = LocalBillType.TYPE_TRANSFER,
        )
        val bankIncome = createCapture(
            id = "income",
            amountCents = 1000L,
            paidAt = 100500L,
            assetName = "招商银行",
            billType = LocalBillType.TYPE_INCOME,
        )
        assertTrue(DuplicateDetector.isTransferIncomeDuplicate(bankIncome, transfer))
    }

    @Test
    fun `income within window but transfer has no target asset is NOT duplicate`() {
        // 转账给对方个人时没有目标资产；不能因为金额相同就吞掉真实收款。
        val transfer = createCapture(
            id = "transfer",
            amountCents = 1000L,
            assetName = "微信",
            toAssetName = null,
            merchant = "转账-张三",
            billType = LocalBillType.TYPE_TRANSFER,
        )
        val income = createCapture(
            id = "income",
            amountCents = 1000L,
            paidAt = 100500L,
            assetName = "微信",
            billType = LocalBillType.TYPE_INCOME,
        )
        assertFalse(DuplicateDetector.isTransferIncomeDuplicate(income, transfer))
    }

    @Test
    fun `different mapped cards with same bank prefix are NOT duplicate`() {
        // 用户把两张卡分别映射成“招商银行1”“招商银行2”，不能因为共享前缀互判重复。
        val transferToCard1 = createCapture(
            id = "transfer",
            amountCents = 1000L,
            assetName = "微信",
            toAssetName = "招商银行1",
            billType = LocalBillType.TYPE_TRANSFER,
        )
        val card2Income = createCapture(
            id = "income",
            amountCents = 1000L,
            paidAt = 100500L,
            assetName = "招商银行2",
            billType = LocalBillType.TYPE_INCOME,
        )
        assertFalse(DuplicateDetector.isTransferIncomeDuplicate(card2Income, transferToCard1))
    }

    @Test
    fun `merge produces richer merchant, asset, channels and notes`() {
        val c1 = createCapture(
            id = "1",
            merchant = "待店员确认收款",
            assetName = "招行",
            channel = "微信支付",
            note = "咖啡",
            excludeFromStats = false,
        )
        val c2 = createCapture(
            id = "2",
            merchant = "星巴克臻选上海烘焙工坊",
            assetName = "招商银行信用卡(0888)",
            channel = "招商银行动账",
            note = "加浓缩",
            excludeFromStats = true,
        )

        val merged = DuplicateDetector.merge(c1, c2)
        assertEquals("星巴克臻选上海烘焙工坊", merged.merchant)
        assertEquals("招商银行信用卡(0888)", merged.assetName)
        assertEquals("微信支付 + 招商银行动账", merged.channel)
        assertEquals("咖啡 加浓缩", merged.note)
        assertTrue(merged.excludeFromStats)
    }

    @Test
    fun `wechat payment and bank official account with different txn ids are recognized as duplicate and merged`() {
        val wechatPay = createCapture(
            id = "wx_1",
            amountCents = 1500L,
            paidAt = 1700000000000L,
            source = "WECHAT",
            sourceTxnId = "100004990120261106001",
            channel = "微信支付",
            merchant = "瑞幸咖啡",
            assetName = null,
            note = "生椰拿铁",
            billType = LocalBillType.TYPE_EXPENSE,
        )
        val bankOfficialAccount = createCapture(
            id = "bank_1",
            amountCents = 1500L,
            paidAt = 1700000005000L, // 5s difference
            source = "WECHAT",
            sourceTxnId = "CMB_MSG_REF_998877",
            channel = "招商银行公众号",
            merchant = "招商银行信用卡",
            assetName = "招商银行信用卡(4852)",
            note = "消费人民币15.00元",
            billType = LocalBillType.TYPE_EXPENSE,
        )

        // 验证双向判定均为重复
        assertTrue(DuplicateDetector.isDuplicate(bankOfficialAccount, wechatPay))
        assertTrue(DuplicateDetector.isDuplicate(wechatPay, bankOfficialAccount))

        // 验证合并结果：真实商户优先保留、具体卡片资产被补齐、渠道与备注正确合并
        val merged = DuplicateDetector.merge(wechatPay, bankOfficialAccount)
        assertEquals("瑞幸咖啡", merged.merchant)
        assertEquals("招商银行信用卡(4852)", merged.assetName)
        assertEquals("微信支付 + 招商银行公众号", merged.channel)
        assertEquals("生椰拿铁 消费人民币15.00元", merged.note)
    }

    @Test
    fun `wechat payment and bank official account beyond 300s window are NOT duplicate`() {
        val wechatPay = createCapture(
            id = "wx_1",
            amountCents = 1500L,
            paidAt = 100000L,
            source = "WECHAT",
            sourceTxnId = "wx_txn_1",
            channel = "微信支付",
            merchant = "瑞幸咖啡",
        )
        val bankOfficialAccount = createCapture(
            id = "bank_1",
            amountCents = 1500L,
            paidAt = 100000L + DuplicateDetector.DEFAULT_WINDOW_MILLIS + 1000L,
            source = "WECHAT",
            sourceTxnId = "bank_txn_2",
            channel = "招商银行公众号",
            merchant = "招商银行信用卡",
        )
        assertFalse(DuplicateDetector.isDuplicate(bankOfficialAccount, wechatPay))
    }

    @Test
    fun `two separate bank official account notifications with different txn ids are NOT duplicate`() {
        val bankNotify1 = createCapture(
            id = "b1",
            amountCents = 1500L,
            paidAt = 100000L,
            source = "WECHAT",
            sourceTxnId = "cmb_txn_1",
            channel = "招商银行公众号",
            merchant = "招商银行信用卡",
        )
        val bankNotify2 = createCapture(
            id = "b2",
            amountCents = 1500L,
            paidAt = 105000L,
            source = "WECHAT",
            sourceTxnId = "cmb_txn_2",
            channel = "招商银行公众号",
            merchant = "招商银行信用卡",
        )
        assertFalse(DuplicateDetector.isDuplicate(bankNotify2, bankNotify1))
    }

    @Test
    fun `same notification content with different message ids is duplicate`() {
        val first = createCapture(
            id = "1",
            amountCents = 3777L,
            paidAt = 1793973710000L,
            source = "WECHAT",
            sourceTxnId = "2282119369562455545",
            channel = "微信[微信支付-亲属卡消费]",
            merchant = "美团平台商户",
            rawJson = """{"mMap":{"description":"通过农业银行储蓄卡(3077)扣款￥37.77\n支付场景美团平台商户","title":"亲属卡使用通知","display_name":"亲属卡","source":"微信支付","t":1793973714262}}""",
        )
        val second = createCapture(
            id = "2",
            amountCents = 3777L,
            paidAt = 1793973710000L,
            source = "WECHAT",
            sourceTxnId = "11014367",
            channel = "微信[微信支付-亲属卡消费]",
            merchant = "美团平台商户",
            rawJson = """{"mMap":{"description":"通过农业银行储蓄卡(3077)扣款￥37.77\n支付场景美团平台商户","title":"亲属卡使用通知","display_name":"亲属卡","source":"微信支付","t":1793973714396}}""",
        )
        assertTrue(DuplicateDetector.isDuplicate(second, first))
    }

    @Test
    fun `refund notice duplicates with different message ids are duplicate`() {
        val first = createCapture(
            id = "1",
            amountCents = 1L,
            paidAt = 1793969421000L,
            source = "WECHAT",
            sourceTxnId = "11014253",
            channel = "微信[微信支付-转账退款]",
            merchant = "微信退款",
            billType = LocalBillType.TYPE_INCOME,
            rawJson = """{"mMap":{"description":"退款金额￥0.01\n退款方式退回建设银行 (3529) \n退款原因吴希城6.4退还了你的转账\n到账时间2026-11-06 20:50:21\n备注退款资金已到账","title":"转账退款到账通知","display_name":"微信支付","source":"微信支付","t":1793969433744}}""",
        )
        val second = createCapture(
            id = "2",
            amountCents = 1L,
            paidAt = 1793969421000L,
            source = "WECHAT",
            sourceTxnId = "6588979317083192462",
            channel = "微信[微信支付-转账退款]",
            merchant = "微信退款",
            billType = LocalBillType.TYPE_INCOME,
            rawJson = """{"mMap":{"description":"退款金额￥0.01\n退款方式退回建设银行 (3529) \n退款原因吴希城6.4退还了你的转账\n到账时间2026-11-06 20:50:21\n备注退款资金已到账","title":"转账退款到账通知","display_name":"微信支付","source":"微信支付","t":1793969433540}}""",
        )
        assertTrue(DuplicateDetector.isDuplicate(second, first))
    }

    @Test
    fun `transfer refund status and refund notice are the same refund event`() {
        val status = createCapture(
            id = "status",
            amountCents = 1L,
            paidAt = 1793969421477L,
            source = "WECHAT",
            sourceTxnId = "53010003514244202611064291744091:4",
            channel = "微信[转账退款]",
            merchant = "吴希城6.4",
            billType = LocalBillType.TYPE_INCOME,
            assetName = "微信",
            rawJson = """{"type":"transfer","isSend":0,"content":"{\"msg\":{\"appmsg\":{\"wcpayinfo\":{\"feedesc\":\"￥0.01\",\"paysubtype\":\"4\",\"transferid\":\"1000050001202611060626501786220\",\"transcationid\":\"53010003514244202611064291744091\",\"begintransfertime\":\"1793954025\"}}}}"}""",
        ).copy(subType = LocalBillType.SUBTYPE_REFUND, needsRefundLink = true)

        val notice = createCapture(
            id = "notice",
            amountCents = 1L,
            paidAt = 1793969421000L,
            source = "WECHAT",
            sourceTxnId = "11014253",
            channel = "微信[微信支付-转账退款]",
            merchant = "微信退款",
            billType = LocalBillType.TYPE_INCOME,
            assetName = null,
            rawJson = """{"mMap":{"description":"退款金额￥0.01\n退款方式退回建设银行 (3529) \n退款原因吴希城6.4退还了你的转账\n到账时间2026-11-06 20:50:21\n备注退款资金已到账","title":"转账退款到账通知","display_name":"微信支付","source":"微信支付","t":1793969433744}}""",
        ).copy(subType = LocalBillType.SUBTYPE_REFUND, needsRefundLink = true)

        assertTrue(DuplicateDetector.isDuplicate(notice, status))
        assertTrue(DuplicateDetector.isDuplicate(status, notice))
    }

    @Test
    fun `merged bank notification group still merges with wechat payment main`() {
        val wechatMain = createCapture(
            id = "wechat",
            amountCents = 42500L,
            paidAt = 1794007638318L,
            source = "WECHAT",
            sourceTxnId = "6664364887011952822",
            channel = "微信[微信支付-在线支付] + 微信支付[通知-消费]",
            merchant = "广东技术师范大学",
            paymentMethodRaw = "建设银行储蓄卡(3529)",
            assetName = "建设银行(3529)",
        )
        val bankGroup = createCapture(
            id = "bank",
            amountCents = 42500L,
            paidAt = 1794007637000L,
            source = "WECHAT",
            sourceTxnId = "4276949758579215594",
            channel = "微信[中国建设银行-支出] + 建设银行动账提醒",
            merchant = "动账提醒",
            paymentMethodRaw = "中国建设银行储蓄账户(3529)",
            assetName = "建设银行(3529)",
        )

        assertTrue(DuplicateDetector.isDuplicate(bankGroup, wechatMain))
        assertTrue(DuplicateDetector.isDuplicate(wechatMain, bankGroup))
    }

    @Test
    fun `medium confidence notification duplicate auto merges`() {
        val first = createCapture(
            id = "1",
            amountCents = 1500L,
            paidAt = 100000L,
            source = "WECHAT",
            sourceTxnId = "msg_1",
            channel = "微信[微信支付-亲属卡消费]",
            merchant = "美团平台商户",
            rawJson = """{"mMap":{"description":"通过农业银行储蓄卡(3077)扣款￥15.00\n支付场景美团平台商户","title":"亲属卡使用通知","t":100001}}""",
        )
        val second = createCapture(
            id = "2",
            amountCents = 1500L,
            paidAt = 103000L,
            source = "WECHAT",
            sourceTxnId = "msg_2",
            channel = "微信[微信支付-亲属卡消费]",
            merchant = "美团平台商户",
            rawJson = """{"mMap":{"description":"通过农业银行储蓄卡(3077)扣款￥15.00\n支付场景美团平台商户","title":"亲属卡使用通知","t":103001}}""",
        )
        assertTrue(DuplicateDetector.isDuplicate(second, first))
    }

    @Test
    fun `real transfer messages with different txn ids are not merged by notification rule`() {
        val first = createCapture(
            id = "1",
            amountCents = 1L,
            paidAt = 1793954022000L,
            source = "WECHAT",
            sourceTxnId = "53010003514244202611064291744091:1",
            channel = "微信[转账付款]",
            merchant = "向吴希城6.4转账",
            rawJson = """{"type":"transfer","content":"{\"msg\":{\"appmsg\":{\"wcpayinfo\":{\"feedesc\":\"￥0.01\",\"paysubtype\":\"1\",\"transferid\":\"1000050001202611060626501786220\",\"transcationid\":\"53010003514244202611064291744091\"}}}}"}""",
        )
        val second = createCapture(
            id = "2",
            amountCents = 1L,
            paidAt = 1793954046000L,
            source = "WECHAT",
            sourceTxnId = "53010003532076202611061411223764:1",
            channel = "微信[转账付款]",
            merchant = "向吴希城6.4转账",
            rawJson = """{"type":"transfer","content":"{\"msg\":{\"appmsg\":{\"wcpayinfo\":{\"feedesc\":\"￥0.01\",\"paysubtype\":\"1\",\"transferid\":\"1000050001202611060626501786221\",\"transcationid\":\"53010003532076202611061411223764\"}}}}"}""",
        )
        assertFalse(DuplicateDetector.isDuplicate(second, first))
    }

    // ---------------- E: 微信转账收款主消息 + remittance 到账回调 ----------------

    @Test
    fun `wechat transfer receipt main and remittance detail within one minute merge`() {
        // 真机形态：WCDB 主消息渠道「微信[转账收款]」，流水号 transferid/transcationid + paysubtype；
        // 到账回调渠道「微信[转账收款详情]」，流水号 transcationid。两者同笔但流水号对不上。
        val main = createCapture(
            id = "main",
            amountCents = 2000L,
            paidAt = 1_000_000L,
            source = "WECHAT",
            sourceTxnId = "1000050001202612100000000000001:3",
            channel = "微信[转账收款]",
            merchant = "张三",
            assetName = "微信",
            paymentMethodRaw = "零钱",
            billType = LocalBillType.TYPE_INCOME,
        )
        val detail = createCapture(
            id = "detail",
            amountCents = 2000L,
            paidAt = 1_030_000L,
            source = "WECHAT",
            sourceTxnId = "53010003514244202612104291744091",
            channel = "微信[转账收款详情]",
            merchant = "张三",
            assetName = "微信",
            paymentMethodRaw = "零钱",
            billType = LocalBillType.TYPE_INCOME,
        )

        assertTrue(DuplicateDetector.isDuplicate(detail, main))
        assertTrue(DuplicateDetector.isDuplicate(main, detail))
        assertEquals(LocalBillType.TYPE_INCOME, DuplicateDetector.merge(main, detail).billType)
    }

    @Test
    fun `wechat transfer receipt main and detail beyond one minute do not merge`() {
        val main = createCapture(
            id = "main",
            amountCents = 2000L,
            paidAt = 1_000_000L,
            channel = "微信[转账收款]",
            billType = LocalBillType.TYPE_INCOME,
            paymentMethodRaw = "零钱",
        )
        val detail = createCapture(
            id = "detail",
            amountCents = 2000L,
            paidAt = 1_061_000L,
            channel = "微信[转账收款详情]",
            billType = LocalBillType.TYPE_INCOME,
            paymentMethodRaw = "零钱",
        )

        assertFalse(DuplicateDetector.isDuplicate(detail, main))
    }

    @Test
    fun `two wechat transfer receipt main messages are not merged by receipt rule`() {
        val first = createCapture(
            id = "1",
            amountCents = 2000L,
            paidAt = 1_000_000L,
            source = "WECHAT",
            sourceTxnId = "txn-1",
            channel = "微信[转账收款]",
            billType = LocalBillType.TYPE_INCOME,
            paymentMethodRaw = "零钱",
        )
        val second = createCapture(
            id = "2",
            amountCents = 2000L,
            paidAt = 1_030_000L,
            source = "WECHAT",
            sourceTxnId = "txn-2",
            channel = "微信[转账收款]",
            billType = LocalBillType.TYPE_INCOME,
            paymentMethodRaw = "零钱",
        )

        assertFalse(DuplicateDetector.isDuplicate(second, first))
    }

    @Test
    fun `already merged receipt parent does not swallow another main receipt`() {
        val mergedParent = createCapture(
            id = "merged",
            amountCents = 2000L,
            paidAt = 1_000_000L,
            source = "WECHAT",
            channel = "微信[转账收款] + 微信[转账收款详情]",
            billType = LocalBillType.TYPE_INCOME,
            paymentMethodRaw = "零钱",
        )
        val anotherMain = createCapture(
            id = "main-2",
            amountCents = 2000L,
            paidAt = 1_030_000L,
            source = "WECHAT",
            sourceTxnId = "another-txn:3",
            channel = "微信[转账收款]",
            billType = LocalBillType.TYPE_INCOME,
            paymentMethodRaw = "零钱",
        )

        assertFalse(DuplicateDetector.isDuplicate(anotherMain, mergedParent))
    }

    @Test
    fun `insert merges wechat transfer receipt detail into main`() = runBlocking {
        val dao = InMemoryPaymentCaptureDao()
        dao.items["main"] = createCapture(
            id = "main",
            amountCents = 2000L,
            paidAt = 1_000_000L,
            source = "WECHAT",
            sourceTxnId = "1000050001202612100000000000001:3",
            channel = "微信[转账收款]",
            merchant = "张三",
            assetName = "微信",
            paymentMethodRaw = "零钱",
            billType = LocalBillType.TYPE_INCOME,
        )

        val outcome = CaptureRepository(dao).insert(
            CapturePayload(
                captureId = "detail",
                source = "WECHAT",
                amountCents = 2000L,
                merchant = "张三",
                assetName = "微信",
                paymentMethodRaw = "零钱",
                paidAt = 1_030_000L,
                billType = LocalBillType.TYPE_INCOME,
                channel = "微信[转账收款详情]",
            )
        )

        assertFalse(outcome.inserted)
        assertEquals("main", dao.items["detail"]?.groupId)
        assertEquals(CaptureStatus.PENDING, dao.items["main"]?.status)
    }

    // ---------------- B: 币种（U3-01） ----------------

    @Test
    fun `different currency is not duplicate`() {
        val c1 = createCapture(id = "1", paidAt = 100000L)
        val c2 = createCapture(id = "2", paidAt = 100000L).copy(currency = "USD")
        assertFalse(DuplicateDetector.isDuplicate(c1, c2))
    }

    @Test
    fun `currency compare ignores case`() {
        val c1 = createCapture(id = "1", paidAt = 100000L)
        val c2 = createCapture(id = "2", paidAt = 100000L).copy(currency = "cny")
        assertTrue(DuplicateDetector.isDuplicate(c1, c2))
    }

    @Test
    fun `blank currency defaults to CNY`() {
        val c1 = createCapture(id = "1", paidAt = 100000L).copy(currency = "  ")
        val c2 = createCapture(id = "2", paidAt = 100000L)
        val usd = createCapture(id = "3", paidAt = 100000L).copy(currency = "USD")
        assertTrue(DuplicateDetector.isDuplicate(c1, c2))
        assertFalse(DuplicateDetector.isDuplicate(c1, usd))
    }

    @Test
    fun `transfer income with different currency is not duplicate`() {
        val transfer = createCapture(
            id = "transfer",
            amountCents = 1000L,
            assetName = "微信",
            toAssetName = "招商银行",
            billType = LocalBillType.TYPE_TRANSFER,
        )
        val bankIncome = createCapture(
            id = "income",
            amountCents = 1000L,
            paidAt = 100500L,
            assetName = "招商银行",
            billType = LocalBillType.TYPE_INCOME,
        ).copy(currency = "USD")
        assertFalse(DuplicateDetector.isTransferIncomeDuplicate(bankIncome, transfer))
    }

    // ---------------- D: 商户名参与判重 ----------------

    @Test
    fun `different merchants with same amount and cross channel are merged like AutoAccounting`() {
        // 自动记账只看金额 + 时间窗 + 渠道，不比商户名。
        // 误合并的代价由“已合并提示 + 历史里解除合并”兜底。
        val first = createCapture(
            id = "1",
            amountCents = 400L,
            paidAt = 100000L,
            source = "WECHAT",
            channel = "微信支付",
            merchant = "蜜雪冰城",
        )
        val second = createCapture(
            id = "2",
            amountCents = 400L,
            paidAt = 130000L,
            source = "ALIPAY",
            channel = "支付宝",
            merchant = "瑞幸咖啡",
        )
        assertTrue(DuplicateDetector.isDuplicate(second, first))
        assertTrue(DuplicateDetector.isDuplicate(first, second))
    }

    @Test
    fun `same merchant with same amount and cross channel is still duplicate`() {
        val first = createCapture(
            id = "1",
            amountCents = 400L,
            paidAt = 100000L,
            source = "WECHAT",
            channel = "微信支付",
            merchant = "瑞幸咖啡",
        )
        val second = createCapture(
            id = "2",
            amountCents = 400L,
            paidAt = 130000L,
            source = "SMS",
            channel = "招商银行短信",
            merchant = "瑞幸咖啡",
        )
        assertTrue(DuplicateDetector.isDuplicate(second, first))
    }

    @Test
    fun `merchant containment is treated as the same shop`() {
        val first = createCapture(
            id = "1",
            amountCents = 400L,
            paidAt = 100000L,
            source = "WECHAT",
            channel = "微信支付",
            merchant = "星巴克",
        )
        val second = createCapture(
            id = "2",
            amountCents = 400L,
            paidAt = 130000L,
            source = "SMS",
            channel = "招商银行短信",
            merchant = "星巴克臻选上海烘焙工坊",
        )
        assertTrue(DuplicateDetector.isDuplicate(second, first))
    }

    @Test
    fun `bank merchant does not veto cross-channel duplicate`() {
        val wechat = createCapture(
            id = "1",
            amountCents = 1500L,
            paidAt = 100000L,
            source = "WECHAT",
            channel = "微信支付",
            merchant = "瑞幸咖啡",
        )
        val bank = createCapture(
            id = "2",
            amountCents = 1500L,
            paidAt = 105000L,
            source = "WECHAT",
            channel = "招商银行公众号",
            merchant = "招商银行信用卡",
        )
        assertTrue(DuplicateDetector.isDuplicate(bank, wechat))
    }

    @Test
    fun `real device 4 yuan breakfasts with different txn ids are merged`() {
        // 真机 2026-11-08：两笔 4 元，display_name 分别是“从新改变”和“小霞包”，
        // 微信流水号也不同。自动记账不看商户名、也不看流水号，按渠道不同合并。
        val first = createCapture(
            id = "1",
            amountCents = 400L,
            paidAt = 1794102949795L,
            source = "WECHAT",
            sourceTxnId = "996197016863771892",
            channel = "微信[微信支付-在线支付]",
            merchant = "付款给从新改变(**锋)",
            rawJson = """{"mMap":{"description":"使用建设银行储蓄卡(3529)支付¥4.00","title":"已支付¥4.00","display_name":"从新改变","cachedPayShop":"付款给从新改变(**锋)"}}""",
        )
        val second = createCapture(
            id = "2",
            amountCents = 400L,
            paidAt = 1794102994207L,
            source = "WECHAT",
            sourceTxnId = "8684667364798568946",
            channel = "微信支付[通知-消费]",
            merchant = "付款给从新改变(**锋)",
            rawJson = """{"mMap":{"description":"使用建设银行储蓄卡(3529)支付¥4.00","title":"已支付¥4.00","display_name":"小霞包","cachedPayShop":"付款给从新改变(**锋)"}}""",
        )
        assertTrue(DuplicateDetector.isDuplicate(second, first))
    }

    @Test
    fun `same stale shop but no display name still falls back to merchant`() {
        val first = createCapture(
            id = "1",
            amountCents = 400L,
            paidAt = 100000L,
            source = "WECHAT",
            channel = "微信[微信支付-在线支付]",
            merchant = "付款给从新改变(**锋)",
        )
        val second = createCapture(
            id = "2",
            amountCents = 400L,
            paidAt = 130000L,
            source = "WECHAT",
            channel = "微信支付[通知-消费]",
            merchant = "付款给从新改变(**锋)",
        )
        assertTrue(DuplicateDetector.isDuplicate(second, first))
    }

    @Test
    fun `bank 动账提醒 merchant does not veto cross-channel duplicate`() {
        // 真机数据 2026-11-08 12:46：微信主单先到、银行动账 45 秒后到，
        // 银行侧 merchant=动账提醒，不能拿它和“铁塔能源有限公司”判成两笔。
        val wechat = createCapture(
            id = "wx",
            amountCents = 200L,
            paidAt = 1794113205054L,
            source = "WECHAT",
            channel = "微信[微信支付-在线支付] + 微信支付[通知-消费] + 微信[中国建设银行-支出]",
            merchant = "铁塔能源有限公司",
            rawJson = """{"mMap":{"display_name":"铁塔能源有限公司","description":"使用建设银行储蓄卡(3529)支付¥2.00"}}""",
        )
        val bank = createCapture(
            id = "bank",
            amountCents = 200L,
            paidAt = 1794113223543L,
            source = "com.chinamworld.main",
            channel = "建设银行动账提醒",
            merchant = "动账提醒",
            rawJson = """{"title":"动账提醒","text":"您尾号3529的储蓄账户11月8日12时46分支出人民币2.00元。"}""",
        )
        assertTrue(DuplicateDetector.isDuplicate(bank, wechat))
    }

    @Test
    fun `bank action label is not a trusted merchant`() {
        assertEquals("", DuplicateDetector.trustedMerchantName("动账提醒"))
        assertEquals("", DuplicateDetector.trustedMerchantName("消费提醒"))
    }

    @Test
    fun `generic merchant name does not veto duplicate`() {
        val first = createCapture(
            id = "1",
            amountCents = 400L,
            paidAt = 100000L,
            source = "WECHAT",
            channel = "微信支付",
            merchant = "商户",
        )
        val second = createCapture(
            id = "2",
            amountCents = 400L,
            paidAt = 130000L,
            source = "ALIPAY",
            channel = "支付宝",
            merchant = "瑞幸咖啡",
        )
        assertTrue(DuplicateDetector.isDuplicate(second, first))
    }

    @Test
    fun `transfer income with same currency ignoring case is still duplicate`() {
        val transfer = createCapture(
            id = "transfer",
            amountCents = 1000L,
            assetName = "微信",
            toAssetName = "招商银行",
            billType = LocalBillType.TYPE_TRANSFER,
        )
        val bankIncome = createCapture(
            id = "income",
            amountCents = 1000L,
            paidAt = 100500L,
            assetName = "招商银行",
            billType = LocalBillType.TYPE_INCOME,
        ).copy(currency = "cny")
        assertTrue(DuplicateDetector.isTransferIncomeDuplicate(bankIncome, transfer))
    }

    // ---------------- D2: 真机漏判回归（2026-11-08） ----------------

    @Test
    fun `real device 9_71 alipay notice and bill push are merged`() {
        // 同一笔 9.71：一条是支付宝“交易提醒”通知（merchant=支付宝），
        // 一条是“付款成功”详情推送（merchant=美宜佳）。旧逻辑被商户名否决，漏判成两条待记。
        val notice = createCapture(
            id = "notice",
            amountCents = 971L,
            paidAt = 1794116434557L,
            source = "ALIPAY",
            channel = "支付宝[支出]",
            merchant = "支付宝",
            rawJson = """{"title":"交易提醒","text":"你有一笔9.71元的支出，点击领取6个支付宝积分。","t":1794116434557}""",
        )
        val billPush = createCapture(
            id = "push",
            amountCents = 971L,
            paidAt = 1794116434000L,
            source = "ALIPAY",
            channel = "支付宝[消费-支出]",
            merchant = "海珠江燕路美宜佳",
            rawJson = """[{"mk":"261148134034200016","pl":"{\"title\":\"付款成功\",\"content\":\"{\\\"money\\\":\\\"9.71\\\"}\"}"}]""",
        )
        assertTrue(DuplicateDetector.isDuplicate(billPush, notice))
        assertTrue(DuplicateDetector.isDuplicate(notice, billPush))
    }

    @Test
    fun `real device 0_01 refund bank push merges into wechat refund`() {
        val wechat = createCapture(
            id = "wx",
            amountCents = 1L,
            paidAt = 1794109342000L,
            source = "WECHAT",
            channel = "微信[转账退款]",
            merchant = "微信退款",
            billType = LocalBillType.TYPE_INCOME,
        )
        val bank = createCapture(
            id = "bank",
            amountCents = 1L,
            paidAt = 1794109320000L,
            source = "com.chinamworld.main",
            channel = "建设银行动账提醒",
            merchant = "动账提醒",
            billType = LocalBillType.TYPE_INCOME,
        )
        assertTrue(DuplicateDetector.isDuplicate(bank, wechat))
        assertTrue(DuplicateDetector.isDuplicate(wechat, bank))
    }

    @Test
    fun `real device 19_78 late push is absorbed by RECORDED capture`() = runBlocking {
        val dao = InMemoryPaymentCaptureDao()
        dao.items["recorded"] = createCapture(
            id = "recorded",
            amountCents = 1978L,
            paidAt = 1794111908238L,
            status = CaptureStatus.RECORDED,
            source = "ALIPAY",
            channel = "支付宝[支出]",
            merchant = "动账提醒",
        )
        val outcome = CaptureRepository(dao).insert(
            CapturePayload(
                captureId = "late",
                source = "ALIPAY",
                amountCents = 1978L,
                merchant = "广东岭南通股份有限公司",
                paidAt = 1794111908000L,
                billType = LocalBillType.TYPE_EXPENSE,
                channel = "支付宝[消费-支出]",
            )
        )
        assertFalse(outcome.inserted)
        assertTrue(outcome.mergedIntoRecorded)
        assertEquals(CaptureStatus.DUPLICATE, dao.items["late"]?.status)
        assertEquals("recorded", dao.items["late"]?.groupId)
        assertEquals(CaptureStatus.RECORDED, dao.items["recorded"]?.status)
    }

    @Test
    fun `findDuplicate prefers pending parent over recorded`() {
        val pending = createCapture(id = "pending", status = CaptureStatus.PENDING)
        val recorded = createCapture(id = "recorded", status = CaptureStatus.RECORDED)
        val incoming = createCapture(id = "x", paidAt = 100000L)
        assertEquals("pending", DuplicateDetector.findDuplicate(incoming, listOf(recorded, pending))?.id)
    }

    // ---------------- C: 去重父账单状态（U3-06） ----------------

    @Test
    fun `findDuplicate accepts RECORDED candidate so delayed bank pushes still merge`() {
        val recorded = createCapture(id = "p", status = CaptureStatus.RECORDED)
        val incoming = createCapture(id = "x", paidAt = 100000L)
        assertEquals("p", DuplicateDetector.findDuplicate(incoming, listOf(recorded))?.id)
    }

    @Test
    fun `findDuplicate ignores IGNORED candidate`() {
        val ignored = createCapture(id = "p", status = CaptureStatus.IGNORED)
        val incoming = createCapture(id = "x", paidAt = 100000L)
        assertNull(DuplicateDetector.findDuplicate(incoming, listOf(ignored)))
    }

    @Test
    fun `findDuplicate ignores DUPLICATE candidate without groupId`() {
        val duplicate = createCapture(id = "p", status = CaptureStatus.DUPLICATE)
        val incoming = createCapture(id = "x", paidAt = 100000L)
        assertNull(DuplicateDetector.findDuplicate(incoming, listOf(duplicate)))
    }

    @Test
    fun `findDuplicate still returns AI_DRAFT candidate`() {
        val parent = createCapture(id = "p", status = CaptureStatus.AI_DRAFT)
        val incoming = createCapture(id = "x", paidAt = 100000L)
        assertEquals("p", DuplicateDetector.findDuplicate(incoming, listOf(parent))?.id)
    }

    @Test
    fun `findDuplicate still returns POSSIBLE_DUPLICATE candidate`() {
        val parent = createCapture(id = "p", status = CaptureStatus.POSSIBLE_DUPLICATE)
        val incoming = createCapture(id = "x", paidAt = 100000L)
        assertEquals("p", DuplicateDetector.findDuplicate(incoming, listOf(parent))?.id)
    }

    // ---------------- C: CaptureRepository.insert 候选状态拆分 ----------------

    private fun insertPayload(
        captureId: String,
        paidAt: Long = 100000L,
        assetName: String? = "微信零钱",
        toAssetName: String? = null,
        billType: Int? = LocalBillType.TYPE_EXPENSE,
        source: String = "WECHAT",
        channel: String? = "微信支付",
    ): CapturePayload = CapturePayload(
        captureId = captureId,
        source = source,
        amountCents = 1000L,
        merchant = "瑞幸咖啡",
        assetName = assetName,
        toAssetName = toAssetName,
        paidAt = paidAt,
        billType = billType,
        channel = channel,
    )

    @Test
    fun `insert still merges into PENDING parent`() = runBlocking {
        val dao = InMemoryPaymentCaptureDao()
        dao.items["parent"] = createCapture(id = "parent", status = CaptureStatus.PENDING)
        val outcome = CaptureRepository(dao).insert(insertPayload(captureId = "child"))
        assertFalse(outcome.inserted)
        assertEquals(CaptureStatus.DUPLICATE, dao.items["child"]?.status)
        assertEquals("parent", dao.items["child"]?.groupId)
    }

    @Test
    fun `insert marks child duplicate when parent is already RECORDED`() = runBlocking {
        val dao = InMemoryPaymentCaptureDao()
        dao.items["parent"] = createCapture(id = "parent", status = CaptureStatus.RECORDED)
        val outcome = CaptureRepository(dao).insert(insertPayload(captureId = "new"))
        assertFalse(outcome.inserted)
        assertTrue(outcome.mergedIntoRecorded)
        assertEquals(CaptureStatus.DUPLICATE, dao.items["new"]?.status)
        assertEquals("parent", dao.items["new"]?.groupId)
        // 已记账父单原封不动：不 merge、不改 status
        assertEquals(CaptureStatus.RECORDED, dao.items["parent"]?.status)
        assertNull(dao.items["parent"]?.groupId)
    }

    @Test
    fun `insert does not merge into IGNORED parent`() = runBlocking {
        val dao = InMemoryPaymentCaptureDao()
        dao.items["parent"] = createCapture(id = "parent", status = CaptureStatus.IGNORED)
        val outcome = CaptureRepository(dao).insert(insertPayload(captureId = "new"))
        assertTrue(outcome.inserted)
        assertEquals(CaptureStatus.PENDING, dao.items["new"]?.status)
    }

    @Test
    fun `transfer income dedup still hits RECORDED transfer parent`() = runBlocking {
        val dao = InMemoryPaymentCaptureDao()
        dao.items["transfer"] = createCapture(
            id = "transfer",
            status = CaptureStatus.RECORDED,
            assetName = "微信",
            toAssetName = "招商银行",
            billType = LocalBillType.TYPE_TRANSFER,
        )
        val outcome = CaptureRepository(dao).insert(
            insertPayload(
                captureId = "income",
                paidAt = 102000L,
                assetName = "招商银行",
                billType = LocalBillType.TYPE_INCOME,
                source = "cmb.pb",
                channel = "招商银行[收款]",
            )
        )
        assertFalse(outcome.inserted)
        assertEquals(CaptureStatus.DUPLICATE, dao.items["income"]?.status)
        assertEquals("transfer", dao.items["income"]?.groupId)
        // 只插子记录，不 merge 父单：RECORDED 父单原封不动
        assertEquals(CaptureStatus.RECORDED, dao.items["transfer"]?.status)
        assertNull(dao.items["transfer"]?.groupId)
    }

    @Test
    fun `transfer income dedup ignores IGNORED transfer`() = runBlocking {
        val dao = InMemoryPaymentCaptureDao()
        dao.items["transfer"] = createCapture(
            id = "transfer",
            status = CaptureStatus.IGNORED,
            assetName = "微信",
            toAssetName = "招商银行",
            billType = LocalBillType.TYPE_TRANSFER,
        )
        val outcome = CaptureRepository(dao).insert(
            insertPayload(
                captureId = "income",
                paidAt = 102000L,
                assetName = "招商银行",
                billType = LocalBillType.TYPE_INCOME,
                source = "cmb.pb",
                channel = "招商银行[收款]",
            )
        )
        assertTrue(outcome.inserted)
        assertEquals(CaptureStatus.PENDING, dao.items["income"]?.status)
        assertEquals(CaptureStatus.IGNORED, dao.items["transfer"]?.status)
    }

    /** 内存伪 DAO：findPotentialDuplicates 按真实 SQL 语义过滤（amount + 时间窗口 + status IN）。 */
    private class InMemoryPaymentCaptureDao : PaymentCaptureDao {
        val items = mutableMapOf<String, PaymentCapture>()

        override suspend fun insert(capture: PaymentCapture): Long {
            if (items.containsKey(capture.id)) return -1L
            items[capture.id] = capture
            return 1L
        }

        override suspend fun update(capture: PaymentCapture): Int {
            items[capture.id] = capture
            return 1
        }

        override suspend fun listRecent(limit: Int): List<PaymentCapture> = items.values.toList()

        override suspend fun listByStatuses(statuses: List<String>, limit: Int): List<PaymentCapture> =
            items.values.filter { it.status in statuses }

        override suspend fun listByStatusesPage(statuses: List<String>, limit: Int, offset: Int): List<PaymentCapture> =
            items.values.filter { it.status in statuses }.drop(offset).take(limit)

        override suspend fun findById(id: String): PaymentCapture? = items[id]

        override suspend fun findBySourceTxn(source: String, sourceTxnId: String): PaymentCapture? =
            items.values.firstOrNull { it.source == source && it.sourceTxnId == sourceTxnId }

        override suspend fun countByStatus(statuses: List<String>): Int =
            items.values.count { it.status in statuses }

        override suspend fun updateStatus(id: String, status: String, updatedAt: Long): Int {
            val cur = items[id] ?: return 0
            items[id] = cur.copy(status = status, updatedAt = updatedAt)
            return 1
        }

        override suspend fun updateNote(id: String, note: String?, updatedAt: Long): Int {
            val cur = items[id] ?: return 0
            items[id] = cur.copy(note = note, updatedAt = updatedAt)
            return 1
        }

        override suspend fun updateBillTypeAndSubType(id: String, billType: Int?, subType: Int?, updatedAt: Long): Int {
            val cur = items[id] ?: return 0
            items[id] = cur.copy(billType = billType, subType = subType, updatedAt = updatedAt)
            return 1
        }

        override suspend fun updateAssetName(id: String, assetName: String?, updatedAt: Long): Int {
            val cur = items[id] ?: return 0
            items[id] = cur.copy(assetName = assetName, updatedAt = updatedAt)
            return 1
        }

        override suspend fun updateToAssetName(id: String, toAssetName: String?, updatedAt: Long): Int {
            val cur = items[id] ?: return 0
            items[id] = cur.copy(toAssetName = toAssetName, updatedAt = updatedAt)
            return 1
        }

        override suspend fun resolvePendingToAssetName(oldName: String, newName: String, updatedAt: Long): Int {
            var count = 0
            items.entries.toList().forEach { (id, cur) ->
                if (cur.status == CaptureStatus.PENDING && cur.toAssetName == oldName) {
                    items[id] = cur.copy(toAssetName = newName, updatedAt = updatedAt)
                    count++
                }
            }
            return count
        }

        override suspend fun renameAssetName(oldName: String, newName: String, updatedAt: Long): Int {
            var count = 0
            items.entries.toList().forEach { (id, cur) ->
                if (cur.assetName == oldName) {
                    items[id] = cur.copy(assetName = newName, updatedAt = updatedAt)
                    count++
                }
            }
            return count
        }

        override suspend fun renameToAssetName(oldName: String, newName: String, updatedAt: Long): Int {
            var count = 0
            items.entries.toList().forEach { (id, cur) ->
                if (cur.toAssetName == oldName) {
                    items[id] = cur.copy(toAssetName = newName, updatedAt = updatedAt)
                    count++
                }
            }
            return count
        }

        override suspend fun updateRefundSourceBillId(id: String, billId: Long?, needsLink: Boolean, updatedAt: Long): Int {
            val cur = items[id] ?: return 0
            items[id] = cur.copy(refundSourceBillId = billId, needsRefundLink = needsLink, updatedAt = updatedAt)
            return 1
        }

        override suspend fun updateSplitRequested(id: String, splitRequested: Boolean, updatedAt: Long): Int {
            val cur = items[id] ?: return 0
            items[id] = cur.copy(splitRequested = splitRequested, updatedAt = updatedAt)
            return 1
        }

        override suspend fun updateBookName(id: String, bookName: String?, updatedAt: Long): Int {
            val cur = items[id] ?: return 0
            items[id] = cur.copy(bookName = bookName, updatedAt = updatedAt)
            return 1
        }

        override suspend fun updateExcludeFromStats(id: String, excludeFromStats: Boolean, updatedAt: Long): Int {
            val cur = items[id] ?: return 0
            items[id] = cur.copy(excludeFromStats = excludeFromStats, updatedAt = updatedAt)
            return 1
        }

        override suspend fun updateCategoryName(id: String, categoryName: String?, updatedAt: Long): Int {
            val cur = items[id] ?: return 0
            items[id] = cur.copy(categoryName = categoryName, updatedAt = updatedAt)
            return 1
        }

        override suspend fun updateDraftFields(id: String, note: String?, assetName: String?, categoryName: String?, updatedAt: Long): Int {
            val cur = items[id] ?: return 0
            items[id] = cur.copy(note = note, assetName = assetName, categoryName = categoryName, updatedAt = updatedAt)
            return 1
        }

        override suspend fun findPotentialDuplicates(amountCents: Long, startTime: Long, endTime: Long, statuses: List<String>): List<PaymentCapture> =
            items.values
                .filter { it.amountCents == amountCents && it.paidAt in startTime..endTime && it.status in statuses }
                .sortedBy { it.paidAt }

        override suspend fun listMergedChildren(groupId: String): List<PaymentCapture> =
            items.values.filter { it.groupId == groupId }

        override suspend fun unmerge(id: String, status: String, updatedAt: Long): Int {
            val cur = items[id] ?: return 0
            items[id] = cur.copy(status = status, groupId = null, updatedAt = updatedAt)
            return 1
        }

        override suspend fun deleteById(id: String): Int = if (items.remove(id) != null) 1 else 0

        override suspend fun deleteByStatusesOlderThan(statuses: List<String>, cutoff: Long): Int {
            val keys = items.values.filter { it.status in statuses && it.paidAt < cutoff }.map { it.id }
            keys.forEach { items.remove(it) }
            return keys.size
        }

        override suspend fun deleteByStatuses(statuses: List<String>): Int {
            val keys = items.values.filter { it.status in statuses }.map { it.id }
            keys.forEach { items.remove(it) }
            return keys.size
        }

        override suspend fun resetPendingRefundLinks(updatedAt: Long): Int {
            var count = 0
            items.forEach { (k, v) ->
                if (v.refundSourceBillId != null && v.status != CaptureStatus.RECORDED) {
                    items[k] = v.copy(refundSourceBillId = null, needsRefundLink = true, updatedAt = updatedAt)
                    count++
                }
            }
            return count
        }
    }

    @Test
    fun `refund and bank push merge preserves SUBTYPE_REFUND even when bank arrives first`() {
        val bank = createCapture(
            id = "bank",
            amountCents = 2500L,
            paidAt = 100000L,
            source = "com.chinamworld.main",
            channel = "建设银行动账提醒",
            merchant = "动账提醒",
            billType = LocalBillType.TYPE_INCOME,
        )
        val wechatRefund = createCapture(
            id = "wx",
            amountCents = 2500L,
            paidAt = 102000L,
            source = "WECHAT",
            channel = "微信[零钱提现/退款]",
            merchant = "美团退款",
            billType = LocalBillType.TYPE_INCOME,
        ).copy(
            subType = LocalBillType.SUBTYPE_REFUND,
            needsRefundLink = true,
        )
        assertTrue(DuplicateDetector.isDuplicate(wechatRefund, bank))
        val merged = DuplicateDetector.merge(bank, wechatRefund)
        assertEquals(LocalBillType.TYPE_INCOME, merged.billType)
        assertEquals(LocalBillType.SUBTYPE_REFUND, merged.subType)
        assertTrue(merged.needsRefundLink)
    }

    @Test
    fun `two real merchants containing short bank words like zhongxin or pingan on same channel are NOT merged as bank notification`() {
        val bookstore = createCapture(
            id = "1",
            amountCents = 3500L,
            paidAt = 100000L,
            source = "WECHAT",
            channel = "微信支付",
            merchant = "中信书店",
            billType = LocalBillType.TYPE_EXPENSE,
        )
        val pharmacy = createCapture(
            id = "2",
            amountCents = 3500L,
            paidAt = 110000L,
            source = "WECHAT",
            channel = "微信支付",
            merchant = "平安大药房",
            billType = LocalBillType.TYPE_EXPENSE,
        )
        assertFalse(DuplicateDetector.isDuplicate(pharmacy, bookstore))
    }

    @Test
    fun `real device three 1 yuan alipay purchases in same second plus two notices yield three pending items`() = runBlocking {
        // 真机 2026-11-10 20:15:45：同秒合单三笔 1.00 元（日照**司 / 义乌**司 / 晋江**司，均为农业银行储蓄卡(3077)）
        // 随后到达两条支付宝系统“交易提醒”通知（无卡号信息）。应保留 3 笔待记，且不落单出“支付宝”。
        val dao = InMemoryPaymentCaptureDao()
        val repo = CaptureRepository(dao)

        val d1 = CapturePayload(
            captureId = "d1",
            source = "ALIPAY",
            amountCents = 100L,
            merchant = "日照**司",
            paymentMethodRaw = "农业银行储蓄卡(3077)",
            assetName = "农业银行",
            paidAt = 1794312945000L,
            billType = LocalBillType.TYPE_EXPENSE,
            channel = "支付宝[消费-支出]",
            rawJson = """[{"mk":"261150201545200010","mct":"1794312945000","pl":"{\"link\":\"alipays://platformapi/startapp?appId=20000003&actionType=toBillDetails&tradeNO=2026111023001103031439887398&bizType=TRADE\"}"}]""",
        )
        val d2 = CapturePayload(
            captureId = "d2",
            source = "ALIPAY",
            amountCents = 100L,
            merchant = "义乌**司",
            paymentMethodRaw = "农业银行储蓄卡(3077)",
            assetName = "农业银行",
            paidAt = 1794312945000L,
            billType = LocalBillType.TYPE_EXPENSE,
            channel = "支付宝[消费-支出]",
            rawJson = """[{"mk":"261150201545200012","mct":"1794312945000","pl":"{\"link\":\"alipays://platformapi/startapp?appId=20000003&actionType=toBillDetails&tradeNO=2026111023001103031443710327&bizType=TRADE\"}"}]""",
        )
        val d3 = CapturePayload(
            captureId = "d3",
            source = "ALIPAY",
            amountCents = 100L,
            merchant = "晋江**司",
            paymentMethodRaw = "农业银行储蓄卡(3077)",
            assetName = "农业银行",
            paidAt = 1794312945000L,
            billType = LocalBillType.TYPE_EXPENSE,
            channel = "支付宝[消费-支出]",
            rawJson = """[{"mk":"261150201545200013","mct":"1794312945000","pl":"{\"link\":\"alipays://platformapi/startapp?appId=20000003&actionType=toBillDetails&tradeNO=2026111023001103031441668764&bizType=TRADE\"}"}]""",
        )
        val n1 = CapturePayload(
            captureId = "n1",
            source = "ALIPAY",
            rawType = "NOTICE",
            amountCents = 100L,
            merchant = "支付宝",
            paymentMethodRaw = "支付宝",
            assetName = "建设银行",
            paidAt = 1794312945309L,
            billType = LocalBillType.TYPE_EXPENSE,
            channel = "支付宝[支出]",
            rawJson = """{"title":"交易提醒","text":"你有一笔1.00元的支出，点击领2元电费红包。","t":1794312945309}""",
        )
        val n2 = CapturePayload(
            captureId = "n2",
            source = "ALIPAY",
            rawType = "NOTICE",
            amountCents = 100L,
            merchant = "支付宝",
            paymentMethodRaw = "支付宝",
            assetName = "建设银行",
            paidAt = 1794312945367L,
            billType = LocalBillType.TYPE_EXPENSE,
            channel = "支付宝[支出]",
            rawJson = """{"title":"交易提醒","text":"你有一笔1.00元的支出，点击领取2个支付宝积分。","t":1794312945367}""",
        )

        assertTrue(repo.insert(d1).inserted)
        assertTrue(repo.insert(d2).inserted)
        assertTrue(repo.insert(d3).inserted)
        assertFalse(repo.insert(n1).inserted)
        assertFalse(repo.insert(n2).inserted)

        val pending = dao.items.values.filter { it.status == CaptureStatus.PENDING }
        assertEquals(3, pending.size)
        assertEquals(setOf("日照**司", "义乌**司", "晋江**司"), pending.map { it.merchant }.toSet())
        assertTrue(pending.all { it.assetName == "农业银行" })
    }

    @Test
    fun `same second same merchant alipay orders with different tradeNO are NOT merged`() {
        val first = createCapture(
            id = "1",
            amountCents = 100L,
            paidAt = 1794312945000L,
            source = "ALIPAY",
            channel = "支付宝[消费-支出]",
            merchant = "淘宝店铺",
            rawJson = """[{"pl":"{\"link\":\"alipays://platformapi/startapp?tradeNO=2026111023001103031439887398\"}"}]""",
        )
        val second = createCapture(
            id = "2",
            amountCents = 100L,
            paidAt = 1794312945000L,
            source = "ALIPAY",
            channel = "支付宝[消费-支出]",
            merchant = "淘宝店铺",
            rawJson = """[{"pl":"{\"link\":\"alipays://platformapi/startapp?tradeNO=2026111023001103031443710327\"}"}]""",
        )
        assertFalse(DuplicateDetector.isDuplicate(second, first))
    }

    @Test
    fun `same second alipay replay with same tradeNO IS merged`() {
        val first = createCapture(
            id = "1",
            amountCents = 100L,
            paidAt = 1794312945000L,
            source = "ALIPAY",
            channel = "支付宝[消费-支出]",
            merchant = "淘宝店铺",
            rawJson = """[{"pl":"{\"link\":\"alipays://platformapi/startapp?tradeNO=2026111023001103031439887398\"}"}]""",
        )
        val replay = createCapture(
            id = "2",
            amountCents = 100L,
            paidAt = 1794312945000L,
            source = "ALIPAY",
            channel = "支付宝[消费-支出]",
            merchant = "淘宝店铺",
            rawJson = """[{"pl":"{\"link\":\"alipays://platformapi/startapp?tradeNO=2026111023001103031439887398\"}"}]""",
        )
        assertTrue(DuplicateDetector.isDuplicate(replay, first))
    }

    @Test
    fun `alipay notice arriving before alipay bill push keeps real short merchant and specific bank asset`() {
        val notice = createCapture(
            id = "n",
            amountCents = 100L,
            paidAt = 1794312945309L,
            source = "ALIPAY",
            channel = "支付宝[支出]",
            merchant = "支付宝",
            paymentMethodRaw = "支付宝",
            assetName = "建设银行",
        )
        val billPush = createCapture(
            id = "d",
            amountCents = 100L,
            paidAt = 1794312945000L,
            source = "ALIPAY",
            channel = "支付宝[消费-支出]",
            merchant = "小霞",
            paymentMethodRaw = "农业银行储蓄卡(3077)",
            assetName = "农业银行",
        )
        assertTrue(DuplicateDetector.isDuplicate(billPush, notice))
        val merged = DuplicateDetector.merge(notice, billPush)
        assertEquals("小霞", merged.merchant)
        assertEquals("农业银行", merged.assetName)
        assertEquals("农业银行储蓄卡(3077)", merged.paymentMethodRaw)
    }

    @Test
    fun `sunday two 4 yuan breakfasts and bank card notifications merge cleanly into two separate orders`() = runBlocking {
        // 真机 2026-11-08 09:55~09:56：两笔 4.00 元早餐（从新改变、小霞包），
        // 每笔各自带微信在线支付、微信通知、微信建行公众号、建行 App 动账提醒（无具体商户名）。
        val dao = InMemoryPaymentCaptureDao()
        val repo = CaptureRepository(dao)

        val order1Pay = CapturePayload(
            captureId = "o1_pay",
            source = "WECHAT",
            sourceTxnId = "996197016863771892",
            amountCents = 400L,
            merchant = "付款给从新改变(**锋)",
            paymentMethodRaw = "中国建设银行储蓄账户(3529)",
            assetName = "建设银行(3529)",
            paidAt = 1794102949795L,
            billType = LocalBillType.TYPE_EXPENSE,
            channel = "微信[微信支付-在线支付]",
            rawJson = """{"mMap":{"display_name":"从新改变","cachedPayShop":"付款给从新改变(**锋)"}}""",
        )
        val order1Notice = CapturePayload(
            captureId = "o1_notice",
            source = "WECHAT",
            amountCents = 400L,
            merchant = "微信支付",
            paymentMethodRaw = "微信支付",
            assetName = "微信",
            paidAt = 1794102950083L,
            billType = LocalBillType.TYPE_EXPENSE,
            channel = "微信支付[通知-消费]",
            rawJson = """{"title":"微信支付","text":"[2条]微信支付: 已支付¥4.00","t":1794102950083}""",
        )
        val order1BankOa = CapturePayload(
            captureId = "o1_oa",
            source = "WECHAT",
            sourceTxnId = "2775169407833257589",
            amountCents = 400L,
            merchant = "付款给从新改变(**锋)",
            paymentMethodRaw = "中国建设银行储蓄账户(3529)",
            assetName = "建设银行(3529)",
            paidAt = 1794102949000L,
            billType = LocalBillType.TYPE_EXPENSE,
            channel = "微信[中国建设银行-支出]",
            rawJson = """{"mMap":{"display_name":"中国建设银行","cachedPayShop":"付款给从新改变(**锋)"}}""",
        )
        val order1BankApp = CapturePayload(
            captureId = "o1_bank",
            source = "com.chinamworld.main",
            amountCents = 400L,
            merchant = "动账提醒",
            paymentMethodRaw = "建设银行储蓄账户(3529)",
            assetName = "建设银行(3529)",
            paidAt = 1794102900000L,
            billType = LocalBillType.TYPE_EXPENSE,
            channel = "建设银行动账提醒",
            rawJson = """{"title":"动账提醒","text":"您尾号3529的储蓄账户11月8日9时55分支出人民币4.00元。"}""",
        )

        val order2Pay = CapturePayload(
            captureId = "o2_pay",
            source = "WECHAT",
            sourceTxnId = "8684667364798568946",
            amountCents = 400L,
            merchant = "付款给从新改变(**锋)",
            paymentMethodRaw = "中国建设银行储蓄账户(3529)",
            assetName = "建设银行(3529)",
            paidAt = 1794102994207L,
            billType = LocalBillType.TYPE_EXPENSE,
            channel = "微信[微信支付-在线支付]",
            rawJson = """{"mMap":{"display_name":"小霞包","cachedPayShop":"付款给从新改变(**锋)"}}""",
        )
        val order2Notice = CapturePayload(
            captureId = "o2_notice",
            source = "WECHAT",
            amountCents = 400L,
            merchant = "微信支付",
            paymentMethodRaw = "微信支付",
            assetName = "微信",
            paidAt = 1794102994505L,
            billType = LocalBillType.TYPE_EXPENSE,
            channel = "微信支付[通知-消费]",
            rawJson = """{"title":"微信支付","text":"[3条]微信支付: 已支付¥4.00","t":1794102994505}""",
        )
        val order2BankOa = CapturePayload(
            captureId = "o2_oa",
            source = "WECHAT",
            sourceTxnId = "5186684548444689989",
            amountCents = 400L,
            merchant = "付款给从新改变(**锋)",
            paymentMethodRaw = "中国建设银行储蓄账户(3529)",
            assetName = "建设银行(3529)",
            paidAt = 1794102994000L,
            billType = LocalBillType.TYPE_EXPENSE,
            channel = "微信[中国建设银行-支出]",
            rawJson = """{"mMap":{"display_name":"中国建设银行","cachedPayShop":"付款给从新改变(**锋)"}}""",
        )
        val order2BankApp = CapturePayload(
            captureId = "o2_bank",
            source = "com.chinamworld.main",
            amountCents = 400L,
            merchant = "动账提醒",
            paymentMethodRaw = "建设银行储蓄账户(3529)",
            assetName = "建设银行(3529)",
            paidAt = 1794102960000L,
            billType = LocalBillType.TYPE_EXPENSE,
            channel = "建设银行动账提醒",
            rawJson = """{"title":"动账提醒","text":"您尾号3529的储蓄账户11月8日9时56分支出人民币4.00元。"}""",
        )

        assertTrue(repo.insert(order1Pay).inserted)
        assertFalse(repo.insert(order1Notice).inserted)
        assertFalse(repo.insert(order1BankOa).inserted)
        assertFalse(repo.insert(order1BankApp).inserted)

        assertTrue(repo.insert(order2Pay).inserted)
        assertFalse(repo.insert(order2Notice).inserted)
        assertFalse(repo.insert(order2BankOa).inserted)
        assertFalse(repo.insert(order2BankApp).inserted)

        val pending = dao.items.values.filter { it.status == CaptureStatus.PENDING }
        assertEquals(2, pending.size)
        assertEquals("o1_pay", dao.items["o1_bank"]?.groupId)
        assertEquals("o2_pay", dao.items["o2_bank"]?.groupId)
    }

    // ---------------- E: 空 / 非正金额不参与判重（B4-2） ----------------

    @Test
    fun `two records without amount on different channels are NOT duplicate`() {
        val wechat = createCapture(id = "1", paidAt = 100000L, source = "WECHAT", channel = "微信支付")
            .copy(amountCents = null, needsAmount = true)
        val bankSms = createCapture(id = "2", paidAt = 100000L, source = "SMS", channel = "招商银行短信")
            .copy(amountCents = null, needsAmount = true)
        assertFalse(DuplicateDetector.isDuplicate(bankSms, wechat))
        assertFalse(DuplicateDetector.isDuplicate(wechat, bankSms))
    }

    @Test
    fun `zero amount records are NOT duplicate`() {
        val first = createCapture(id = "1", paidAt = 100000L, source = "WECHAT", channel = "微信支付")
            .copy(amountCents = 0L, needsAmount = true)
        val second = createCapture(id = "2", paidAt = 100000L, source = "SMS", channel = "招商银行短信")
            .copy(amountCents = 0L, needsAmount = true)
        assertFalse(DuplicateDetector.isDuplicate(second, first))

        // 一侧 0、一侧正数同样不能合并。
        val positive = createCapture(id = "3", paidAt = 100000L, amountCents = 100L)
        assertFalse(DuplicateDetector.isDuplicate(positive, first))
    }

    @Test
    fun `negative amount records are NOT duplicate`() {
        val first = createCapture(id = "1", paidAt = 100000L, source = "WECHAT", channel = "微信支付")
            .copy(amountCents = -100L)
        val second = createCapture(id = "2", paidAt = 100000L, source = "SMS", channel = "招商银行短信")
            .copy(amountCents = -100L)
        assertFalse(DuplicateDetector.isDuplicate(second, first))

        val positive = createCapture(id = "3", paidAt = 100000L, amountCents = 100L)
        assertFalse(DuplicateDetector.isDuplicate(positive, first))
    }

    @Test
    fun `findDuplicate ignores candidate without amount`() {
        val incoming = createCapture(id = "in", paidAt = 100000L)
        val noAmount = createCapture(
            id = "no-amount",
            paidAt = 100000L,
            source = "SMS",
            channel = "招商银行短信",
        ).copy(amountCents = null, needsAmount = true)
        assertNull(DuplicateDetector.findDuplicate(incoming, listOf(noAmount)))
    }
}
