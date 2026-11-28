package com.taostudio.tapaccounting.data.sync

import com.google.gson.Gson
import com.taostudio.tapaccounting.data.local.entity.Bill
import com.taostudio.tapaccounting.data.sync.protocol.Manifest
import com.taostudio.tapaccounting.data.sync.protocol.ManifestMember
import com.taostudio.tapaccounting.data.sync.protocol.ManifestValidator
import okhttp3.Credentials
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.UUID

/**
 * V2 共享账本端到端闭环：真实 [SharedWebDavClient] 走内存 WebDAV 拦截器，
 * 覆盖邀请认领、条件请求、If-Match 冲突、AAD 防篡改、合并去重和限流透传。
 */
class SharedV2EndToEndFlowTest {
    private val gson = Gson()

    @Test
    fun `换云重建后邀请凭 profileId 认领预留席位并拉取双向加密分片`() {
        val server = InMemoryWebDavServer()
        val client = clientFor(server)
        val config = config()
        val ledgerId = UUID.randomUUID().toString()
        val creatorMemberId = UUID.randomUUID().toString()
        val reservedBMemberId = UUID.randomUUID().toString()
        val inviteSeatId = UUID.randomUUID().toString()
        val creatorProfileId = UUID.randomUUID().toString()
        val bProfileId = UUID.randomUUID().toString()
        val deviceId = UUID.randomUUID().toString()
        val remotePath = "/shared-ledger/$ledgerId"
        val createdAt = timeAt(2026, 11, 1)
        val metaPath = "$remotePath/meta.json"

        val billA = sharedBill(
            memberId = creatorMemberId,
            time = timeAt(2026, 11, 5),
            amount = 88.5,
            categoryName = "餐饮",
            remark = "午饭"
        )
        val billB = sharedBill(
            memberId = reservedBMemberId,
            time = timeAt(2026, 11, 1),
            amount = 3500.0,
            categoryName = "房租",
            remark = "11月房租",
            ownerTag = bProfileId,
            ownerName = "老婆"
        )
        // 创建者 A 的本机账单 + B 的历史房租：ownerTag 应聚合出 B 的预留席位。
        val historicalBills = listOf(
            historicalBill(
                time = billA.time,
                amount = billA.amount,
                categoryName = billA.categoryName,
                remark = billA.remark
            ),
            historicalBill(
                time = billB.time,
                amount = billB.amount,
                categoryName = billB.categoryName,
                remark = billB.remark,
                ownerTag = bProfileId,
                ownerName = "老婆"
            )
        )
        val reservedGroups = SharedOwnershipPolicy.extractReservedOwnerGroups(
            bills = historicalBills,
            localKnownIds = setOf(creatorProfileId)
        )
        assertEquals(listOf(bProfileId), reservedGroups.map { it.ownerTag })
        assertEquals(listOf("老婆"), reservedGroups.map { it.ownerName })

        val initialManifest = Manifest(
            sharedBookId = ledgerId,
            name = "家庭账本",
            createdAt = createdAt,
            members = listOf(
                ManifestMember(
                    memberId = creatorMemberId,
                    displayName = "小陶",
                    joinOrder = SharedInvitePolicy.CREATOR_JOIN_ORDER,
                    joinedAt = createdAt,
                    profileId = creatorProfileId
                ),
                ManifestMember(
                    memberId = reservedBMemberId,
                    displayName = reservedGroups.single().ownerName,
                    joinOrder = 2,
                    invitedAt = createdAt,
                    profileId = reservedGroups.single().ownerTag
                ),
                // 真实 createInvite 会先追加一个空白邀请席位，B 应凭 profileId 改认领历史席位。
                ManifestMember(
                    memberId = inviteSeatId,
                    displayName = "",
                    joinOrder = 3,
                    invitedAt = createdAt
                )
            )
        )
        assertTrue(ManifestValidator.validate(initialManifest).isValid)
        client.put(config, metaPath, gson.toJson(initialManifest))

        val ledgerKey = SharedLedgerCrypto.generateKey()
        uploadMemberShards(
            client, config, remotePath, ledgerId, creatorMemberId, deviceId, ledgerKey,
            mapOf("2026-11" to listOf(billA))
        )
        uploadMemberShards(
            client, config, remotePath, ledgerId, reservedBMemberId, deviceId, ledgerKey,
            mapOf("2026-11" to listOf(billB))
        )
        assertTrue(server.directories.contains("$remotePath/members/$creatorMemberId/months"))
        assertTrue(server.files.containsKey("$remotePath/members/$reservedBMemberId/head.json.enc"))

        val invite = SharedInvite(
            ledgerId = ledgerId,
            ledgerName = initialManifest.name,
            webdavUrl = config.baseUrl,
            webdavUser = config.username,
            remotePath = remotePath,
            memberId = inviteSeatId,
            memberName = "",
            joinOrder = 3
        )
        val bundle = InviteCodec.SharedInviteBundle(invite, config.password, ledgerKey)
        val noPinInvite = InviteCodec.encodeBundle(bundle)
        val pinInvite = InviteCodec.encodeBundle(bundle, pin = "135790")

        assertEquals(bundle, InviteCodec.decodeBundle(noPinInvite))
        assertNull(InviteCodec.decodeBundle(pinInvite))
        assertEquals(bundle, InviteCodec.decodeBundle(pinInvite, pin = "135790"))

        // B 解包（带 6 位口令）后拉取 meta.json，凭 knownIds 自动命中预留席位 B。
        val unpacked = requireNotNull(InviteCodec.decodeBundle(pinInvite, pin = "135790"))
        assertEquals(config.password, unpacked.webdavPassword)
        assertTrue(ledgerKey.contentEquals(requireNotNull(unpacked.ledgerKey)))

        val remoteMeta = client.getTextResource(config, metaPath)
        val remoteManifest = gson.fromJson(remoteMeta.content, Manifest::class.java)
        assertEquals(ledgerId, remoteManifest.sharedBookId)

        val resolution = SharedOwnershipPolicy.resolveJoinSeats(
            manifest = remoteManifest,
            inviteMemberId = invite.memberId,
            localKnownIds = setOf(bProfileId)
        )
        assertEquals(reservedBMemberId, resolution.autoMatchedSeat?.memberId)
        assertTrue(resolution.claimableSeats.isEmpty())

        val claimedSeat = requireNotNull(resolution.autoMatchedSeat)
        val joined = SharedInvitePolicy.joinWithName(
            invitedMember = claimedSeat,
            displayName = "老婆的新昵称",
            profileId = bProfileId
        )
        val updatedMembers = remoteManifest.members
            .map { if (it.memberId == claimedSeat.memberId) joined else it }
            .filterNot { it.memberId == inviteSeatId }
        val updatedManifest = remoteManifest.copy(members = updatedMembers)
        assertTrue(ManifestValidator.validate(updatedManifest).isValid)
        client.put(config, metaPath, gson.toJson(updatedManifest), ifMatch = remoteMeta.etag)

        val afterJoin = gson.fromJson(client.get(config, metaPath), Manifest::class.java)
        val claimed = afterJoin.members.single { it.memberId == reservedBMemberId }
        assertEquals("老婆的新昵称", claimed.displayName)
        assertEquals(bProfileId, claimed.profileId)
        assertNotNull(claimed.joinedAt)
        assertNull(afterJoin.members.singleOrNull { it.memberId == inviteSeatId })
        assertEquals(2, afterJoin.members.count { it.leftAt == null })

        // B 用邀请包内的账本密钥分别解密 A 与 B 的分片。
        val aHead = requireNotNull(
            decodeHead(
                client.getBytes(config, "$remotePath/members/$creatorMemberId/head.json.enc"),
                ledgerId, creatorMemberId, unpacked.ledgerKey
            )
        )
        assertTrue(SharedV2Codec.isValidHead(aHead, ledgerId, creatorMemberId))
        assertEquals(
            SharedV2Codec.monthContentHash(listOf(billA)),
            aHead.months["2026-11"]
        )
        val aShard = requireNotNull(
            decodeMonth(
                client.getBytes(config, "$remotePath/members/$creatorMemberId/months/2026-11.enc"),
                ledgerId, creatorMemberId, "2026-11", unpacked.ledgerKey
            )
        )
        assertTrue(SharedV2Codec.isValidMonthShard(aShard, ledgerId, creatorMemberId, "2026-11"))
        assertEquals(1, aShard.bills.size)
        assertEquals(88.5, aShard.bills.single().amount, 0.0)
        assertEquals("午饭", aShard.bills.single().remark)

        val bHead = requireNotNull(
            decodeHead(
                client.getBytes(config, "$remotePath/members/$reservedBMemberId/head.json.enc"),
                ledgerId, reservedBMemberId, unpacked.ledgerKey
            )
        )
        assertTrue(SharedV2Codec.isValidHead(bHead, ledgerId, reservedBMemberId))
        val bShard = requireNotNull(
            decodeMonth(
                client.getBytes(config, "$remotePath/members/$reservedBMemberId/months/2026-11.enc"),
                ledgerId, reservedBMemberId, "2026-11", unpacked.ledgerKey
            )
        )
        assertTrue(SharedV2Codec.isValidMonthShard(bShard, ledgerId, reservedBMemberId, "2026-11"))
        assertEquals(1, bShard.bills.size)
        assertEquals(3500.0, bShard.bills.single().amount, 0.0)
        assertEquals("11月房租", bShard.bills.single().remark)
        assertEquals(bProfileId, bShard.bills.single().ownerTag)
    }

    @Test
    fun `二次同步条件请求命中 304 零 body 并在远端更新后拿到新内容`() {
        val server = InMemoryWebDavServer()
        val client = clientFor(server)
        val config = config()
        val ledgerId = UUID.randomUUID().toString()
        val memberId = UUID.randomUUID().toString()
        val deviceId = UUID.randomUUID().toString()
        val remotePath = "/shared-ledger/$ledgerId"
        val metaPath = "$remotePath/meta.json"
        val manifest = Manifest(
            sharedBookId = ledgerId,
            name = "条件同步账本",
            createdAt = timeAt(2026, 11, 1),
            members = listOf(
                ManifestMember(
                    memberId = memberId,
                    displayName = "小陶",
                    joinOrder = 1,
                    joinedAt = timeAt(2026, 11, 1),
                    profileId = UUID.randomUUID().toString()
                )
            )
        )
        client.put(config, metaPath, gson.toJson(manifest))

        val firstMeta = client.getTextIfModified(config, metaPath, null)
        assertFalse(firstMeta.notModified)
        assertNotNull(firstMeta.content)
        assertNotNull(firstMeta.etag)

        val metaBytesServed = server.bodyBytesServed
        val secondMeta = client.getTextIfModified(config, metaPath, firstMeta.etag)
        assertTrue(secondMeta.notModified)
        assertNull(secondMeta.content)
        assertEquals(firstMeta.etag, secondMeta.etag)
        assertEquals(metaBytesServed, server.bodyBytesServed)

        val ledgerKey = SharedLedgerCrypto.generateKey()
        val headPath = "$remotePath/members/$memberId/head.json.enc"
        val oldHead = SharedMemberHead(
            ledgerId = ledgerId,
            memberId = memberId,
            deviceId = deviceId,
            updatedAt = 1_000L,
            months = mapOf("2026-11" to "hash-v1")
        )
        client.putBytes(
            config,
            headPath,
            SharedV2Codec.encodePayload(
                SharedV2Codec.canonicalJson(oldHead),
                ledgerKey,
                SharedV2Codec.headAad(ledgerId, memberId)
            )
        )

        val firstHead = client.getBytesIfModified(config, headPath, null)
        assertFalse(firstHead.notModified)
        assertNotNull(firstHead.bytes)
        val oldEtag = requireNotNull(firstHead.etag)

        val headBytesServed = server.bodyBytesServed
        val secondHead = client.getBytesIfModified(config, headPath, oldEtag)
        assertTrue(secondHead.notModified)
        assertNull(secondHead.bytes)
        assertEquals(oldEtag, secondHead.etag)
        assertEquals(headBytesServed, server.bodyBytesServed)

        val newHead = oldHead.copy(
            updatedAt = 2_000L,
            months = mapOf("2026-11" to "hash-v2")
        )
        client.putBytes(
            config,
            headPath,
            SharedV2Codec.encodePayload(
                SharedV2Codec.canonicalJson(newHead),
                ledgerKey,
                SharedV2Codec.headAad(ledgerId, memberId)
            )
        )

        val refreshed = client.getBytesIfModified(config, headPath, oldEtag)
        assertFalse(refreshed.notModified)
        assertNotNull(refreshed.bytes)
        assertNotNull(refreshed.etag)
        assertNotEquals(oldEtag, refreshed.etag)
        val decoded = decodeHead(
            requireNotNull(refreshed.bytes), ledgerId, memberId, ledgerKey
        )
        assertEquals("hash-v2", decoded?.months?.get("2026-11"))
    }

    @Test
    fun `meta json 并发修改时 If-Match 返回 412 且不覆盖服务器数据`() {
        val server = InMemoryWebDavServer()
        val client = clientFor(server)
        val config = config()
        val ledgerId = UUID.randomUUID().toString()
        val memberId = UUID.randomUUID().toString()
        val metaPath = "/shared-ledger/$ledgerId/meta.json"
        val createdAt = timeAt(2026, 11, 1)
        val initial = Manifest(
            sharedBookId = ledgerId,
            name = "家庭账本",
            createdAt = createdAt,
            members = listOf(
                ManifestMember(
                    memberId = memberId,
                    displayName = "小陶",
                    joinOrder = 1,
                    joinedAt = createdAt,
                    profileId = UUID.randomUUID().toString()
                )
            )
        )
        client.put(config, metaPath, gson.toJson(initial))
        val staleEtag = requireNotNull(client.getTextResource(config, metaPath).etag)

        val concurrent = initial.copy(name = "家庭账本 V2")
        client.put(config, metaPath, gson.toJson(concurrent))
        val concurrentEtag = requireNotNull(client.getTextResource(config, metaPath).etag)
        assertNotEquals(staleEtag, concurrentEtag)

        val failure = assertThrows(WebDavHttpException::class.java) {
            client.put(
                config,
                metaPath,
                gson.toJson(initial.copy(name = "过期内容不应覆盖")),
                ifMatch = staleEtag
            )
        }

        assertEquals(412, failure.statusCode)
        val remote = gson.fromJson(client.get(config, metaPath), Manifest::class.java)
        assertEquals("家庭账本 V2", remote.name)
        assertEquals(concurrentEtag, client.getTextResource(config, metaPath).etag)
    }

    @Test
    fun `AAD 阻止跨成员跨月复制且错误账本密钥无法解密`() {
        val server = InMemoryWebDavServer()
        val client = clientFor(server)
        val config = config()
        val ledgerId = UUID.randomUUID().toString()
        val memberA = UUID.randomUUID().toString()
        val memberB = UUID.randomUUID().toString()
        val deviceId = UUID.randomUUID().toString()
        val remotePath = "/shared-ledger/$ledgerId"
        val ledgerKey = SharedLedgerCrypto.generateKey()

        val billA = sharedBill(
            memberId = memberA,
            time = timeAt(2026, 11, 5),
            amount = 88.5,
            categoryName = "餐饮",
            remark = "午饭"
        )
        uploadMemberShards(
            client, config, remotePath, ledgerId, memberA, deviceId, ledgerKey,
            mapOf("2026-11" to listOf(billA))
        )

        val pathA = "$remotePath/members/$memberA/months/2026-11.enc"
        val pathOtherMonth = "$remotePath/members/$memberA/months/2026-12.enc"
        val pathB = "$remotePath/members/$memberB/months/2026-11.enc"
        val encryptedA = client.getBytes(config, pathA)
        assertTrue(SharedLedgerCrypto.isEncrypted(encryptedA))

        // 正确密钥 + 正确 AAD 是唯一可解组合。
        assertNotNull(decodeMonth(encryptedA, ledgerId, memberA, "2026-11", ledgerKey))

        // 字节复制到 B 的成员路径：AAD 中的 memberId 不匹配。
        client.putBytes(config, pathB, encryptedA)
        assertNull(
            decodeMonth(client.getBytes(config, pathB), ledgerId, memberB, "2026-11", ledgerKey)
        )

        // 字节复制到 A 的另一个月份路径：AAD 中的 yearMonth 不匹配。
        client.putBytes(config, pathOtherMonth, encryptedA)
        assertNull(
            decodeMonth(
                client.getBytes(config, pathOtherMonth),
                ledgerId, memberA, "2026-12", ledgerKey
            )
        )

        // 错误账本密钥无法通过 GCM 校验。
        val wrongKey = SharedLedgerCrypto.generateKey()
        assertNull(decodeMonth(encryptedA, ledgerId, memberA, "2026-11", wrongKey))
    }

    @Test
    fun `合并已有账本时远端解密分片参与多重集合去重`() {
        val server = InMemoryWebDavServer()
        val client = clientFor(server)
        val config = config()
        val ledgerId = UUID.randomUUID().toString()
        val memberA = UUID.randomUUID().toString()
        val memberB = UUID.randomUUID().toString()
        val deviceId = UUID.randomUUID().toString()
        val remotePath = "/shared-ledger/$ledgerId"
        val ledgerKey = SharedLedgerCrypto.generateKey()
        val time1 = timeAt(2026, 11, 5)
        val time2 = timeAt(2026, 11, 6)
        val time3 = timeAt(2026, 11, 1)
        val time4 = timeAt(2026, 11, 20)

        val remoteA1 = sharedBill(memberA, time1, 88.5, "餐饮", "午饭")
        val remoteA2 = sharedBill(memberA, time1, 88.5, "餐饮", "午饭")
        val remoteA3 = sharedBill(memberA, time2, 200.0, "交通", "打车")
        val remoteB1 = sharedBill(
            memberB, time3, 3500.0, "房租", "11月房租",
            ownerTag = UUID.randomUUID().toString(), ownerName = "老婆"
        )
        uploadMemberShards(
            client, config, remotePath, ledgerId, memberA, deviceId, ledgerKey,
            mapOf("2026-11" to listOf(remoteA1, remoteA2, remoteA3))
        )
        uploadMemberShards(
            client, config, remotePath, ledgerId, memberB, deviceId, ledgerKey,
            mapOf("2026-11" to listOf(remoteB1))
        )

        val manifest = Manifest(
            sharedBookId = ledgerId,
            name = "家庭账本",
            createdAt = time3,
            members = listOf(
                ManifestMember(memberA, "小陶", 1, joinedAt = time3),
                ManifestMember(memberB, "老婆", 2, invitedAt = time3)
            )
        )
        val remoteBills = fetchAllRemoteBills(
            client, config, remotePath, ledgerId, manifest, ledgerKey
        )
        assertEquals(4, remoteBills.size)
        assertTrue(remoteBills.any { it.remark == "11月房租" })

        val localBills = listOf(
            historicalBill(time1, 88.5, "餐饮", "午饭").copy(id = 1L),
            historicalBill(time1, 88.5, "餐饮", "午饭").copy(id = 2L),
            historicalBill(time2, 200.0, "交通", "打车").copy(id = 3L),
            // 与上一笔同金额但备注不同：只应扣掉真正匹配的那一笔。
            historicalBill(time2, 200.0, "交通", "机场大巴").copy(id = 4L),
            // sharedId 命中远端时优先按共享编号去重。
            historicalBill(time3, 3500.0, "房租", "11月房租")
                .copy(id = 5L, sharedId = remoteB1.sharedId),
            historicalBill(time4, 66.0, "水果", "自己买的").copy(id = 6L)
        )

        val preview = SharedBillDedup.preview(localBills, remoteBills)
        assertEquals(6, preview.localTotalCount)
        assertEquals(4, preview.duplicateCount)
        assertEquals(2, preview.uniqueToUploadCount)
        assertEquals(setOf(4L, 6L), preview.uniqueLocalBillIds)
        assertEquals(
            setOf(4L, 6L),
            SharedBillDedup.filterUniqueLocalBills(localBills, remoteBills).map { it.id }.toSet()
        )
    }

    @Test
    fun `429 限流透传 Retry-After 毫秒`() {
        val server = InMemoryWebDavServer()
        val client = clientFor(server)
        val config = config()
        server.rateLimitRetryAfterSeconds = 45

        val failure = assertThrows(WebDavHttpException::class.java) {
            client.get(config, "/shared-ledger/${UUID.randomUUID()}/meta.json")
        }

        assertEquals(429, failure.statusCode)
        assertEquals(45_000L, failure.retryAfterMillis)
        assertTrue(failure.message!!.contains("同步请求过于频繁"))
        // 一次性限流已消费，后续请求不再返回 429。
        assertNull(server.rateLimitRetryAfterSeconds)
    }

    // ---------- 测试内内存 WebDAV 模拟器 ----------

    private class InMemoryWebDavServer(
        private val username: String = USER,
        private val password: String = PASSWORD
    ) : Interceptor {
        data class StoredFile(val bytes: ByteArray, val etag: String)

        private val expectedAuthorization = Credentials.basic(username, password, Charsets.UTF_8)

        val files = linkedMapOf<String, StoredFile>()
        val directories = linkedSetOf<String>()
        var rateLimitRetryAfterSeconds: Int? = null
        var bodyBytesServed: Long = 0L
            private set

        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            if (request.header("Authorization") != expectedAuthorization) {
                return response(request, 401)
            }
            rateLimitRetryAfterSeconds?.let { seconds ->
                rateLimitRetryAfterSeconds = null
                return response(
                    request,
                    code = 429,
                    payload = "rate limited".toByteArray(Charsets.UTF_8),
                    headers = mapOf("Retry-After" to seconds.toString())
                )
            }
            val path = request.url.encodedPath
            return when (request.method) {
                "MKCOL" -> {
                    if (directories.add(path.trimEnd('/'))) response(request, 201)
                    else response(request, 405)
                }

                "PUT" -> {
                    val sink = Buffer()
                    request.body?.writeTo(sink)
                    val bytes = sink.readByteArray()
                    val current = files[path]
                    val ifMatch = request.header("If-Match")
                    if (!ifMatch.isNullOrBlank() && current?.etag != ifMatch) {
                        return response(request, 412)
                    }
                    val etag = "\"sha256-${SharedV2Codec.sha256Hex(bytes)}\""
                    files[path] = StoredFile(bytes, etag)
                    response(
                        request,
                        code = if (current == null) 201 else 200,
                        headers = mapOf("ETag" to etag)
                    )
                }

                "GET" -> {
                    val file = files[path] ?: return response(request, 404)
                    val ifNoneMatch = request.header("If-None-Match")
                    if (!ifNoneMatch.isNullOrBlank() && ifNoneMatch == file.etag) {
                        // 304 不带 body，用于验证条件请求零流量。
                        response(request, 304, headers = mapOf("ETag" to file.etag))
                    } else {
                        response(
                            request,
                            code = 200,
                            payload = file.bytes,
                            headers = mapOf("ETag" to file.etag)
                        )
                    }
                }

                "HEAD" -> {
                    val file = files[path]
                    if (file == null) response(request, 404)
                    else response(request, 200, headers = mapOf("ETag" to file.etag))
                }

                "DELETE" -> {
                    if (files.remove(path) != null) response(request, 204)
                    else response(request, 404)
                }

                else -> response(request, 405)
            }
        }

        private fun response(
            request: Request,
            code: Int,
            payload: ByteArray? = null,
            headers: Map<String, String> = emptyMap()
        ): Response {
            val bytes = payload ?: ByteArray(0)
            bodyBytesServed += bytes.size
            return Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("in-memory")
                .apply { headers.forEach { (name, value) -> header(name, value) } }
                .body(bytes.toResponseBody(MEDIA_TYPE))
                .build()
        }
    }

    // ---------- 测试夹具 ----------

    private fun clientFor(server: Interceptor): SharedWebDavClient =
        SharedWebDavClient(OkHttpClient.Builder().addInterceptor(server).build())

    private fun config() = SharedWebDavClient.Config(BASE_URL, USER, PASSWORD)

    private fun timeAt(year: Int, month: Int, day: Int): Long =
        Calendar.getInstance().apply {
            clear()
            set(year, month - 1, day, 12, 0, 0)
        }.timeInMillis

    private fun sharedBill(
        memberId: String,
        time: Long,
        amount: Double,
        categoryName: String,
        remark: String,
        ownerTag: String? = null,
        ownerName: String? = null,
        sharedId: String = UUID.randomUUID().toString()
    ) = Bill(
        type = Bill.TYPE_EXPENSE,
        subType = Bill.SUBTYPE_NORMAL,
        amount = amount,
        time = time,
        categoryName = categoryName,
        remark = remark,
        sharedId = sharedId,
        memberId = memberId,
        isShared = true,
        ownerTag = ownerTag,
        ownerName = ownerName
    )

    private fun historicalBill(
        time: Long,
        amount: Double,
        categoryName: String,
        remark: String,
        ownerTag: String? = null,
        ownerName: String? = null
    ) = Bill(
        type = Bill.TYPE_EXPENSE,
        subType = Bill.SUBTYPE_NORMAL,
        amount = amount,
        time = time,
        categoryName = categoryName,
        remark = remark,
        ownerTag = ownerTag,
        ownerName = ownerName
    )

    private fun uploadMemberShards(
        client: SharedWebDavClient,
        config: SharedWebDavClient.Config,
        remotePath: String,
        ledgerId: String,
        memberId: String,
        deviceId: String,
        ledgerKey: ByteArray,
        billsByMonth: Map<String, List<Bill>>
    ): Map<String, String> {
        val monthsDir = "$remotePath/members/$memberId/months"
        client.ensureDirectory(config, monthsDir)
        val hashes = mutableMapOf<String, String>()
        billsByMonth.toSortedMap().forEach { (yearMonth, bills) ->
            val sorted = bills.sortedWith(compareBy<Bill> { it.time }.thenBy { it.sharedId })
            hashes[yearMonth] = SharedV2Codec.monthContentHash(sorted)
            val shard = SharedMonthShard(
                ledgerId = ledgerId,
                memberId = memberId,
                yearMonth = yearMonth,
                updatedAt = UPDATED_AT,
                bills = sorted
            )
            client.putBytes(
                config,
                "$monthsDir/$yearMonth.enc",
                SharedV2Codec.encodePayload(
                    SharedV2Codec.canonicalJson(shard),
                    ledgerKey,
                    SharedV2Codec.monthAad(ledgerId, memberId, yearMonth)
                )
            )
        }
        val head = SharedMemberHead(
            ledgerId = ledgerId,
            memberId = memberId,
            deviceId = deviceId,
            updatedAt = UPDATED_AT,
            months = hashes.toSortedMap()
        )
        client.putBytes(
            config,
            "$remotePath/members/$memberId/head.json.enc",
            SharedV2Codec.encodePayload(
                SharedV2Codec.canonicalJson(head),
                ledgerKey,
                SharedV2Codec.headAad(ledgerId, memberId)
            )
        )
        return hashes
    }

    private fun fetchAllRemoteBills(
        client: SharedWebDavClient,
        config: SharedWebDavClient.Config,
        remotePath: String,
        ledgerId: String,
        manifest: Manifest,
        ledgerKey: ByteArray
    ): List<Bill> {
        val result = mutableListOf<Bill>()
        manifest.members.filter { it.leftAt == null }.forEach { member ->
            val headPath = "$remotePath/members/${member.memberId}/head.json.enc"
            if (!client.exists(config, headPath)) return@forEach
            val head = decodeHead(
                client.getBytes(config, headPath),
                ledgerId, member.memberId, ledgerKey
            )?.takeIf { SharedV2Codec.isValidHead(it, ledgerId, member.memberId) }
                ?: return@forEach
            head.months.keys.forEach { yearMonth ->
                val shard = decodeMonth(
                    client.getBytes(
                        config,
                        "$remotePath/members/${member.memberId}/months/$yearMonth.enc"
                    ),
                    ledgerId, member.memberId, yearMonth, ledgerKey
                )?.takeIf {
                    SharedV2Codec.isValidMonthShard(it, ledgerId, member.memberId, yearMonth)
                }
                if (shard != null) result += shard.bills
            }
        }
        return result
    }

    private fun decodeHead(
        bytes: ByteArray,
        ledgerId: String,
        memberId: String,
        ledgerKey: ByteArray
    ): SharedMemberHead? = SharedV2Codec.decodePayload(
        bytes,
        SharedMemberHead::class.java,
        ledgerKey,
        SharedV2Codec.headAad(ledgerId, memberId)
    )

    private fun decodeMonth(
        bytes: ByteArray,
        ledgerId: String,
        memberId: String,
        yearMonth: String,
        ledgerKey: ByteArray
    ): SharedMonthShard? = SharedV2Codec.decodePayload(
        bytes,
        SharedMonthShard::class.java,
        ledgerKey,
        SharedV2Codec.monthAad(ledgerId, memberId, yearMonth)
    )

    private companion object {
        const val BASE_URL = "https://dav.example.test/"
        const val USER = "user"
        const val PASSWORD = "password"
        const val UPDATED_AT = 1_000L
        val MEDIA_TYPE = "application/octet-stream".toMediaType()
    }
}
