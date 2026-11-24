package com.taostudio.tapaccounting

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/**
 * W2-4 拆分后的纯函数回归：这些逻辑从 ChatActivity / ChatAdapters 原样抽出，
 * 只锁行为，不依赖 Android 运行时。
 */
class ChatDecompositionHelpersTest {

    // --- isTransientStatusText -------------------------------------------------

    @Test
    fun transientStatus_emptyIsTransient() {
        assertTrue(isTransientStatusText(""))
    }

    @Test
    fun transientStatus_knownStatusTextsAreTransient() {
        ChatLoadingStatusTexts.forEach { text ->
            assertTrue("expected transient: $text", isTransientStatusText(text))
        }
    }

    @Test
    fun transientStatus_shortStatusLikeTextIsTransient() {
        assertTrue(isTransientStatusText("正在从3张图片生成账单..."))
        assertTrue(isTransientStatusText("正在思考..."))
        assertTrue(isTransientStatusText("正在识别票据..."))
        assertTrue(isTransientStatusText("正在整理账单..."))
    }

    @Test
    fun transientStatus_streamingBodyIsNotTransient() {
        assertFalse(isTransientStatusText("今天这笔咖啡 18.5 元，已记到餐饮分类。"))
        assertFalse(
            isTransientStatusText("正在为你整理这份特别特别长的正式回复内容，它属于流式正文而不是状态提示...")
        )
        assertFalse(isTransientStatusText("正在分析\n这里是多行正文..."))
        assertFalse(isTransientStatusText("普通文本"))
    }

    // --- parseChatTimeToMillis -------------------------------------------------

    @Test
    fun parseTime_blankFallsBackToNowProvider() {
        val value = parseChatTimeToMillis(
            timeStr = "",
            locale = Locale.US,
            currentYearProvider = { 2025 },
            nowProvider = { 12345L }
        )
        assertEquals(12345L, value)
    }

    @Test
    fun parseTime_fullFormatMatchesSimpleDateFormat() {
        val text = "2026-11-24 08:15:30"
        val expected = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).parse(text)!!.time
        val value = parseChatTimeToMillis(
            timeStr = text,
            locale = Locale.US,
            currentYearProvider = { 2000 },
            nowProvider = { -1L }
        )
        assertEquals(expected, value)
    }

    @Test
    fun parseTime_partialFormatUsesProvidedYear() {
        val value = parseChatTimeToMillis(
            timeStr = "03-05 09:10",
            locale = Locale.US,
            currentYearProvider = { 2025 },
            nowProvider = { -1L }
        )
        val calendar = Calendar.getInstance(Locale.US).apply { timeInMillis = value }
        assertEquals(2025, calendar.get(Calendar.YEAR))
        assertEquals(Calendar.MARCH, calendar.get(Calendar.MONTH))
        assertEquals(5, calendar.get(Calendar.DAY_OF_MONTH))
        assertEquals(9, calendar.get(Calendar.HOUR_OF_DAY))
        assertEquals(10, calendar.get(Calendar.MINUTE))
    }

    @Test
    fun parseTime_unparseableFallsBackToNowProvider() {
        val value = parseChatTimeToMillis(
            timeStr = "不是时间",
            locale = Locale.US,
            currentYearProvider = { 2025 },
            nowProvider = { 777L }
        )
        assertEquals(777L, value)
    }

    // --- calculateWaveBarCount -------------------------------------------------

    @Test
    fun waveBarCount_staysWithinEightAndThirtySix() {
        val cases = listOf(
            1 to 120,
            3 to 160,
            8 to 200,
            20 to 260,
            60 to 320,
            180 to 400
        )
        cases.forEach { (duration, width) ->
            val count = calculateWaveBarCount(duration, width, 1f)
            assertTrue("duration=$duration width=$width count=$count", count in 8..36)
        }
    }

    @Test
    fun waveBarCount_longerDurationNeverShrinksForSameWidth() {
        val width = 300
        var previous = 0
        listOf(1, 3, 8, 20, 60).forEach { duration ->
            val count = calculateWaveBarCount(duration, width, 2f)
            assertTrue("count should not shrink: $duration", count >= previous)
            previous = count
        }
    }

    @Test
    fun waveBarCount_narrowWidthIsClampedToMinimum() {
        assertEquals(8, calculateWaveBarCount(durationSec = 1, waveWidthPx = 10, density = 1f))
    }

    // --- buildSingleBillSummaryText -------------------------------------------

    @Test
    fun billSummary_joinsRemarkCategoryAmountAndAccount() {
        val json = JSONObject()
            .put("remarks", "午餐")
            .put("category_name", "餐饮")
            .put("amount", 12.34)
            .put("currency", "CNY")
            .put("asset_name", "招行")
        val expectedAmount = String.format("%.2f", 12.34)
        assertEquals(
            "午餐 · 餐饮 · $expectedAmount CNY · 招行",
            buildSingleBillSummaryText(json)
        )
    }

    @Test
    fun billSummary_supportsCamelCaseAliases() {
        val json = JSONObject()
            .put("remark", "打车")
            .put("categoryName", "交通")
            .put("amount", 0.0)
            .put("currency", "USD")
            .put("accountName", "支付宝")
        assertEquals("打车 · 交通 · 支付宝", buildSingleBillSummaryText(json))
    }

    @Test
    fun billSummary_isCappedAt120Chars() {
        val longRemark = "账".repeat(200)
        val json = JSONObject()
            .put("remarks", longRemark)
            .put("category_name", "餐饮")
        val text = buildSingleBillSummaryText(json)
        assertEquals(120, text.length)
        assertTrue(text.startsWith("账账账"))
    }

    @Test
    fun billSummary_emptyJsonYieldsEmptyString() {
        assertEquals("", buildSingleBillSummaryText(JSONObject()))
    }

    // --- 删除级联的用户/助手类型判定 ------------------------------------------

    @Test
    fun cascadeUserTypes_includeFileMessages() {
        assertEquals(
            listOf(
                ChatActivity.MSG_TYPE_USER_TEXT,
                ChatActivity.MSG_TYPE_USER_IMAGE,
                ChatActivity.MSG_TYPE_USER_VOICE,
                ChatActivity.MSG_TYPE_USER_FILE
            ),
            chatCascadeUserTypes()
        )
        assertTrue(ChatActivity.MSG_TYPE_USER_FILE in chatCascadeUserTypes())
    }

    @Test
    fun cascadeAssistantTypes_coverTextAndBill() {
        assertEquals(
            listOf(ChatActivity.MSG_TYPE_AI_TEXT, ChatActivity.MSG_TYPE_AI_BILL),
            chatCascadeAssistantTypes()
        )
    }

    @Test
    fun isChatUserMessageType_matchesAllUserTypesIncludingFile() {
        assertTrue(isChatUserMessageType(ChatActivity.MSG_TYPE_USER_TEXT))
        assertTrue(isChatUserMessageType(ChatActivity.MSG_TYPE_USER_IMAGE))
        assertTrue(isChatUserMessageType(ChatActivity.MSG_TYPE_USER_VOICE))
        assertTrue(isChatUserMessageType(ChatActivity.MSG_TYPE_USER_FILE))
        assertFalse(isChatUserMessageType(ChatActivity.MSG_TYPE_AI_TEXT))
        assertFalse(isChatUserMessageType(ChatActivity.MSG_TYPE_AI_BILL))
    }
}
