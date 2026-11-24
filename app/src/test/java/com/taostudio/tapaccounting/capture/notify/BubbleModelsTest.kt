package com.taostudio.tapaccounting.capture.notify

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 抽取后的气泡纯数据与常量锁定：
 * 固定深色浮层色板、AI 超时口径、peek 后台状态枚举。
 *
 * 不依赖 Android View/Handler，可直接跑 JVM 单测。
 */
class BubbleModelsTest {

    @Test
    fun `fixed overlay palette stays dark and theme independent`() {
        assertEquals("#F51E1E1C", BubbleStyle.CARD_BG)
        assertEquals("#F4F3EE", BubbleStyle.CARD_TEXT_PRIMARY)
        assertEquals("#2DD4BF", BubbleStyle.PRIMARY_BTN_BG)
        assertEquals("#EE1E1E1C", BubbleStyle.PEEK_BG)
        assertEquals("#F2DC4C3E", BubbleStyle.HOT_BG)
    }

    @Test
    fun `ai timeout stays at twenty five seconds`() {
        assertEquals(25_000L, AI_TIMEOUT_MS)
    }

    @Test
    fun `peek background statuses stay exhaustive`() {
        assertEquals(
            listOf("IDLE", "WORKING", "READY", "ERROR"),
            PeekBgStatus.values().map { it.name },
        )
    }
}
