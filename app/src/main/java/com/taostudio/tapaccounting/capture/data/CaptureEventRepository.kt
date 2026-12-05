package com.taostudio.tapaccounting.capture.data

import java.security.MessageDigest

class CaptureEventRepository(private val dao: CaptureEventDao) {

    suspend fun insert(
        source: String,
        rawType: String,
        rawJson: String,
        receivedAt: Long,
        matched: Boolean,
        ruleName: String?,
        autoType: String?,
        localType: Int?,
        localSubType: Int?,
        amountCents: Long?,
        merchant: String?,
        categoryName: String?,
        channel: String?,
    ): Long {
        val hash = md5(rawJson)
        val insertedId = dao.insertIgnore(
            CaptureEvent(
                source = source,
                rawType = rawType,
                rawJson = rawJson,
                receivedAt = receivedAt,
                matched = matched,
                ruleName = ruleName,
                autoType = autoType,
                localType = localType,
                localSubType = localSubType,
                amountCents = amountCents,
                merchant = merchant,
                categoryName = categoryName,
                channel = channel,
                rawHash = hash,
            )
        )
        // 若哈希已存在（例如之前未匹配落库），但本次重新计算/重投递成功匹配，则更新历史记录的状态
        if (insertedId == -1L && matched) {
            dao.updateMatchResultByHash(
                rawHash = hash,
                matched = true,
                ruleName = ruleName,
                autoType = autoType,
                localType = localType,
                localSubType = localSubType,
                amountCents = amountCents,
                merchant = merchant,
                channel = channel,
            )
        }
        return insertedId
    }

    suspend fun insertAndGet(
        source: String,
        rawType: String,
        rawJson: String,
        receivedAt: Long,
        matched: Boolean = false,
        ruleName: String? = null,
        autoType: String? = null,
        localType: Int? = null,
        localSubType: Int? = null,
        amountCents: Long? = null,
        merchant: String? = null,
        categoryName: String? = null,
        channel: String? = null,
    ): CaptureEvent {
        insert(
            source = source,
            rawType = rawType,
            rawJson = rawJson,
            receivedAt = receivedAt,
            matched = matched,
            ruleName = ruleName,
            autoType = autoType,
            localType = localType,
            localSubType = localSubType,
            amountCents = amountCents,
            merchant = merchant,
            categoryName = categoryName,
            channel = channel,
        )
        val hash = md5(rawJson)
        return dao.findByHash(hash) ?: CaptureEvent(
            source = source,
            rawType = rawType,
            rawJson = rawJson,
            receivedAt = receivedAt,
            matched = matched,
            ruleName = ruleName,
            autoType = autoType,
            localType = localType,
            localSubType = localSubType,
            amountCents = amountCents,
            merchant = merchant,
            categoryName = categoryName,
            channel = channel,
            rawHash = hash,
        )
    }

    suspend fun updateMatchResult(
        id: Long,
        matched: Boolean,
        ruleName: String?,
        autoType: String?,
        localType: Int?,
        localSubType: Int?,
        amountCents: Long?,
        merchant: String?,
        channel: String?,
    ) = dao.updateMatchResult(
        id = id,
        matched = matched,
        ruleName = ruleName,
        autoType = autoType,
        localType = localType,
        localSubType = localSubType,
        amountCents = amountCents,
        merchant = merchant,
        channel = channel,
    )

    suspend fun listRecent(limit: Int = 500): List<CaptureEvent> = dao.listRecent(limit)

    suspend fun listUnmatched(limit: Int = 200): List<CaptureEvent> = dao.listUnmatched(limit)

    suspend fun count(): Int = dao.count()

    suspend fun countMatched(): Int = dao.countMatched()

    suspend fun trimToLatest(keep: Int = 2000): Int = dao.trimToLatest(keep)

    suspend fun clearAll(): Int = dao.deleteAll()

    private fun md5(value: String): String =
        MessageDigest.getInstance("MD5")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
}
