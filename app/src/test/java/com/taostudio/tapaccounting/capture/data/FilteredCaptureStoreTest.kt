package com.taostudio.tapaccounting.capture.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class FilteredCaptureStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun newStore(): FilteredCaptureStore {
        val dir = tempFolder.newFolder()
        return FilteredCaptureStore(
            recordsFile = File(dir, FilteredCaptureStore.RECORDS_FILE_NAME),
            allowlistFile = File(dir, FilteredCaptureStore.ALLOWLIST_FILE_NAME),
        )
    }

    @Test
    fun `ring buffer keeps latest 100 records ordered by receivedAt desc`() {
        val store = newStore()
        for (i in 1..115) {
            store.record(
                source = "com.android.phone",
                rawType = "DATA",
                rawJson = """{"sender":"95555","body":"第${i}条短信"}""",
                merchant = null,
                receivedAt = 1_000L + i,
                reason = "未命中规则且未识别到金额",
            )
        }

        val list = store.list()
        assertEquals(100, list.size)
        assertEquals(1_115L, list.first().receivedAt)
        assertEquals(1_016L, list.last().receivedAt)
        assertFalse(list.any { it.rawJson.contains("第15条短信") })
        assertTrue(list.any { it.rawJson.contains("第16条短信") })
    }

    @Test
    fun `deduplicates identical rawJson and refreshes timestamp`() {
        val store = newStore()
        val raw = """{"sender":"95555","body":"【招商银行】验证码123456"}"""
        store.record("com.android.phone", "DATA", raw, null, 1_000L, "未命中")
        store.record("com.android.phone", "DATA", """{"sender":"95555","body":"其他"}""", null, 2_000L, "未命中")
        store.record("com.android.phone", "DATA", raw, "招商银行", 3_000L, "未命中")

        val list = store.list()
        assertEquals(2, list.size)
        assertEquals(raw, list.first().rawJson)
        assertEquals(3_000L, list.first().receivedAt)
        assertEquals("招商银行", list.first().merchant)
    }

    @Test
    fun `remove and clear update persisted records`() {
        val store = newStore()
        val first = store.record("com.android.phone", "DATA", """{"body":"A"}""", null, 1_000L, "未命中")
        store.record("com.android.phone", "DATA", """{"body":"B"}""", null, 2_000L, "未命中")

        assertTrue(store.remove(first.id))
        assertEquals(1, store.list().size)
        assertFalse(store.remove("non-existent"))

        store.clear()
        assertTrue(store.list().isEmpty())
    }

    @Test
    fun `allowlist matches case-insensitively across source merchant and rawJson`() {
        val store = newStore()
        assertTrue(store.addAllowlistKeyword("95555"))
        assertTrue(store.addAllowlistKeyword("【招商银行】"))
        assertTrue(store.addAllowlistKeyword("CMB.PB"))
        assertFalse(store.addAllowlistKeyword("cmb.pb")) // 忽略大小写去重
        assertFalse(store.addAllowlistKeyword("   "))

        assertEquals(3, store.listAllowlist().size)

        // 匹配 rawJson 中的 sender / 签名
        assertTrue(
            store.matchesAllowlist(
                source = "com.android.phone",
                merchant = null,
                rawJson = """{"sender":"95555","body":"余额提醒"}""",
            ),
        )
        assertTrue(
            store.matchesAllowlist(
                source = "com.android.phone",
                merchant = null,
                rawJson = """{"body":"【招商银行】预授权提醒"}""",
            ),
        )
        // 匹配 source（忽略大小写）
        assertTrue(
            store.matchesAllowlist(
                source = "cmb.pb",
                merchant = null,
                rawJson = """{"title":"动账通知","text":"其他消息"}""",
            ),
        )
        // 匹配 merchant
        assertTrue(store.addAllowlistKeyword("ChatGPT"))
        assertTrue(
            store.matchesAllowlist(
                source = "WECHAT",
                merchant = "Google*chatgpt",
                rawJson = """{"text":"普通提醒"}""",
            ),
        )
        // 不匹配
        assertFalse(
            store.matchesAllowlist(
                source = "com.tencent.mm",
                merchant = "张三",
                rawJson = """{"text":"晚上一起吃饭"}""",
            ),
        )

        assertTrue(store.removeAllowlistKeyword("cmb.pb"))
        assertFalse(
            store.matchesAllowlist(
                source = "cmb.pb",
                merchant = null,
                rawJson = """{"title":"动账通知","text":"其他消息"}""",
            ),
        )
    }

    @Test
    fun `extractSuggestedKeywords extracts sms sender signature notice title and source`() {
        val smsKeywords = FilteredCaptureStore.extractSuggestedKeywords(
            source = "com.android.phone",
            merchant = null,
            rawJson = """{"sender":"95555","body":"【招商银行】您账户4852于11月30日预授权冻结提醒"}""",
        )
        assertEquals(listOf("95555", "【招商银行】", "com.android.phone"), smsKeywords)

        val noticeKeywords = FilteredCaptureStore.extractSuggestedKeywords(
            source = "cmb.pb",
            merchant = "招行信用卡",
            rawJson = """{"title":"招商银行","text":"【招商银行】您的账单提醒"}""",
        )
        assertEquals(listOf("【招商银行】", "招商银行", "招行信用卡", "cmb.pb"), noticeKeywords)
    }
}
