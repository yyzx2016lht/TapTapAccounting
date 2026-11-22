package com.taostudio.tapaccounting.ui.common

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SheetDragDismissHelperTest {

    private val density = 3f

    @Test
    fun distanceThreshold_prefersSmallerOf96dpAndQuarterHeight() {
        // 高度 800px（约 266dp）：96dp=288px，25%=200px，取 200px。
        val height = 800
        assertFalse(SheetDragDismissHelper.shouldDismiss(199f, 0f, height, density))
        assertTrue(SheetDragDismissHelper.shouldDismiss(200f, 0f, height, density))
    }

    @Test
    fun distanceThreshold_capsAt96dpForTallSheets() {
        // 高度 1600px：25%=400px > 96dp(288px)，阈值取 288px。
        assertFalse(SheetDragDismissHelper.shouldDismiss(287f, 0f, 1600, density))
        assertTrue(SheetDragDismissHelper.shouldDismiss(288f, 0f, 1600, density))
    }

    @Test
    fun downwardFling_dismissesEvenWithShortDistance() {
        assertFalse(SheetDragDismissHelper.shouldDismiss(40f, 2699f, 1200, density))
        assertTrue(SheetDragDismissHelper.shouldDismiss(40f, 2700f, 1200, density))
    }

    @Test
    fun upwardVelocity_neverDismissesByItself() {
        assertFalse(SheetDragDismissHelper.shouldDismiss(10f, -5000f, 1200, density))
    }
}
