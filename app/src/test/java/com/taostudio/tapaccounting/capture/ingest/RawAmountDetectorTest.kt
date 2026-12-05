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

    @Test
    fun `detects cmb preauth foreign currency and rmb without yuan`() {
        val sms = """{"sender":"95555","body":"【招商银行】您账户4852于11月30日10:16在GOOGLE*CHATGPT         MOUNTAIN VIEW CA预授权冻结USD21.19（人民币141.02），请留意后续扣款通知。"}"""
        assertTrue(RawAmountDetector.hasAmount(sms))
    }

    @Test
    fun `detects chinese currency words without yuan`() {
        assertTrue(RawAmountDetector.hasAmount("消费人民币141.02"))
        assertTrue(RawAmountDetector.hasAmount("入账人民币 13.00"))
        assertTrue(RawAmountDetector.hasAmount("冻结美元21.19"))
        assertTrue(RawAmountDetector.hasAmount("扣款港币100"))
        assertTrue(RawAmountDetector.hasAmount("扣款港元1,200.50"))
        assertTrue(RawAmountDetector.hasAmount("消费欧元9.99"))
        assertTrue(RawAmountDetector.hasAmount("消费英镑50"))
        assertTrue(RawAmountDetector.hasAmount("消费日元1200"))
        assertTrue(RawAmountDetector.hasAmount("消费韩元5000"))
        assertTrue(RawAmountDetector.hasAmount("消费台币100"))
        assertTrue(RawAmountDetector.hasAmount("消费澳元10"))
        assertTrue(RawAmountDetector.hasAmount("消费加元10"))
        assertTrue(RawAmountDetector.hasAmount("消费新元10"))
        assertTrue(RawAmountDetector.hasAmount("消费瑞郎10"))
        assertTrue(RawAmountDetector.hasAmount("消费泰铢100"))
        assertTrue(RawAmountDetector.hasAmount("消费兹罗提20"))
    }

    @Test
    fun `detects iso currency codes case-insensitively with word boundaries`() {
        assertTrue(RawAmountDetector.hasAmount("预授权USD21.19"))
        assertTrue(RawAmountDetector.hasAmount("预授权 usd 21.19"))
        assertTrue(RawAmountDetector.hasAmount("消费 CNY 141.02"))
        assertTrue(RawAmountDetector.hasAmount("消费 RMB141.02"))
        assertTrue(RawAmountDetector.hasAmount("HKD100 / EUR 9.99 / GBP 10"))
        assertTrue(RawAmountDetector.hasAmount("JPY 1200 / KRW 5000 / SGD 10"))
        assertTrue(RawAmountDetector.hasAmount("AUD 10 / CAD 10 / TWD 100"))
        assertTrue(RawAmountDetector.hasAmount("MOP 100 / PLN 20 / CHF 10 / THB 100"))
        assertTrue(RawAmountDetector.hasAmount("扣款 21.19 USD"))
        // 英文单词粘连不应误判
        assertFalse(RawAmountDetector.hasAmount("CLOUD20 / MYUSD21 / FOORMB10"))
    }

    @Test
    fun `detects foreign currency symbols without matching shell variables`() {
        assertTrue(RawAmountDetector.hasAmount("Charged $21.19 at Google"))
        assertTrue(RawAmountDetector.hasAmount("Charged US$21.19"))
        assertTrue(RawAmountDetector.hasAmount("Paid €9.99"))
        assertTrue(RawAmountDetector.hasAmount("Paid £10.00"))
        assertFalse(RawAmountDetector.hasAmount("echo \$HOME and \$PATH and bare $"))
        assertFalse(RawAmountDetector.hasAmount("token\$123 should not match"))
    }
}
