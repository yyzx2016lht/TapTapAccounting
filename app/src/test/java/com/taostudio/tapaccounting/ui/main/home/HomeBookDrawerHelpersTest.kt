package com.taostudio.tapaccounting.ui.main.home

import com.taostudio.tapaccounting.BookAccountManager
import com.taostudio.tapaccounting.data.local.entity.SharedLedger
import com.taostudio.tapaccounting.data.local.entity.SharedMember
import com.taostudio.tapaccounting.data.local.entity.SyncState
import com.taostudio.tapaccounting.logic.BookPeriodTotals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.concurrent.TimeUnit

class HomeBookDrawerHelpersTest {

    private val defaultBook = "日常账本"

    // ---- buildDisplayBooks ----

    @Test
    fun `collapsed books hide behind a group row placed after regular books`() {
        val result = HomeBookDrawerHelpers.buildDisplayBooks(
            books = listOf("日常账本", "旧账本", "家庭账本"),
            collapsedBooks = listOf("旧账本"),
            collapsedGroupExpanded = false,
            defaultBookName = defaultBook
        )

        assertEquals(
            listOf(
                defaultBook,
                "家庭账本",
                BookAccountManager.COLLAPSED_BOOK_GROUP,
                BookAccountManager.ALL_BOOK
            ),
            result
        )
    }

    @Test
    fun `expanded group reveals collapsed books after the group row`() {
        val result = HomeBookDrawerHelpers.buildDisplayBooks(
            books = listOf("日常账本", "旧账本", "家庭账本"),
            collapsedBooks = listOf("旧账本"),
            collapsedGroupExpanded = true,
            defaultBookName = defaultBook
        )

        assertEquals(
            listOf(
                defaultBook,
                "家庭账本",
                BookAccountManager.COLLAPSED_BOOK_GROUP,
                "旧账本",
                BookAccountManager.ALL_BOOK
            ),
            result
        )
    }

    @Test
    fun `no collapsed books means no group row`() {
        val result = HomeBookDrawerHelpers.buildDisplayBooks(
            books = listOf("日常账本", "家庭账本"),
            collapsedBooks = emptyList(),
            collapsedGroupExpanded = false,
            defaultBookName = defaultBook
        )

        assertEquals(listOf(defaultBook, "家庭账本", BookAccountManager.ALL_BOOK), result)
    }

    @Test
    fun `all book entry is skipped when only the default book exists`() {
        val result = HomeBookDrawerHelpers.buildDisplayBooks(
            books = listOf(defaultBook),
            collapsedBooks = emptyList(),
            collapsedGroupExpanded = false,
            defaultBookName = defaultBook
        )

        assertEquals(listOf(defaultBook), result)
    }

    @Test
    fun `default book is hoisted first even when it is not in the saved order`() {
        val result = HomeBookDrawerHelpers.buildDisplayBooks(
            books = listOf("家庭账本", "旅行账本"),
            collapsedBooks = emptyList(),
            collapsedGroupExpanded = false,
            defaultBookName = defaultBook
        )

        assertEquals(listOf(defaultBook, "家庭账本", "旅行账本", BookAccountManager.ALL_BOOK), result)
    }

    @Test
    fun `blank and system names are normalized away before ordering`() {
        val result = HomeBookDrawerHelpers.buildDisplayBooks(
            books = listOf(" ", "家庭账本", BookAccountManager.ALL_BOOK, "家庭账本"),
            collapsedBooks = emptyList(),
            collapsedGroupExpanded = false,
            defaultBookName = BookAccountManager.DEFAULT_BOOK
        )

        assertEquals(listOf(BookAccountManager.DEFAULT_BOOK, "家庭账本", BookAccountManager.ALL_BOOK), result)
    }

    // ---- formatBookSummary ----

    @Test
    fun `summary without bills says nothing was recorded this month`() {
        assertEquals(
            "本月暂无记账",
            HomeBookDrawerHelpers.formatBookSummary(BookPeriodTotals())
        )
    }

    @Test
    fun `summary with only income reports income and count`() {
        val text = HomeBookDrawerHelpers.formatBookSummary(
            BookPeriodTotals(expense = 0.0, income = 1234.5, count = 2)
        )

        assertTrue(text.startsWith("本月收入 ¥"))
        assertTrue(text.contains("2 笔"))
        assertFalse(text.contains("本月支出"))
    }

    @Test
    fun `summary with expenses reports the expense total`() {
        val text = HomeBookDrawerHelpers.formatBookSummary(
            BookPeriodTotals(expense = 89.9, income = 500.0, count = 4)
        )

        assertTrue(text.startsWith("本月支出 ¥"))
        assertTrue(text.contains("4 笔"))
    }

    @Test
    fun `summary with zero amounts but bills still uses the expense branch`() {
        val text = HomeBookDrawerHelpers.formatBookSummary(
            BookPeriodTotals(expense = 0.0, income = 0.0, count = 1)
        )

        assertTrue(text.startsWith("本月支出 ¥"))
        assertTrue(text.endsWith("1 笔"))
    }

    // ---- maskSharedAccount ----

    @Test
    fun `mask keeps the domain and the first character of an email account`() {
        assertEquals("m***@example.com", HomeSharedLedgerHelpers.maskSharedAccount("me@example.com"))
    }

    @Test
    fun `mask trims surrounding whitespace`() {
        assertEquals("m***@example.com", HomeSharedLedgerHelpers.maskSharedAccount("  me@example.com  "))
    }

    @Test
    fun `mask falls back to two characters when there is no usable at sign`() {
        assertEquals("ab***", HomeSharedLedgerHelpers.maskSharedAccount("ab"))
        assertEquals("a@***", HomeSharedLedgerHelpers.maskSharedAccount("a@b"))
        assertEquals("***", HomeSharedLedgerHelpers.maskSharedAccount(""))
    }

    // ---- sharedDetailDescription ----

    @Test
    fun `shared detail lists creator, waiting member and pending upload count`() {
        val local = member(joinOrder = 1, name = "我", local = true)
        val snapshot = SharedDetailSnapshot(
            ledger = ledger(),
            members = listOf(
                member(joinOrder = 2, name = "", local = false),
                local
            ),
            localMember = local,
            syncState = null,
            pendingCount = 3
        )

        val text = HomeSharedLedgerHelpers.sharedDetailDescription(snapshot)

        assertTrue(text.startsWith("坚果云 WebDAV · m***@example.com"))
        assertTrue(text.contains("我的身份：创建者"))
        assertTrue(text.contains("成员 2/${SharedLedger.ACTIVE_MEMBER_LIMIT}"))
        assertTrue(text.contains("• 我（创建者 · 我）"))
        assertTrue(text.contains("• 等待加入"))
        assertTrue(text.endsWith("尚未完成首次同步 · 待上传 3 项"))
        assertTrue(text.indexOf("• 我") < text.indexOf("• 等待加入"))
    }

    @Test
    fun `shared detail names a non-creator by join order`() {
        val local = member(joinOrder = 2, name = "小林", local = true)
        val snapshot = SharedDetailSnapshot(
            ledger = ledger(),
            members = listOf(member(joinOrder = 1, name = "阿杰", local = false), local),
            localMember = local,
            syncState = null,
            pendingCount = 0
        )

        val text = HomeSharedLedgerHelpers.sharedDetailDescription(snapshot)

        assertTrue(text.contains("我的身份：成员 2"))
        assertTrue(text.contains("• 阿杰（创建者）"))
        assertTrue(text.contains("• 小林（我）"))
    }

    @Test
    fun `shared detail reports syncing failure and last sync states`() {
        val local = member(joinOrder = 1, name = "我", local = true)
        fun snapshot(state: SyncState?) = SharedDetailSnapshot(
            ledger = ledger(),
            members = listOf(local),
            localMember = local,
            syncState = state,
            pendingCount = 1
        )

        assertTrue(
            HomeSharedLedgerHelpers.sharedDetailDescription(snapshot(SyncState(1L, "d", isSyncing = true)))
                .contains("同步中 · 待上传 1 项")
        )
        assertTrue(
            HomeSharedLedgerHelpers.sharedDetailDescription(snapshot(SyncState(1L, "d", lastError = "boom")))
                .contains("同步失败：boom · 待上传 1 项")
        )
        assertTrue(
            HomeSharedLedgerHelpers.sharedDetailDescription(snapshot(SyncState(1L, "d", lastSyncTime = 1_700_000_000_000L)))
                .contains("最近同步：")
        )
    }

    // ---- memberManageCards ----

    @Test
    fun `member manage collapses one creator plus one member plus two pending seats into five cards`() {
        val local = member(joinOrder = 1, name = "我", local = true)
        val snapshot = SharedDetailSnapshot(
            ledger = ledger(),
            members = listOf(
                local,
                member(joinOrder = 2, name = "小林", local = false, joinedAt = 100L),
                member(joinOrder = 3, name = "", local = false, profileId = "profile-3"),
                member(joinOrder = 4, name = "", local = false)
            ),
            localMember = local,
            syncState = null,
            pendingCount = 0
        )

        val cards = HomeSharedLedgerHelpers.memberManageCards(snapshot)

        assertEquals(5, cards.size)
        assertEquals(
            listOf(
                SharedMemberCardKind.INVITE_NEW_MEMBER,
                SharedMemberCardKind.EDIT_MY_NAME,
                SharedMemberCardKind.REMOVE_JOINED_MEMBER,
                SharedMemberCardKind.INVITE_PENDING_SEAT,
                SharedMemberCardKind.PENDING_SEAT_ACTIONS
            ),
            cards.map { it.kind }
        )
        assertEquals("邀请新成员（4/${SharedLedger.ACTIVE_MEMBER_LIMIT}）", cards[0].title)
        assertEquals("修改我的成员名称", cards[1].title)
        assertEquals("小林（成员 2）", cards[2].title)
        assertEquals("成员3（待认领历史席位）", cards[3].title)
        assertEquals("成员 4（等待加入）", cards[4].title)
        assertTrue(cards[2].highRisk)
        assertFalse(cards[3].highRisk)
        assertFalse(cards[4].highRisk)
        assertEquals("member-2", cards[2].memberId)
        assertEquals("member-3", cards[3].memberId)
        assertEquals("member-4", cards[4].memberId)
    }

    @Test
    fun `member manage keeps every capability even when the ledger is full`() {
        val local = member(joinOrder = 1, name = "我", local = true)
        val snapshot = SharedDetailSnapshot(
            ledger = ledger(),
            members = buildList {
                add(local)
                (2..SharedLedger.ACTIVE_MEMBER_LIMIT).forEach { order ->
                    add(member(joinOrder = order, name = "成员$order", local = false, joinedAt = 100L))
                }
            },
            localMember = local,
            syncState = null,
            pendingCount = 0
        )

        val cards = HomeSharedLedgerHelpers.memberManageCards(snapshot)

        // 满员不再显示「邀请新成员」，但改名 + 4 张成员卡片仍然保留
        assertEquals(SharedLedger.ACTIVE_MEMBER_LIMIT, cards.size)
        assertEquals(SharedMemberCardKind.EDIT_MY_NAME, cards.first().kind)
        assertEquals(
            SharedLedger.ACTIVE_MEMBER_LIMIT - 1,
            cards.count { it.kind == SharedMemberCardKind.REMOVE_JOINED_MEMBER }
        )
    }

    @Test
    fun `non-creator only gets the edit-name card and never manages other members`() {
        val local = member(joinOrder = 2, name = "小林", local = true, joinedAt = 100L)
        val snapshot = SharedDetailSnapshot(
            ledger = ledger(),
            members = listOf(
                member(joinOrder = 1, name = "阿杰", local = false, joinedAt = 100L),
                local,
                member(joinOrder = 3, name = "", local = false)
            ),
            localMember = local,
            syncState = null,
            pendingCount = 0
        )

        val cards = HomeSharedLedgerHelpers.memberManageCards(snapshot)

        assertEquals(1, cards.size)
        assertEquals(SharedMemberCardKind.EDIT_MY_NAME, cards.single().kind)
    }

    // ---- currentMonthRange ----

    @Test
    fun `december range runs from the first to the last millisecond of the month`() {
        val now = at(2026, Calendar.DECEMBER, 31, hour = 23)

        val (start, end) = HomeBookDrawerHelpers.currentMonthRange(now)

        assertEquals(2026, cursor(start).get(Calendar.YEAR))
        assertEquals(Calendar.DECEMBER, cursor(start).get(Calendar.MONTH))
        assertEquals(1, cursor(start).get(Calendar.DAY_OF_MONTH))
        assertEquals(0, cursor(start).get(Calendar.HOUR_OF_DAY))
        assertEquals(0, cursor(start).get(Calendar.MINUTE))
        assertEquals(0, cursor(start).get(Calendar.SECOND))
        assertEquals(0, cursor(start).get(Calendar.MILLISECOND))
        assertEquals(TimeUnit.DAYS.toMillis(31) - 1, end - start)
        assertEquals(31, cursor(end).get(Calendar.DAY_OF_MONTH))
        assertEquals(23, cursor(end).get(Calendar.HOUR_OF_DAY))
        assertEquals(59, cursor(end).get(Calendar.MINUTE))
    }

    @Test
    fun `range does not mutate the calendar passed in`() {
        val now = at(2026, Calendar.DECEMBER, 31, hour = 23)

        HomeBookDrawerHelpers.currentMonthRange(now)

        assertEquals(31, now.get(Calendar.DAY_OF_MONTH))
        assertEquals(23, now.get(Calendar.HOUR_OF_DAY))
    }

    @Test
    fun `january and february ranges respect year and leap-year boundaries`() {
        val january = HomeBookDrawerHelpers.currentMonthRange(at(2026, Calendar.JANUARY, 1, hour = 0))
        assertEquals(TimeUnit.DAYS.toMillis(31) - 1, january.second - january.first)
        assertEquals(2026, cursor(january.second).get(Calendar.YEAR))
        assertEquals(Calendar.JANUARY, cursor(january.second).get(Calendar.MONTH))

        val february2027 = HomeBookDrawerHelpers.currentMonthRange(at(2027, Calendar.FEBRUARY, 10))
        assertEquals(TimeUnit.DAYS.toMillis(28) - 1, february2027.second - february2027.first)

        val february2028 = HomeBookDrawerHelpers.currentMonthRange(at(2028, Calendar.FEBRUARY, 10))
        assertEquals(TimeUnit.DAYS.toMillis(29) - 1, february2028.second - february2028.first)
    }

    @Test
    fun `year end range stays inside the final month`() {
        val (start, end) = HomeBookDrawerHelpers.currentMonthRange(at(2026, Calendar.DECEMBER, 31, hour = 23))

        assertEquals(2026, cursor(end).get(Calendar.YEAR))
        assertTrue(cursor(end).get(Calendar.MONTH) == Calendar.DECEMBER)
        assertTrue(cursor(start).get(Calendar.YEAR) == 2026)
    }

    private fun member(
        joinOrder: Int,
        name: String,
        local: Boolean,
        profileId: String? = null,
        joinedAt: Long? = null
    ) = SharedMember(
        id = joinOrder.toLong(),
        ledgerId = 1L,
        memberId = "member-$joinOrder",
        displayName = name,
        joinOrder = joinOrder,
        isLocal = local,
        profileId = profileId,
        joinedAt = joinedAt
    )

    private fun ledger() = SharedLedger(
        id = 1L,
        uuid = "uuid-1",
        bookId = 2L,
        name = "家庭账本",
        webdavUrl = "https://dav.jianguoyun.com/dav/",
        webdavUser = "me@example.com",
        remotePath = "/apps/flip",
        localMemberId = "member-1",
        createdAt = 0L
    )

    private fun at(year: Int, month: Int, day: Int, hour: Int = 12): Calendar =
        Calendar.getInstance().apply {
            clear()
            set(year, month, day, hour, 30, 45)
        }

    private fun cursor(millis: Long): Calendar =
        Calendar.getInstance().apply { timeInMillis = millis }
}
