package com.taostudio.tapaccounting.data.sync

import com.google.gson.Gson
import com.taostudio.tapaccounting.data.local.entity.Bill
import com.taostudio.tapaccounting.data.sync.protocol.Operation
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/** V2 按成员 × 按月分片：成员头（索引）。 */
data class SharedCategoryHint(
    val name: String,
    val type: Int,
    val icon: String? = null
)

data class SharedMemberHead(
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
    val ledgerId: String,
    val memberId: String,
    val deviceId: String,
    val updatedAt: Long,
    val months: Map<String, String> = emptyMap(),
    val budgetsHash: String? = null,
    val categoryHints: List<SharedCategoryHint> = emptyList()
) {
    companion object {
        const val CURRENT_SCHEMA_VERSION = 2
    }
}

data class SharedMonthShard(
    val schemaVersion: Int = SharedMemberHead.CURRENT_SCHEMA_VERSION,
    val ledgerId: String,
    val memberId: String,
    val yearMonth: String,
    val updatedAt: Long,
    val bills: List<Bill>
)

data class SharedBudgetRecord(
    val sharedId: String,
    val yearMonth: String,
    val categoryName: String?,
    val categoryKey: Long,
    val amount: Double,
    val alertThreshold: Double,
    val revision: Long,
    val updatedAt: Long,
    val deviceId: String,
    val deleted: Boolean = false
)

data class SharedBudgetShard(
    val schemaVersion: Int = SharedMemberHead.CURRENT_SCHEMA_VERSION,
    val ledgerId: String,
    val memberId: String,
    val updatedAt: Long,
    val budgets: List<SharedBudgetRecord>
)

/** V2 分片编解码：GZIP + 可选 AES-256-GCM（AAD 绑定账本/成员/分片）。纯 JVM 可测。 */
object SharedV2Codec {
    const val MAX_COMPRESSED_BYTES = 16 * 1024 * 1024
    const val MAX_UNCOMPRESSED_BYTES = 32 * 1024 * 1024
    val MONTH_REGEX = Regex("^\\d{4}-(0[1-9]|1[0-2])$")
    private const val MAX_MONTHS_PER_HEAD = 240
    private const val MAX_BILLS_PER_SHARD = 20_000

    private val gson = Gson()

    fun monthKey(timeMillis: Long): String =
        SimpleDateFormat("yyyy-MM", Locale.US).format(Date(timeMillis))

    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val chars = CharArray(digest.size * 2)
        digest.forEachIndexed { index, byte ->
            val value = byte.toInt() and 0xff
            chars[index * 2] = "0123456789abcdef"[value ushr 4]
            chars[index * 2 + 1] = "0123456789abcdef"[value and 0x0f]
        }
        return String(chars)
    }

    fun canonicalJson(value: Any): ByteArray = gson.toJson(value).toByteArray(Charsets.UTF_8)

    /** 仅对月分片内确定性账单内容算哈希，排除易变的 updatedAt，确保未变动历史月份永不重传。 */
    fun monthContentHash(sanitizedSortedBills: List<Bill>): String =
        sha256Hex(canonicalJson(sanitizedSortedBills))

    /** 仅对预算分片内确定性记录列表算哈希，排除易变的 updatedAt。 */
    fun budgetsContentHash(sortedRecords: List<SharedBudgetRecord>): String =
        sha256Hex(canonicalJson(sortedRecords))

    fun headAad(ledgerId: String, memberId: String): String = "$ledgerId|$memberId|head"

    fun monthAad(ledgerId: String, memberId: String, yearMonth: String): String =
        "$ledgerId|$memberId|month|$yearMonth"

    fun budgetsAad(ledgerId: String, memberId: String): String = "$ledgerId|$memberId|budgets"

    fun encodePayload(plainJsonBytes: ByteArray, ledgerKey: ByteArray?, aad: String): ByteArray {
        val gzipped = gzip(plainJsonBytes)
        if (ledgerKey == null) return gzipped
        return SharedLedgerCrypto.encrypt(
            gzipped,
            ledgerKey,
            aad.toByteArray(Charsets.UTF_8)
        )
    }

    fun <T> decodePayload(bytes: ByteArray, clazz: Class<T>, ledgerKey: ByteArray?, aad: String): T? =
        runCatching {
            require(bytes.size <= MAX_COMPRESSED_BYTES)
            val gzipped = if (SharedLedgerCrypto.isEncrypted(bytes)) {
                val key = ledgerKey ?: return null
                SharedLedgerCrypto.decrypt(bytes, key, aad.toByteArray(Charsets.UTF_8))
            } else {
                bytes
            }
            val plain = gunzipCapped(gzipped)
            gson.fromJson(String(plain, Charsets.UTF_8), clazz)
        }.getOrNull()

    fun isValidHead(head: SharedMemberHead, expectedLedgerId: String, expectedMemberId: String): Boolean {
        if (head.schemaVersion != SharedMemberHead.CURRENT_SCHEMA_VERSION) return false
        if (head.ledgerId != expectedLedgerId || head.memberId != expectedMemberId) return false
        if (!Operation.UUID_PATTERN.matches(head.ledgerId)) return false
        if (!Operation.UUID_PATTERN.matches(head.memberId)) return false
        if (head.deviceId.isBlank()) return false
        if (head.updatedAt < 0) return false
        if (head.months.size > MAX_MONTHS_PER_HEAD) return false
        if (!head.months.keys.all { MONTH_REGEX.matches(it) }) return false
        return true
    }

    fun isValidMonthShard(
        shard: SharedMonthShard,
        expectedLedgerId: String,
        expectedMemberId: String,
        expectedMonth: String
    ): Boolean {
        if (shard.schemaVersion != SharedMemberHead.CURRENT_SCHEMA_VERSION) return false
        if (shard.ledgerId != expectedLedgerId || shard.memberId != expectedMemberId) return false
        if (!Operation.UUID_PATTERN.matches(shard.ledgerId)) return false
        if (!Operation.UUID_PATTERN.matches(shard.memberId)) return false
        if (shard.yearMonth != expectedMonth || !MONTH_REGEX.matches(shard.yearMonth)) return false
        if (shard.updatedAt < 0) return false
        if (shard.bills.size > MAX_BILLS_PER_SHARD) return false
        return shard.bills.all { bill ->
            val sharedId = bill.sharedId
            sharedId != null && Operation.UUID_PATTERN.matches(sharedId) &&
                bill.memberId == expectedMemberId && bill.isShared &&
                bill.amount.isFinite() && bill.amount >= 0 && bill.time >= 0
        }
    }

    fun isValidBudgetShard(
        shard: SharedBudgetShard,
        expectedLedgerId: String,
        expectedMemberId: String
    ): Boolean {
        if (shard.schemaVersion != SharedMemberHead.CURRENT_SCHEMA_VERSION) return false
        if (shard.ledgerId != expectedLedgerId || shard.memberId != expectedMemberId) return false
        if (!Operation.UUID_PATTERN.matches(shard.ledgerId)) return false
        if (!Operation.UUID_PATTERN.matches(shard.memberId)) return false
        if (shard.updatedAt < 0) return false
        return shard.budgets.all { record ->
            MONTH_REGEX.matches(record.yearMonth) &&
                record.amount.isFinite() && record.amount >= 0 &&
                record.alertThreshold in 0.0..1.0
        }
    }

    private fun gzip(data: ByteArray): ByteArray {
        require(data.size <= MAX_UNCOMPRESSED_BYTES) { "共享分片过大" }
        return ByteArrayOutputStream().use { output ->
            GZIPOutputStream(output).use { it.write(data) }
            output.toByteArray().also {
                require(it.size <= MAX_COMPRESSED_BYTES) { "共享分片过大" }
            }
        }
    }

    private fun gunzipCapped(data: ByteArray): ByteArray {
        val output = ByteArrayOutputStream()
        GZIPInputStream(ByteArrayInputStream(data)).use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                require(output.size() + read <= MAX_UNCOMPRESSED_BYTES)
                output.write(buffer, 0, read)
            }
        }
        return output.toByteArray()
    }
}
