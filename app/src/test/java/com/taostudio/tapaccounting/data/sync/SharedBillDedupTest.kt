package com.taostudio.tapaccounting.data.sync

import com.taostudio.tapaccounting.data.local.entity.Bill
import org.junit.Assert.assertEquals
import org.junit.Test

class SharedBillDedupTest {
    private fun bill(id: Long, time: Long = 1_700_000_000_000L, amount: Double = 10.0, remark: String = "奶茶", sharedId: String? = null): Bill {
        return Bill(id = id, type = Bill.TYPE_EXPENSE, subType = Bill.SUBTYPE_NORMAL, amount = amount, categoryName = "餐饮", time = time, remark = remark, sharedId = sharedId)
    }

    @Test fun `plain duplicates are skipped`() {
        val local = listOf(bill(1), bill(2, remark = "独有"))
        val remote = listOf(bill(101))
        val preview = SharedBillDedup.preview(local, remote)
        assertEquals(2, preview.localTotalCount)
        assertEquals(1, preview.duplicateCount)
        assertEquals(1, preview.uniqueToUploadCount)
        assertEquals(setOf(2L), preview.uniqueLocalBillIds)
    }

    @Test fun `multiset same order multiple items counts correctly`() {
        // 远端 1 笔，本地 2 笔完全相同 → 跳过 1 笔、保留 1 笔
        val local = listOf(bill(1, remark = "同单"), bill(2, remark = "同单"))
        val remote = listOf(bill(101, remark = "同单"))
        val preview = SharedBillDedup.preview(local, remote)
        assertEquals(1, preview.duplicateCount)
        assertEquals(1, preview.uniqueToUploadCount)
    }

    @Test fun `sharedId exact match wins`() {
        val local = listOf(bill(1, remark = "改了备注", sharedId = "123e4567-e89b-42d3-a456-426614174000"))
        val remote = listOf(bill(101, remark = "原始备注", sharedId = "123e4567-e89b-42d3-a456-426614174000"))
        val preview = SharedBillDedup.preview(local, remote)
        assertEquals(1, preview.duplicateCount)
        assertEquals(0, preview.uniqueToUploadCount)
    }
}
