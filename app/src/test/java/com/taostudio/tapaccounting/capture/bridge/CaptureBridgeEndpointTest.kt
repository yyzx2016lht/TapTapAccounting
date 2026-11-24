package com.taostudio.tapaccounting.capture.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 共存包（`.ui_b`）必须访问自己的 `${applicationId}.capturebridge`，
 * 不能再用硬编码的主包 authority。
 */
class CaptureBridgeEndpointTest {

    @Test
    fun mainPackage_usesOwnCapturebridgeAuthority() {
        assertEquals(
            "com.taostudio.tapaccounting.capturebridge",
            CaptureBridgeEndpoint.authorityFor("com.taostudio.tapaccounting"),
        )
        assertEquals(
            "content://com.taostudio.tapaccounting.capturebridge",
            CaptureBridgeEndpoint.uriStringFor("com.taostudio.tapaccounting"),
        )
    }

    @Test
    fun coexistencePackage_resolvesToUiBSuffixedAuthority() {
        val pkg = "com.taostudio.tapaccounting.ui_b"
        assertEquals("$pkg.capturebridge", CaptureBridgeEndpoint.authorityFor(pkg))
        assertEquals("content://$pkg.capturebridge", CaptureBridgeEndpoint.uriStringFor(pkg))
        assertTrue(CaptureBridgeEndpoint.uriStringFor(pkg).startsWith("content://"))
    }

    @Test
    fun packageName_trimsWhitespace() {
        assertEquals(
            "content://com.example.app.capturebridge",
            CaptureBridgeEndpoint.uriStringFor("  com.example.app \n"),
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun blankPackageName_rejected() {
        CaptureBridgeEndpoint.authorityFor("   ")
    }
}
