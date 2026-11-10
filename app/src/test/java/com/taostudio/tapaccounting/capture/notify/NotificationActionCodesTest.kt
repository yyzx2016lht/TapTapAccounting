package com.taostudio.tapaccounting.capture.notify

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * 通知栏三条按钮的 PendingIntent requestCode 必须互不覆盖：
 * childId = 补备注、childId + 1 = 不计、childId + 2 = 记这笔。
 */
class NotificationActionCodesTest {

    private val ids = listOf(
        "3f2a6c9e-1111-4a2b-9c3d-000000000001",
        "3f2a6c9e-1111-4a2b-9c3d-000000000002",
        "another-capture-id",
    )

    @Test
    fun recordActionUsesChildIdPlusTwo() {
        ids.forEach { id ->
            assertEquals(
                CaptureNotifier.childNotificationId(id) + 2,
                CaptureNotifier.recordActionRequestCode(id),
            )
        }
    }

    @Test
    fun recordActionDoesNotCollideWithNoteOrIgnore() {
        ids.forEach { id ->
            val childId = CaptureNotifier.childNotificationId(id)
            assertNotEquals(childId, CaptureNotifier.recordActionRequestCode(id))
            assertNotEquals(childId + 1, CaptureNotifier.recordActionRequestCode(id))
        }
    }
}
