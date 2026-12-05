package com.taostudio.tapaccounting.data.local.dao

import com.taostudio.tapaccounting.data.local.entity.Book
import com.taostudio.tapaccounting.ui.main.home.cleanupDeletedBookAliases
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BookDaoTest {
    @Test
    fun resolveOrCreateId_returnsStableIdForRenamedBudgetOwner() = runBlocking {
        val dao = RecordingBookDao()

        val first = dao.resolveOrCreateId("旅行账本")
        val second = dao.resolveOrCreateId("旅行账本")

        assertEquals(first, second)
        assertEquals(1, dao.books.size)
    }

    @Test
    fun resolveOrCreateId_usesReservedIdForAllBooksScope() = runBlocking {
        val dao = RecordingBookDao()

        assertEquals(BookDao.ALL_BOOKS_ID, dao.resolveOrCreateId(""))
        assertEquals(emptyList<Book>(), dao.books)
    }

    @Test
    fun deleteByName_removesMatchingBookAndReturnsDeletedCount() = runBlocking {
        val dao = RecordingBookDao()
        dao.resolveOrCreateId("日常账本")
        dao.resolveOrCreateId("测试")

        val deleted = dao.deleteByName("测试")
        val missing = dao.deleteByName("不存在")

        assertEquals(1, deleted)
        assertEquals(0, missing)
        assertNull(dao.getByName("测试"))
        assertEquals(listOf("日常账本"), dao.books.map { it.name })
    }

    @Test
    fun cleanupDeletedBookAliases_skipsBooksWithBillsOrSharedLedgerAndDeletesEmptyOnes() = runBlocking {
        val dao = RecordingBookDao()
        val emptyId = dao.resolveOrCreateId("测试")
        val busyId = dao.resolveOrCreateId("有账单")
        val sharedId = dao.resolveOrCreateId("共享")
        val deletedBudgetBookIds = mutableListOf<Long>()

        val deleted = cleanupDeletedBookAliases(
            aliases = listOf("测试", "有账单", "共享", ""),
            countBills = { name -> if (name == "有账单") 3 else 0 },
            getBookByName = { name -> dao.getByName(name) },
            hasSharedLedger = { bookId -> bookId == sharedId },
            deleteBudgetsByBookId = { bookId -> deletedBudgetBookIds += bookId },
            deleteBookByName = { name -> dao.deleteByName(name) },
        )

        assertEquals(1, deleted)
        assertEquals(listOf(emptyId), deletedBudgetBookIds)
        assertNull(dao.getByName("测试"))
        assertEquals(busyId, dao.getByName("有账单")?.id)
        assertEquals(sharedId, dao.getByName("共享")?.id)
    }

    private class RecordingBookDao : BookDao {
        val books = mutableListOf<Book>()
        private var nextId = 1L

        override suspend fun getByName(name: String) = books.firstOrNull { it.name == name }

        override suspend fun getById(id: Long) = books.firstOrNull { it.id == id }

        override suspend fun getAll() = books.toList()

        override suspend fun insert(book: Book): Long {
            if (books.any { it.name == book.name }) return -1
            val id = nextId++
            books += book.copy(id = id)
            return id
        }

        override suspend fun deleteByName(name: String): Int {
            val before = books.size
            books.removeAll { it.name == name }
            return before - books.size
        }
    }
}
