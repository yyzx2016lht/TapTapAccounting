package com.taostudio.tapaccounting.data.sync

import com.taostudio.tapaccounting.data.local.entity.Bill
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar

class SharedV2CodecTest {
    private val ledgerId = "123e4567-e89b-42d3-a456-426614174000"
    private val memberA = "123e4567-e89b-42d3-a456-426614174001"
    private val memberB = "123e4567-e89b-42d3-a456-426614174002"
    private val deviceId = "123e4567-e89b-42d3-a456-426614174003"

    private fun bill(sharedId: String, memberId: String, time: Long, amount: Double = 12.5): Bill =
        Bill(
            type = Bill.TYPE_EXPENSE,
            amount = amount,
            time = time,
            categoryName = "餐饮",
            sharedId = sharedId,
            memberId = memberId,
            isShared = true
        )

    @Test
    fun `monthKey formats timestamp as yyyy-MM`() {
        val cal = Calendar.getInstance().apply {
            set(2026, Calendar.MARCH, 15, 12, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }
        assertEquals("2026-03", SharedV2Codec.monthKey(cal.timeInMillis))
    }

    @Test
    fun `sha256Hex matches known vector`() {
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            SharedV2Codec.sha256Hex("abc".toByteArray(Charsets.UTF_8))
        )
    }

    @Test
    fun `unencrypted payload round-trips`() {
        val shard = SharedMonthShard(
            ledgerId = ledgerId,
            memberId = memberA,
            yearMonth = "2026-03",
            updatedAt = 1_000L,
            bills = listOf(
                bill("223e4567-e89b-42d3-a456-426614174000", memberA, 1_000L),
                bill("323e4567-e89b-42d3-a456-426614174000", memberA, 2_000L, 99.0)
            )
        )
        val aad = SharedV2Codec.monthAad(ledgerId, memberA, "2026-03")
        val encoded = SharedV2Codec.encodePayload(SharedV2Codec.canonicalJson(shard), null, aad)
        val decoded = SharedV2Codec.decodePayload(encoded, SharedMonthShard::class.java, null, aad)
        assertNotNull(decoded)
        assertEquals(2, decoded!!.bills.size)
        assertEquals(
            listOf("223e4567-e89b-42d3-a456-426614174000", "323e4567-e89b-42d3-a456-426614174000"),
            decoded.bills.map { it.sharedId }
        )
        assertTrue(SharedV2Codec.isValidMonthShard(decoded, ledgerId, memberA, "2026-03"))
    }

    @Test
    fun `encrypted payload round-trips with ledger key`() {
        val key = SharedLedgerCrypto.generateKey()
        val head = SharedMemberHead(
            ledgerId = ledgerId,
            memberId = memberA,
            deviceId = deviceId,
            updatedAt = 1_000L,
            months = mapOf("2026-03" to "abc123"),
            budgetsHash = null
        )
        val aad = SharedV2Codec.headAad(ledgerId, memberA)
        val encoded = SharedV2Codec.encodePayload(SharedV2Codec.canonicalJson(head), key, aad)
        assertTrue(SharedLedgerCrypto.isEncrypted(encoded))
        val decoded = SharedV2Codec.decodePayload(encoded, SharedMemberHead::class.java, key, aad)
        assertNotNull(decoded)
        assertEquals(mapOf("2026-03" to "abc123"), decoded!!.months)
        assertTrue(SharedV2Codec.isValidHead(decoded, ledgerId, memberA))
    }

    @Test
    fun `wrong key or tampered aad fails to decode`() {
        val key = SharedLedgerCrypto.generateKey()
        val otherKey = SharedLedgerCrypto.generateKey()
        val aad = SharedV2Codec.headAad(ledgerId, memberA)
        val head = SharedMemberHead(
            ledgerId = ledgerId,
            memberId = memberA,
            deviceId = deviceId,
            updatedAt = 1_000L
        )
        val encoded = SharedV2Codec.encodePayload(SharedV2Codec.canonicalJson(head), key, aad)
        assertNull(SharedV2Codec.decodePayload(encoded, SharedMemberHead::class.java, otherKey, aad))
        assertNull(SharedV2Codec.decodePayload(encoded, SharedMemberHead::class.java, key, "tampered|aad"))
        assertNull(SharedV2Codec.decodePayload(encoded, SharedMemberHead::class.java, null, aad))
        val tampered = encoded.copyOf().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }
        assertNull(SharedV2Codec.decodePayload(tampered, SharedMemberHead::class.java, key, aad))
    }

    @Test
    fun `isValidHead rejects cross-ledger cross-member and malformed data`() {
        val valid = SharedMemberHead(
            ledgerId = ledgerId,
            memberId = memberA,
            deviceId = deviceId,
            updatedAt = 1_000L,
            months = mapOf("2026-03" to "h1")
        )
        assertTrue(SharedV2Codec.isValidHead(valid, ledgerId, memberA))
        assertFalse(SharedV2Codec.isValidHead(valid, memberB, memberA))
        assertFalse(SharedV2Codec.isValidHead(valid, ledgerId, memberB))
        assertFalse(SharedV2Codec.isValidHead(valid.copy(months = mapOf("2026-13" to "h1")), ledgerId, memberA))
        assertFalse(SharedV2Codec.isValidHead(valid.copy(months = mapOf("03/2026" to "h1")), ledgerId, memberA))
        assertFalse(SharedV2Codec.isValidHead(valid.copy(schemaVersion = 1), ledgerId, memberA))
        assertFalse(SharedV2Codec.isValidHead(valid.copy(updatedAt = -1L), ledgerId, memberA))
        val tooMany = (1..241).associate { "20%02d-%02d".format(70 + it / 12, 1 + (it % 12)) to "h$it" }
        assertFalse(SharedV2Codec.isValidHead(valid.copy(months = tooMany), ledgerId, memberA))
    }

    @Test
    fun `isValidMonthShard rejects illegal bills`() {
        val good = bill("223e4567-e89b-42d3-a456-426614174000", memberA, 1_000L)
        val shard = SharedMonthShard(
            ledgerId = ledgerId,
            memberId = memberA,
            yearMonth = "2026-03",
            updatedAt = 1_000L,
            bills = listOf(good)
        )
        assertTrue(SharedV2Codec.isValidMonthShard(shard, ledgerId, memberA, "2026-03"))
        assertFalse(SharedV2Codec.isValidMonthShard(shard, ledgerId, memberB, "2026-03"))
        assertFalse(SharedV2Codec.isValidMonthShard(shard, ledgerId, memberA, "2026-04"))
        assertFalse(
            SharedV2Codec.isValidMonthShard(
                shard.copy(bills = listOf(good.copy(amount = -1.0))),
                ledgerId, memberA, "2026-03"
            )
        )
        assertFalse(
            SharedV2Codec.isValidMonthShard(
                shard.copy(bills = listOf(good.copy(amount = Double.NaN))),
                ledgerId, memberA, "2026-03"
            )
        )
        assertFalse(
            SharedV2Codec.isValidMonthShard(
                shard.copy(bills = listOf(good.copy(sharedId = null))),
                ledgerId, memberA, "2026-03"
            )
        )
        assertFalse(
            SharedV2Codec.isValidMonthShard(
                shard.copy(bills = listOf(good.copy(memberId = memberB))),
                ledgerId, memberA, "2026-03"
            )
        )
        assertFalse(
            SharedV2Codec.isValidMonthShard(
                shard.copy(bills = listOf(good.copy(isShared = false))),
                ledgerId, memberA, "2026-03"
            )
        )
    }

    @Test
    fun `isValidBudgetShard rejects illegal budgets`() {
        fun record() = SharedBudgetRecord(
            sharedId = "223e4567-e89b-42d3-a456-426614174000",
            yearMonth = "2026-03",
            categoryName = "餐饮",
            categoryKey = 11L,
            amount = 500.0,
            alertThreshold = 0.8,
            revision = 1L,
            updatedAt = 1_000L,
            deviceId = deviceId
        )
        val shard = SharedBudgetShard(
            ledgerId = ledgerId,
            memberId = memberA,
            updatedAt = 1_000L,
            budgets = listOf(record())
        )
        assertTrue(SharedV2Codec.isValidBudgetShard(shard, ledgerId, memberA))
        assertFalse(SharedV2Codec.isValidBudgetShard(shard, ledgerId, memberB))
        assertFalse(
            SharedV2Codec.isValidBudgetShard(
                shard.copy(budgets = listOf(record().copy(yearMonth = "2026-13"))),
                ledgerId, memberA
            )
        )
        assertFalse(
            SharedV2Codec.isValidBudgetShard(
                shard.copy(budgets = listOf(record().copy(amount = -5.0))),
                ledgerId, memberA
            )
        )
        assertFalse(
            SharedV2Codec.isValidBudgetShard(
                shard.copy(budgets = listOf(record().copy(alertThreshold = 1.5))),
                ledgerId, memberA
            )
        )
    }

    @Test
    fun `budget shard round-trips encrypted including tombstones`() {
        val key = SharedLedgerCrypto.generateKey()
        val aad = SharedV2Codec.budgetsAad(ledgerId, memberA)
        val shard = SharedBudgetShard(
            ledgerId = ledgerId,
            memberId = memberA,
            updatedAt = 1_000L,
            budgets = listOf(
                SharedBudgetRecord(
                    sharedId = "223e4567-e89b-42d3-a456-426614174000",
                    yearMonth = "2026-03",
                    categoryName = null,
                    categoryKey = 0L,
                    amount = 100.0,
                    alertThreshold = 0.8,
                    revision = 2L,
                    updatedAt = 2_000L,
                    deviceId = deviceId
                ),
                SharedBudgetRecord(
                    sharedId = "323e4567-e89b-42d3-a456-426614174000",
                    yearMonth = "2026-03",
                    categoryName = "餐饮",
                    categoryKey = 11L,
                    amount = 0.0,
                    alertThreshold = 0.8,
                    revision = 3L,
                    updatedAt = 3_000L,
                    deviceId = deviceId,
                    deleted = true
                )
            )
        )
        val encoded = SharedV2Codec.encodePayload(SharedV2Codec.canonicalJson(shard), key, aad)
        val decoded = SharedV2Codec.decodePayload(encoded, SharedBudgetShard::class.java, key, aad)
        assertNotNull(decoded)
        assertEquals(2, decoded!!.budgets.size)
        assertTrue(decoded.budgets.any { it.deleted })
        assertTrue(SharedV2Codec.isValidBudgetShard(decoded, ledgerId, memberA))
    }

    @Test
    fun `content hashes stay stable regardless of upload timestamp`() {
        val bills = listOf(
            bill("223e4567-e89b-42d3-a456-426614174000", memberA, 1_000L, 12.5),
            bill("323e4567-e89b-42d3-a456-426614174000", memberA, 2_000L, 99.0)
        )
        val h1 = SharedV2Codec.monthContentHash(bills)
        val h2 = SharedV2Codec.monthContentHash(bills.map { it.copy() })
        val hChanged = SharedV2Codec.monthContentHash(bills.mapIndexed { i, b -> if (i == 0) b.copy(amount = 13.0) else b })
        assertEquals(h1, h2)
        assertFalse(h1 == hChanged)

        val records = listOf(
            SharedBudgetRecord(
                sharedId = "223e4567-e89b-42d3-a456-426614174000",
                yearMonth = "2026-03",
                categoryName = "餐饮",
                categoryKey = 11L,
                amount = 500.0,
                alertThreshold = 0.8,
                revision = 1L,
                updatedAt = 1_000L,
                deviceId = deviceId
            )
        )
        assertEquals(
            SharedV2Codec.budgetsContentHash(records),
            SharedV2Codec.budgetsContentHash(records.map { it.copy() })
        )
    }
}
