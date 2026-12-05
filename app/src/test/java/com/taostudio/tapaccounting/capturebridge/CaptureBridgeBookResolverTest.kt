package com.taostudio.tapaccounting.capturebridge

import com.taostudio.tapaccounting.data.local.entity.Book
import com.taostudio.tapaccounting.data.local.entity.SharedLedger
import org.junit.Assert.assertEquals
import org.junit.Test

class CaptureBridgeBookResolverTest {

    @Test
    fun `activeDbBookNames ignores deleted zero-bill ghost books in books table`() {
        val bookRows = listOf(
            Book(id = 1L, name = "日常账本"),
            Book(id = 2L, name = "家庭账本"),
            Book(id = 7L, name = "测试"),
            Book(id = 9L, name = "共享旅游"),
        )
        val sharedLedgers = listOf(
            SharedLedger(
                id = 10L,
                uuid = "ledger-uuid",
                bookId = 9L,
                name = "共享旅游",
                webdavUrl = "https://example.com",
                webdavUser = "user",
                remotePath = "/shared",
                localMemberId = "m1",
                createdAt = 1000L,
            )
        )

        val active = CaptureBridgeBookResolver.activeDbBookNames(
            billBookNames = listOf("家庭账本"),
            sharedLedgers = sharedLedgers,
            bookRowsById = bookRows.associateBy { it.id },
        )

        assertEquals(listOf("家庭账本", "共享旅游"), active)
    }

    @Test
    fun `buildBookInfos uses existing book row id and falls back to index plus one`() {
        val bookRows = listOf(
            Book(id = 2L, name = "家庭账本"),
            Book(id = 9L, name = "共享旅游"),
        )

        val infos = CaptureBridgeBookResolver.buildBookInfos(
            bookNames = listOf("家庭账本", "新账本", "共享旅游"),
            bookRows = bookRows,
        )

        assertEquals(listOf(2L, 2L, 9L), infos.map { it.id })
        assertEquals(listOf("家庭账本", "新账本", "共享旅游"), infos.map { it.name })
    }
}
