package com.taostudio.tapaccounting.capture.ingest

import com.taostudio.tapaccounting.capture.contract.CaptureStatus
import com.taostudio.tapaccounting.capture.data.PaymentCapture
import com.taostudio.tapaccounting.data.local.entity.Bill
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptureBillMatchTest {

    private fun expense(
        amount: Double,
        groupId: String? = null,
        subType: Int = Bill.SUBTYPE_NORMAL,
        type: Int = Bill.TYPE_EXPENSE,
    ): Bill = Bill(
        type = type,
        subType = subType,
        amount = amount,
        time = 1793973710000L,
        paymentGroupId = groupId,
    )

    @Test
    fun `single bill with exact amount matches`() {
        assertTrue(CaptureBillMatch.matches(listOf(expense(37.77)), 3777L))
    }

    @Test
    fun `split bills sum matches original payment`() {
        val bills = listOf(
            expense(1.51, "g1"),
            expense(5.58, "g1"),
            expense(2.40, "g1"),
            expense(9.75, "g1"),
            expense(5.51, "g1"),
            expense(9.97, "g1"),
            expense(2.55, "g1"),
            expense(0.50, "g1"),
        )
        assertTrue(CaptureBillMatch.matches(bills, 3777L))
    }

    @Test
    fun `split bills from different groups do not combine`() {
        val bills = listOf(
            expense(20.00, "g1"),
            expense(17.77, "g2"),
        )
        assertFalse(CaptureBillMatch.matches(bills, 3777L))
    }

    @Test
    fun `refund bills do not count as already recorded expense`() {
        val bills = listOf(
            expense(37.77, "g1", subType = Bill.SUBTYPE_REFUND),
        )
        assertFalse(CaptureBillMatch.matches(bills, 3777L))
    }

    @Test
    fun `income bills do not count`() {
        val bills = listOf(
            expense(37.77, "g1", type = Bill.TYPE_INCOME),
        )
        assertFalse(CaptureBillMatch.matches(bills, 3777L))
    }

    private fun capture(
        id: String,
        merchant: String?,
        sourceTxnId: String? = null,
        source: String = "WECHAT",
        status: String = CaptureStatus.RECORDED,
        rawJson: String? = null,
    ): PaymentCapture = PaymentCapture(
        id = id,
        source = source,
        sourceTxnId = sourceTxnId,
        amountCents = 400L,
        currency = "CNY",
        merchant = merchant,
        paidAt = 1793973710000L,
        capturedAt = 1793973710000L,
        status = status,
        rawJson = rawJson,
        createdAt = 1793973710000L,
        updatedAt = 1793973710000L,
    )

    private fun sameRecord(recorded: List<PaymentCapture>, incoming: PaymentCapture): Boolean =
        CaptureBillMatch.hasPossiblySameRecord(recorded, incoming)

    @Test
    fun `same amount with clearly different merchants is not the same record`() {
        assertFalse(
            sameRecord(
                recorded = listOf(capture("a", "蜜雪冰城")),
                incoming = capture("b", "瑞幸咖啡", status = CaptureStatus.PENDING),
            )
        )
    }

    @Test
    fun `same amount with same merchant is still a possible duplicate`() {
        assertTrue(
            sameRecord(
                recorded = listOf(capture("a", "瑞幸咖啡")),
                incoming = capture("b", "瑞幸咖啡", status = CaptureStatus.PENDING),
            )
        )
    }

    @Test
    fun `unknown merchant keeps amount-only fallback`() {
        assertTrue(
            sameRecord(
                recorded = listOf(capture("a", null)),
                incoming = capture("b", "瑞幸咖啡", status = CaptureStatus.PENDING),
            )
        )
    }

    @Test
    fun `same merchant but different wechat txn ids are two payments`() {
        // 真机数据 2026-11-08：同一摊位两笔 4 元，merchant 完全相同，微信流水号不同。
        assertFalse(
            sameRecord(
                recorded = listOf(capture("a", "付款给从新改变(**锋)", sourceTxnId = "996197016863771892")),
                incoming = capture(
                    "b",
                    "付款给从新改变(**锋)",
                    sourceTxnId = "8684667364798568946",
                    status = CaptureStatus.PENDING,
                ),
            )
        )
    }

    @Test
    fun `same wechat txn id is the same payment`() {
        assertTrue(
            sameRecord(
                recorded = listOf(capture("a", "付款给从新改变(**锋)", sourceTxnId = "996197016863771892")),
                incoming = capture(
                    "b",
                    "付款给从新改变(**锋)",
                    sourceTxnId = "996197016863771892",
                    status = CaptureStatus.PENDING,
                ),
            )
        )
    }

    @Test
    fun `stale cached shop with different display name is not the same record`() {
        assertFalse(
            sameRecord(
                recorded = listOf(
                    capture(
                        "a",
                        "付款给从新改变(**锋)",
                        rawJson = """{"mMap":{"display_name":"从新改变","cachedPayShop":"付款给从新改变(**锋)"}}""",
                    ),
                ),
                incoming = capture(
                    "b",
                    "付款给从新改变(**锋)",
                    status = CaptureStatus.PENDING,
                    rawJson = """{"mMap":{"display_name":"小霞包","cachedPayShop":"付款给从新改变(**锋)"}}""",
                ),
            )
        )
    }

    @Test
    fun `different source without comparable txn falls back to merchant`() {
        assertTrue(
            sameRecord(
                recorded = listOf(capture("a", "付款给从新改变(**锋)", sourceTxnId = "123", source = "WECHAT")),
                incoming = capture(
                    "b",
                    "付款给从新改变(**锋)",
                    sourceTxnId = "456",
                    source = "SMS",
                    status = CaptureStatus.PENDING,
                ),
            )
        )
    }
}
