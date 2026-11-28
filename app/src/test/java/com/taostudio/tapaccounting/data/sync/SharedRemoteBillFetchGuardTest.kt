package com.taostudio.tapaccounting.data.sync

import com.taostudio.tapaccounting.data.sync.protocol.Manifest
import com.taostudio.tapaccounting.data.sync.protocol.ManifestMember
import okhttp3.Credentials
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

/** 合并前远端账单读取：缺少密钥/解密失败时必须中止，而不是静默返回 0 条去重结果。 */
class SharedRemoteBillFetchGuardTest {

    @Test
    fun `远端存在加密 head 但缺少账本密钥时明确拒绝合并`() {
        val ledgerId = UUID.randomUUID().toString()
        val memberId = UUID.randomUUID().toString()
        val remotePath = "/shared-ledger/$ledgerId"
        val server = InMemoryWebDavServer()
        server.files["$remotePath/members/$memberId/head.json.enc"] = ByteArray(32) { 1 }
        val client = SharedWebDavClient(OkHttpClient.Builder().addInterceptor(server).build())

        val error = assertThrows(IllegalStateException::class.java) {
            SharedRemoteBillFetch.read(
                webDav = client,
                config = config(),
                remotePath = remotePath,
                ledgerUuid = ledgerId,
                manifest = manifest(ledgerId, memberId),
                ledgerKey = null
            )
        }
        assertTrue(error.message.orEmpty().contains("加密密钥"))
    }

    @Test
    fun `远端加密 head 无法解密时明确拒绝合并`() {
        val ledgerId = UUID.randomUUID().toString()
        val memberId = UUID.randomUUID().toString()
        val remotePath = "/shared-ledger/$ledgerId"
        val server = InMemoryWebDavServer()
        // 伪造一段无法通过 GCM 校验的密文。
        server.files["$remotePath/members/$memberId/head.json.enc"] = ByteArray(48) { 7 }
        val client = SharedWebDavClient(OkHttpClient.Builder().addInterceptor(server).build())

        val error = assertThrows(IllegalStateException::class.java) {
            SharedRemoteBillFetch.read(
                webDav = client,
                config = config(),
                remotePath = remotePath,
                ledgerUuid = ledgerId,
                manifest = manifest(ledgerId, memberId),
                ledgerKey = SharedLedgerCrypto.generateKey()
            )
        }
        assertTrue(error.message.orEmpty().contains("校验失败"))
    }

    private fun manifest(ledgerId: String, memberId: String) = Manifest(
        sharedBookId = ledgerId,
        name = "家庭账本",
        createdAt = 1_700_000_000_000L,
        members = listOf(ManifestMember(memberId, "小陶", 1, joinedAt = 1_700_000_000_000L))
    )

    private fun config() = SharedWebDavClient.Config(BASE_URL, USER, PASSWORD)

    private class InMemoryWebDavServer : Interceptor {
        val files = linkedMapOf<String, ByteArray>()
        private val expectedAuthorization = Credentials.basic(USER, PASSWORD, Charsets.UTF_8)

        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            if (request.header("Authorization") != expectedAuthorization) {
                return response(request, 401)
            }
            val path = request.url.encodedPath.removePrefix("/dav")
            return when (request.method) {
                "HEAD" -> if (files.containsKey(path)) response(request, 200) else response(request, 404)
                "GET" -> files[path]?.let { response(request, 200, it) } ?: response(request, 404)
                else -> response(request, 405)
            }
        }

        private fun response(request: Request, code: Int, payload: ByteArray = ByteArray(0)): Response {
            return Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("in-memory")
                .body(payload.toResponseBody(MEDIA_TYPE))
                .build()
        }
    }

    private companion object {
        const val BASE_URL = "https://dav.example.com/dav/"
        const val USER = "user"
        const val PASSWORD = "pass"
        val MEDIA_TYPE = "application/octet-stream".toMediaType()
    }
}
