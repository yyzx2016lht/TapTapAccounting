package com.taostudio.tapaccounting.data.backup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CloudWebDavPresetsTest {

    @Test
    fun `preset list is complete`() {
        assertEquals(listOf("cstcloud", "jianguoyun", "infinicloud", "custom"), CloudWebDavPresets.all.map { it.id })
        assertEquals(4, CloudWebDavPresets.all.map { it.id }.toSet().size)
        CloudWebDavPresets.all.forEach {
            assertTrue(it.displayName.isNotBlank())
            assertTrue(it.urlHint.isNotBlank())
            assertTrue(it.guide.isNotBlank())
        }
    }

    @Test
    fun `non empty default urls use https and trailing slash`() {
        val withDefault = CloudWebDavPresets.all.filter { it.defaultUrl.isNotBlank() }
        assertTrue(withDefault.isNotEmpty())
        withDefault.forEach {
            assertTrue("preset ${it.id} defaultUrl must start with https://", it.defaultUrl.startsWith("https://"))
            assertTrue("preset ${it.id} defaultUrl must end with /", it.defaultUrl.endsWith("/"))
        }
    }

    @Test
    fun `normalizeUrl adds https scheme and trailing slash`() {
        assertEquals(
            "https://dav.cstcloud.cn/dav/",
            CloudWebDavPresets.normalizeUrl("  dav.cstcloud.cn/dav  ")
        )
        assertEquals(
            "https://dav.jianguoyun.com/dav/",
            CloudWebDavPresets.normalizeUrl("https://dav.jianguoyun.com/dav/")
        )
    }

    @Test
    fun `normalizeUrl rejects cleartext when https is required`() {
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            CloudWebDavPresets.normalizeUrl("http://dav.example.test/dav/")
        }
        assertEquals(
            "http://dav.example.test/dav/",
            CloudWebDavPresets.normalizeUrl("http://dav.example.test/dav/", requireHttps = false)
        )
    }

    @Test
    fun `normalizeUrl can reject credentials in the url`() {
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            CloudWebDavPresets.normalizeUrl(
                "https://user:pass@dav.example.test/dav/",
                requireHttps = true,
                rejectUserInfo = true
            )
        }
        assertEquals(
            "https://user:pass@dav.example.test/dav/",
            CloudWebDavPresets.normalizeUrl("https://user:pass@dav.example.test/dav/")
        )
    }

    @Test
    fun `providerLabel recognizes vendors from urls and bare hosts`() {
        assertEquals("中科院·数据胶囊", CloudWebDavPresets.providerLabel("https://data.cstcloud.cn/dav/"))
        assertEquals("中科院·数据胶囊", CloudWebDavPresets.providerLabel("dav.cstcloud.cn"))
        assertEquals("坚果云 WebDAV", CloudWebDavPresets.providerLabel("https://dav.jianguoyun.com/dav/"))
        assertEquals("InfiniCLOUD", CloudWebDavPresets.providerLabel("https://node.teracloud.jp/dav/"))
        assertEquals("InfiniCLOUD", CloudWebDavPresets.providerLabel("infini-cloud.net"))
        assertEquals("dav.example.test", CloudWebDavPresets.providerLabel("https://dav.example.test/dav/"))
        assertEquals("自定义 WebDAV", CloudWebDavPresets.providerLabel("   "))
    }
}
