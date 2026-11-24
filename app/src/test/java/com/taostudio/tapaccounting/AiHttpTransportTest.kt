package com.taostudio.tapaccounting

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AiHttpTransportTest {

    @Test
    fun `normalize base url appends slash and keeps default`() {
        assertEquals("https://api.siliconflow.cn/", normalizeBaseUrl(""))
        assertEquals("https://example.com/", normalizeBaseUrl("https://example.com"))
        assertEquals("https://example.com/", normalizeBaseUrl("https://example.com/"))
    }

    @Test
    fun `endpoint builders match original string concatenation`() {
        assertEquals("https://example.com/v1/models", AiHttpTransport.buildModelsUrl("https://example.com"))
        assertEquals("https://example.com/v1/chat/completions", AiHttpTransport.buildChatCompletionsUrl("https://example.com/"))
    }

    @Test
    fun `opencode headers only added for opencode hosts`() {
        val headers = opencodeExtraHeaders("https://opencode.ai/zen/v1", "  session-1  ")
        assertEquals(AI_USER_AGENT, headers["User-Agent"])
        assertEquals("session-1", headers["x-opencode-session"])
        assertTrue(opencodeExtraHeaders("https://api.openai.com/", "session-1").isEmpty())
    }

    @Test
    fun `blank opencode session id is not sent`() {
        val headers = opencodeExtraHeaders("https://opencode.ai/", "   ")
        assertEquals(AI_USER_AGENT, headers["User-Agent"])
        assertFalse(headers.containsKey("x-opencode-session"))
    }

    @Test
    fun `model ids are trimmed filtered and sorted`() {
        val body = """{"data":[{"id":" b "},{"id":""},{"noid":1},{"id":"a"}]}"""
        assertEquals(listOf("a", "b"), AiHttpTransport.parseModelIds(body))
    }

    @Test
    fun `model ids missing data yields empty list`() {
        assertTrue(AiHttpTransport.parseModelIds("{}").isEmpty())
    }

    @Test
    fun `accidental null prefix is stripped repeatedly`() {
        assertEquals("hello", AiHttpTransport.stripAccidentalNullPrefix("nullnullhello"))
        assertEquals("X", AiHttpTransport.stripAccidentalNullPrefix("NULLX"))
        assertEquals("", AiHttpTransport.stripAccidentalNullPrefix("null"))
    }

    @Test
    fun `detailed http error falls back to exception message`() {
        assertEquals("boom", detailedHttpError(IllegalStateException("boom")))
    }
}
