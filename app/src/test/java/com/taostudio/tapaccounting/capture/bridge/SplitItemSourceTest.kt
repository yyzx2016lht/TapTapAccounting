package com.taostudio.tapaccounting.capture.bridge

import com.taostudio.tapaccounting.capture.ui.SplitConfirmSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R08：SplitItem 来源字段与拆单徽标文案（纯函数；inferred 标记须保留）。
 */
class SplitItemSourceTest {

    @Test
    fun splitItem_defaultSourceIsNull_inferredPreserved() {
        val item = CaptureBridgeClient.SplitItem(
            name = "可乐",
            amountCents = 300L,
            categoryName = "饮料",
        )
        assertNull(item.source)
        assertEquals(false, item.inferred)
        val inferredItem = item.copy(inferred = true, source = CaptureBridgeClient.SplitItemSource.AI)
        assertTrue(inferredItem.inferred)
        assertEquals(CaptureBridgeClient.SplitItemSource.AI, inferredItem.source)
    }

    @Test
    fun splitItemSource_label() {
        assertEquals("手动", CaptureBridgeClient.SplitItemSource.label("MANUAL"))
        assertEquals("规则", CaptureBridgeClient.SplitItemSource.label("RULE"))
        assertEquals("AI", CaptureBridgeClient.SplitItemSource.label("AI"))
        assertNull(CaptureBridgeClient.SplitItemSource.label(null))
        assertNull(CaptureBridgeClient.SplitItemSource.label(""))
        assertNull(CaptureBridgeClient.SplitItemSource.label("UNKNOWN"))
    }

    @Test
    fun splitItemSource_normalize_caseInsensitive() {
        assertEquals("MANUAL", CaptureBridgeClient.SplitItemSource.normalize("manual"))
        assertEquals("RULE", CaptureBridgeClient.SplitItemSource.normalize(" rule "))
        assertEquals("AI", CaptureBridgeClient.SplitItemSource.normalize("ai"))
        assertNull(CaptureBridgeClient.SplitItemSource.normalize(null))
        assertNull(CaptureBridgeClient.SplitItemSource.normalize("  "))
        assertNull(CaptureBridgeClient.SplitItemSource.normalize("OTHER"))
    }

    @Test
    fun splitConfirmSource_effectiveFallbackManual() {
        assertEquals("AI", SplitConfirmSource.effectiveSource("AI"))
        assertEquals("RULE", SplitConfirmSource.effectiveSource("RULE"))
        assertEquals("MANUAL", SplitConfirmSource.effectiveSource("MANUAL"))
        // 旧数据 null / 未知 -> 手动兜底
        assertEquals("MANUAL", SplitConfirmSource.effectiveSource(null))
        assertEquals("MANUAL", SplitConfirmSource.effectiveSource("UNKNOWN"))
        assertEquals("手动", SplitConfirmSource.sourceLabel(null))
        assertEquals("手动", SplitConfirmSource.sourceLabel("MANUAL"))
        assertEquals("规则", SplitConfirmSource.sourceLabel("RULE"))
        assertEquals("AI", SplitConfirmSource.sourceLabel("AI"))
    }

    @Test
    fun splitConfirmSource_inferredAndSourceCoexist() {
        // inferred 是金额推算标记，与来源正交：两条标记都要保留。
        val item = CaptureBridgeClient.SplitItem(
            name = "差额调整",
            amountCents = 2200L,
            categoryName = "其他",
            inferred = true,
            source = CaptureBridgeClient.SplitItemSource.MANUAL,
        )
        assertTrue(item.inferred)
        assertEquals("手动", SplitConfirmSource.sourceLabel(item.source))
        val aiItem = item.copy(source = CaptureBridgeClient.SplitItemSource.AI)
        assertTrue(aiItem.inferred)
        assertEquals("AI", SplitConfirmSource.sourceLabel(aiItem.source))
    }
}
