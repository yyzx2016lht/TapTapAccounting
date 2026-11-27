package com.taostudio.tapaccounting.capture.ingest

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RawAmountDetectorTest {

    @Test
    fun `detects amount in bank notification without currency symbol`() {
        val raw = """{"mMap":{"description":"交易时间:2026-11-25 19:02:44\n交易类型:收入\n交易金额:26.61\n交易说明:点击查看余额"}}"""
        assertTrue(RawAmountDetector.hasAmount(raw))
    }

    @Test
    fun `detects currency symbol and yuan suffix`() {
        assertTrue(RawAmountDetector.hasAmount("使用招商银行储蓄卡(4852)支付￥9.00"))
        assertTrue(RawAmountDetector.hasAmount("退款26.61元已到账"))
        assertTrue(RawAmountDetector.hasAmount("打车12块"))
    }

    @Test
    fun `detects json money fields`() {
        assertTrue(RawAmountDetector.hasAmount("""{"money":18.0,"status":"成功"}"""))
        assertTrue(RawAmountDetector.hasAmount("""{"amountCents":1800}"""))
    }

    @Test
    fun `ignores ordinary chat without amount`() {
        assertFalse(
            RawAmountDetector.hasAmount(
                """{"title":"在吗","text":"今天聊得怎么样？晚上一起吃饭","t":1795604559787}""",
            ),
        )
    }

    @Test
    fun `ignores dates and card tails`() {
        assertFalse(RawAmountDetector.hasAmount("""{"time":"2026-11-25 19:03:07"}"""))
        assertFalse(RawAmountDetector.hasAmount("""{"card":"尾号3529","type":"储蓄卡"}"""))
        assertFalse(RawAmountDetector.hasAmount("""{"text":"签到 3/7 天"}"""))
    }
}
