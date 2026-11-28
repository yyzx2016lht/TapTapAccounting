package com.taostudio.tapaccounting

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [formatCrashEntry] 的纯 Kotlin 单测：元数据头必须完整可读，
 * 且只包含版本/设备/线程等诊断信息；空值要优雅兜底，不能抛出异常。
 */
class LoggerCrashFormatTest {

    private fun buildEntry(
        threadName: String = "main",
        stackTrace: String = "java.lang.RuntimeException: boom\n\tat com.example.Foo.bar(Foo.kt:12)",
        appVersionName: String = "2.0.0",
        appVersionCode: Int = 20000,
        dbVersion: Int = 46,
        androidRelease: String = "14",
        sdkInt: Int = 34,
        deviceModel: String = "Xiaomi 23049RAD8C",
    ): String = formatCrashEntry(
        threadName = threadName,
        stackTrace = stackTrace,
        appVersionName = appVersionName,
        appVersionCode = appVersionCode,
        dbVersion = dbVersion,
        androidRelease = androidRelease,
        sdkInt = sdkInt,
        deviceModel = deviceModel,
    )

    @Test
    fun `header contains version db android device and thread`() {
        val entry = buildEntry()
        val header = entry.lineSequence().first()

        assertEquals(
            "[CRASH] App=2.0.0(20000) DB=46 Android=14(API 34) Device=Xiaomi 23049RAD8C Thread=main",
            header,
        )
        assertTrue(entry.contains("[CRASH]"))
        assertTrue(entry.contains("2.0.0"))
        assertTrue(entry.contains("20000"))
        assertTrue(entry.contains("DB=46"))
        assertTrue(entry.contains("Android=14(API 34)"))
        assertTrue(entry.contains("Xiaomi 23049RAD8C"))
        assertTrue(entry.contains("Thread=main"))
    }

    @Test
    fun `stack trace follows header`() {
        val entry = buildEntry()
        val lines = entry.lines()

        assertEquals(1, lines.indexOfFirst { it.contains("java.lang.RuntimeException: boom") })
        assertTrue(entry.contains("at com.example.Foo.bar(Foo.kt:12)"))
    }

    @Test
    fun `blank device and empty fields fall back gracefully`() {
        val entry = buildEntry(
            threadName = " ",
            stackTrace = "",
            appVersionName = "",
            androidRelease = "  ",
            deviceModel = "   ",
        )

        assertTrue(entry.startsWith("[CRASH] App=unknown(20000) DB=46 Android=unknown(API 34)"))
        assertTrue(entry.contains("Device=unknown"))
        assertTrue(entry.contains("Thread=unknown"))
        assertFalse(entry.contains("\n"))
    }

    @Test
    fun `blank stack trace does not leave trailing blank line`() {
        val entry = buildEntry(stackTrace = "  \n ")

        assertFalse(entry.endsWith("\n"))
        assertEquals(1, entry.lines().size)
    }
}
