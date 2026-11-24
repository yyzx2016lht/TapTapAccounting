package com.taostudio.tapaccounting.capture.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class PendingBatchToastFormatTest {

    @Test
    fun formatEmptyAssetImportedToast_formatsCountNotCollection() {
        val message = formatEmptyAssetImportedToast(importedCount = 3, emptyAssetCount = 1)
        assertEquals("已入账 3 笔，其中 1 笔账户为空（空账户）", message)
        assertFalse(message.contains("["))
        assertFalse(message.contains("PaymentCapture"))
    }
}
