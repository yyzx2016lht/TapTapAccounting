package com.taostudio.tapaccounting.data.backup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WebDavCooldownStoreTest {
    @Test
    fun `cooldownKey normalizes case and spaces`() {
        val a = WebDavCooldownStore.cooldownKey("https://dav.example.test/dav/", "User")
        val b = WebDavCooldownStore.cooldownKey("  HTTPS://DAV.EXAMPLE.TEST/dav/ ", "  user  ")
        assertEquals(a, b)
        assertTrue(a.startsWith("webdav_cooldown_until_"))
    }

    @Test
    fun `cooldownKey differs for different accounts`() {
        val a = WebDavCooldownStore.cooldownKey("https://dav.example.test/dav/", "alice")
        val b = WebDavCooldownStore.cooldownKey("https://dav.example.test/dav/", "bob")
        assertTrue(a != b)
    }

    @Test
    fun `cooldownDurationMillis handles 429 and 503`() {
        assertEquals(20 * 60_000L, WebDavCooldownStore.cooldownDurationMillis(429, null))
        assertEquals(15 * 60_000L, WebDavCooldownStore.cooldownDurationMillis(503, null))
    }

    @Test
    fun `cooldownDurationMillis respects retryAfter and clamps`() {
        assertEquals(120_000L, WebDavCooldownStore.cooldownDurationMillis(429, 120_000L))
        assertEquals(5_000L, WebDavCooldownStore.cooldownDurationMillis(429, 1_000L))
        assertEquals(5_000L, WebDavCooldownStore.cooldownDurationMillis(503, 0L))
        assertEquals(30 * 60_000L, WebDavCooldownStore.cooldownDurationMillis(429, 60 * 60_000L))
        assertEquals(30 * 60_000L, WebDavCooldownStore.cooldownDurationMillis(503, 90 * 60_000L))
    }

    @Test
    fun `cooldownDurationMillis returns null for other codes`() {
        assertNull(WebDavCooldownStore.cooldownDurationMillis(200, null))
        assertNull(WebDavCooldownStore.cooldownDurationMillis(404, null))
        assertNull(WebDavCooldownStore.cooldownDurationMillis(500, null))
    }

    @Test
    fun `formatCooldownMessage uses seconds below one minute`() {
        assertEquals("云端正在冷却，请 1 秒后再试", WebDavCooldownStore.formatCooldownMessage(0L))
        assertEquals("云端正在冷却，请 1 秒后再试", WebDavCooldownStore.formatCooldownMessage(1L))
        assertEquals("云端正在冷却，请 30 秒后再试", WebDavCooldownStore.formatCooldownMessage(30_000L))
        assertEquals("云端正在冷却，请 59 秒后再试", WebDavCooldownStore.formatCooldownMessage(59_000L))
    }

    @Test
    fun `formatCooldownMessage uses minutes at or above one minute`() {
        assertEquals("云端正在冷却，请 1 分钟后再试", WebDavCooldownStore.formatCooldownMessage(60_000L))
        assertEquals("云端正在冷却，请 2 分钟后再试", WebDavCooldownStore.formatCooldownMessage(61_000L))
        assertEquals("云端正在冷却，请 20 分钟后再试", WebDavCooldownStore.formatCooldownMessage(20 * 60_000L))
    }
}
