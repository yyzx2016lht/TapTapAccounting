package com.taostudio.tapaccounting.capture.data

import com.taostudio.tapaccounting.capture.contract.CaptureStatus
import com.taostudio.tapaccounting.capture.contract.LocalBillType
import com.taostudio.tapaccounting.capture.dedup.DuplicateDetector
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptureRepositoryTransferSplitTest {

    private class FakePaymentCaptureDao : PaymentCaptureDao {
        val items = linkedMapOf<String, PaymentCapture>()

        override suspend fun insert(capture: PaymentCapture): Long {
            if (items.containsKey(capture.id)) return -1L
            items[capture.id] = capture
            return 1L
        }

        override suspend fun update(capture: PaymentCapture): Int {
            if (!items.containsKey(capture.id)) return 0
            items[capture.id] = capture
            return 1
        }

        override suspend fun listRecent(limit: Int): List<PaymentCapture> =
            items.values.sortedByDescending { it.paidAt }.take(limit)

        override suspend fun listByStatuses(statuses: List<String>, limit: Int): List<PaymentCapture> =
            items.values.filter { it.status in statuses }.sortedByDescending { it.paidAt }.take(limit)

        override suspend fun listByStatusesPage(statuses: List<String>, limit: Int, offset: Int): List<PaymentCapture> =
            items.values.filter { it.status in statuses }.sortedByDescending { it.paidAt }.drop(offset).take(limit)

        override suspend fun findById(id: String): PaymentCapture? = items[id]

        override suspend fun findBySourceTxn(source: String, sourceTxnId: String): PaymentCapture? =
            items.values.firstOrNull { it.source == source && it.sourceTxnId == sourceTxnId }

        override suspend fun countByStatus(statuses: List<String>): Int =
            items.values.count { it.status in statuses }

        override suspend fun updateStatus(id: String, status: String, updatedAt: Long): Int {
            val cur = items[id] ?: return 0
            items[id] = cur.copy(status = status, updatedAt = updatedAt)
            return 1
        }

        override suspend fun updateNote(id: String, note: String?, updatedAt: Long): Int {
            val cur = items[id] ?: return 0
            items[id] = cur.copy(note = note, updatedAt = updatedAt)
            return 1
        }

        override suspend fun updateBillTypeAndSubType(id: String, billType: Int?, subType: Int?, updatedAt: Long): Int {
            val cur = items[id] ?: return 0
            items[id] = cur.copy(billType = billType, subType = subType, updatedAt = updatedAt)
            return 1
        }

        override suspend fun updateAssetName(id: String, assetName: String?, updatedAt: Long): Int {
            val cur = items[id] ?: return 0
            items[id] = cur.copy(assetName = assetName, updatedAt = updatedAt)
            return 1
        }

        override suspend fun updateToAssetName(id: String, toAssetName: String?, updatedAt: Long): Int {
            val cur = items[id] ?: return 0
            items[id] = cur.copy(toAssetName = toAssetName, updatedAt = updatedAt)
            return 1
        }

        override suspend fun resolvePendingToAssetName(oldName: String, newName: String, updatedAt: Long): Int = 0
        override suspend fun renameAssetName(oldName: String, newName: String, updatedAt: Long): Int = 0
        override suspend fun renameToAssetName(oldName: String, newName: String, updatedAt: Long): Int = 0

        override suspend fun updateRefundSourceBillId(id: String, billId: Long?, needsLink: Boolean, updatedAt: Long): Int {
            val cur = items[id] ?: return 0
            items[id] = cur.copy(refundSourceBillId = billId, needsRefundLink = needsLink, updatedAt = updatedAt)
            return 1
        }

        override suspend fun resetPendingRefundLinks(updatedAt: Long): Int = 0

        override suspend fun updateSplitRequested(id: String, splitRequested: Boolean, updatedAt: Long): Int {
            val cur = items[id] ?: return 0
            items[id] = cur.copy(splitRequested = splitRequested, updatedAt = updatedAt)
            return 1
        }

        override suspend fun updateBookName(id: String, bookName: String?, updatedAt: Long): Int {
            val cur = items[id] ?: return 0
            items[id] = cur.copy(bookName = bookName, updatedAt = updatedAt)
            return 1
        }

        override suspend fun updateExcludeFromStats(id: String, excludeFromStats: Boolean, updatedAt: Long): Int {
            val cur = items[id] ?: return 0
            items[id] = cur.copy(excludeFromStats = excludeFromStats, updatedAt = updatedAt)
            return 1
        }

        override suspend fun updateCategoryName(id: String, categoryName: String?, updatedAt: Long): Int {
            val cur = items[id] ?: return 0
            items[id] = cur.copy(categoryName = categoryName, updatedAt = updatedAt)
            return 1
        }

        override suspend fun updateDraftFields(
            id: String,
            note: String?,
            assetName: String?,
            categoryName: String?,
            updatedAt: Long,
        ): Int {
            val cur = items[id] ?: return 0
            items[id] = cur.copy(note = note, assetName = assetName, categoryName = categoryName, updatedAt = updatedAt)
            return 1
        }

        override suspend fun findPotentialDuplicates(
            amountCents: Long,
            startTime: Long,
            endTime: Long,
            statuses: List<String>,
        ): List<PaymentCapture> = items.values.filter {
            it.amountCents == amountCents &&
                it.paidAt in startTime..endTime &&
                it.status in statuses
        }

        override suspend fun listMergedChildren(groupId: String): List<PaymentCapture> =
            items.values.filter { it.groupId == groupId }.sortedBy { it.createdAt }

        override suspend fun unmerge(id: String, status: String, updatedAt: Long): Int {
            val cur = items[id] ?: return 0
            items[id] = cur.copy(status = status, groupId = null, updatedAt = updatedAt)
            return 1
        }

        override suspend fun deleteById(id: String): Int =
            if (items.remove(id) != null) 1 else 0

        override suspend fun deleteByStatusesOlderThan(statuses: List<String>, cutoff: Long): Int = 0
        override suspend fun deleteByStatuses(statuses: List<String>): Int = 0
    }

    private fun capture(
        id: String,
        billType: Int? = LocalBillType.TYPE_EXPENSE,
        subType: Int? = LocalBillType.SUBTYPE_NORMAL,
        amountCents: Long = 5000L,
        assetName: String? = "建设银行",
        toAssetName: String? = null,
        paymentMethodRaw: String? = assetName,
        merchant: String? = "测试商户",
        channel: String? = "微信支付",
        source: String = "WECHAT",
        sourceTxnId: String? = "txn_$id",
        note: String? = null,
        categoryName: String? = if (billType == LocalBillType.TYPE_TRANSFER) null else "餐饮",
        ruleName: String? = null,
        rawJson: String? = null,
        status: String = CaptureStatus.PENDING,
        groupId: String? = null,
        paidAt: Long = 1_795_000_000_000L,
    ) = PaymentCapture(
        id = id,
        source = source,
        sourceTxnId = sourceTxnId,
        amountCents = amountCents,
        currency = "CNY",
        merchant = merchant,
        categoryName = categoryName,
        categorySource = if (categoryName != null) CategorySource.MANUAL else null,
        paymentMethodRaw = paymentMethodRaw,
        assetName = assetName,
        toAssetName = toAssetName,
        paidAt = paidAt,
        capturedAt = paidAt,
        bookName = "日常账本",
        note = note,
        billType = billType,
        subType = subType,
        status = status,
        needsAmount = false,
        rawJson = rawJson,
        ruleName = ruleName,
        groupId = groupId,
        channel = channel,
        createdAt = paidAt,
        updatedAt = paidAt,
    )

    @Test
    fun `manual merge marks both records DUPLICATE losslessly and split restores them and deletes synthetic transfer`() = runBlocking {
        val dao = FakePaymentCaptureDao()
        val repo = CaptureRepository(dao)

        val expense = capture(
            id = "exp-1",
            billType = LocalBillType.TYPE_EXPENSE,
            assetName = "建设银行",
            channel = "建设银行动账提醒",
            merchant = "支出通知",
            note = "转出",
            categoryName = "日用百货",
        )
        val income = capture(
            id = "inc-1",
            billType = LocalBillType.TYPE_INCOME,
            assetName = "招商银行",
            channel = "招商银行[入账]",
            merchant = "入账通知",
            note = "到账",
            categoryName = "其他",
            paidAt = 1_795_000_015_000L,
        )
        dao.insert(expense)
        dao.insert(income)

        val synthetic = repo.mergeExpenseAndIncomeAsTransfer(income.id, expense.id, listOf("花呗"))
        assertNotNull(synthetic)
        synthetic!!

        assertEquals(CaptureStatus.PENDING, dao.items[synthetic.id]?.status)
        assertEquals(LocalBillType.TYPE_TRANSFER, synthetic.billType)
        assertEquals(LocalBillType.SUBTYPE_NORMAL, synthetic.subType)
        assertEquals("建设银行", synthetic.assetName)
        assertEquals("招商银行", synthetic.toAssetName)
        assertEquals("建设银行动账提醒 + 招商银行[入账]", synthetic.channel)

        val dupExpense = dao.items["exp-1"]!!
        val dupIncome = dao.items["inc-1"]!!
        assertEquals(CaptureStatus.DUPLICATE, dupExpense.status)
        assertEquals(synthetic.id, dupExpense.groupId)
        assertEquals("日用百货", dupExpense.categoryName)
        assertEquals("支出通知", dupExpense.merchant)
        assertEquals("txn_exp-1", dupExpense.sourceTxnId)

        assertEquals(CaptureStatus.DUPLICATE, dupIncome.status)
        assertEquals(synthetic.id, dupIncome.groupId)
        assertEquals("其他", dupIncome.categoryName)
        assertEquals("txn_inc-1", dupIncome.sourceTxnId)

        // Split manual transfer back
        val splitOutcome = repo.splitMergedTransfer(synthetic.id)
        assertNotNull(splitOutcome)
        assertTrue(splitOutcome!!.wasManualMerge)
        assertNull(splitOutcome.updatedParent)
        assertNull(dao.items[synthetic.id])

        val restoredExp = dao.items["exp-1"]!!
        val restoredInc = dao.items["inc-1"]!!
        assertEquals(CaptureStatus.PENDING, restoredExp.status)
        assertNull(restoredExp.groupId)
        assertEquals(LocalBillType.TYPE_EXPENSE, restoredExp.billType)
        assertEquals("日用百货", restoredExp.categoryName)

        assertEquals(CaptureStatus.PENDING, restoredInc.status)
        assertNull(restoredInc.groupId)
        assertEquals(LocalBillType.TYPE_INCOME, restoredInc.billType)
        assertEquals("其他", restoredInc.categoryName)
    }

    @Test
    fun `unmerge one child of manual transfer restores both children and deletes synthetic parent`() = runBlocking {
        val dao = FakePaymentCaptureDao()
        val repo = CaptureRepository(dao)

        dao.insert(capture(id = "exp-1", billType = LocalBillType.TYPE_EXPENSE, assetName = "建设银行"))
        dao.insert(capture(id = "inc-1", billType = LocalBillType.TYPE_INCOME, assetName = "招商银行"))

        val synthetic = repo.mergeExpenseAndIncomeAsTransfer("exp-1", "inc-1")!!
        assertTrue(repo.unmerge("inc-1"))

        assertNull(dao.items[synthetic.id])
        assertEquals(CaptureStatus.PENDING, dao.items["exp-1"]?.status)
        assertNull(dao.items["exp-1"]?.groupId)
        assertEquals(CaptureStatus.PENDING, dao.items["inc-1"]?.status)
        assertNull(dao.items["inc-1"]?.groupId)
    }

    @Test
    fun `mergeExpenseAndIncomeAsTransfer rejects non-pending or same-account records`() = runBlocking {
        val dao = FakePaymentCaptureDao()
        val repo = CaptureRepository(dao)

        dao.insert(capture(id = "exp-ignored", billType = LocalBillType.TYPE_EXPENSE, assetName = "建设银行", status = CaptureStatus.IGNORED))
        dao.insert(capture(id = "inc-1", billType = LocalBillType.TYPE_INCOME, assetName = "招商银行"))
        assertNull(repo.mergeExpenseAndIncomeAsTransfer("exp-ignored", "inc-1"))

        dao.insert(capture(id = "exp-same", billType = LocalBillType.TYPE_EXPENSE, assetName = "招商银行"))
        assertNull(repo.mergeExpenseAndIncomeAsTransfer("exp-same", "inc-1"))
    }

    @Test
    fun `split auto-merged recharge income plus expense restores parent to income`() = runBlocking {
        val dao = FakePaymentCaptureDao()
        val repo = CaptureRepository(dao)

        val incomeFirst = capture(
            id = "card-income",
            billType = LocalBillType.TYPE_INCOME,
            assetName = "公交卡",
            merchant = "岭南通",
            source = "SMS",
            channel = "银行短信",
            rawJson = """{"title":"充值到账","text":"本次充值：50.00 元"}""",
        )
        val expenseLater = capture(
            id = "wechat-expense",
            billType = LocalBillType.TYPE_EXPENSE,
            assetName = "建设银行",
            merchant = "岭南通",
            source = "WECHAT",
            channel = "微信支付",
        )
        val mergedParent = DuplicateDetector.merge(incomeFirst, expenseLater)
        dao.insert(mergedParent)
        dao.insert(expenseLater.copy(status = CaptureStatus.DUPLICATE, groupId = mergedParent.id))

        val outcome = repo.splitMergedTransfer(mergedParent.id)!!
        assertEquals(false, outcome.wasManualMerge)

        val parentAfter = dao.items[mergedParent.id]!!
        assertEquals(LocalBillType.TYPE_INCOME, parentAfter.billType)
        assertEquals(LocalBillType.SUBTYPE_NORMAL, parentAfter.subType)
        assertEquals("公交卡", parentAfter.assetName)
        assertNull(parentAfter.toAssetName)
        assertEquals("银行短信", parentAfter.channel)

        val childAfter = dao.items["wechat-expense"]!!
        assertEquals(CaptureStatus.PENDING, childAfter.status)
        assertNull(childAfter.groupId)
    }

    @Test
    fun `split auto-merged expense plus recharge income restores parent to expense`() = runBlocking {
        val dao = FakePaymentCaptureDao()
        val repo = CaptureRepository(dao)

        val expenseFirst = capture(
            id = "wechat-expense",
            billType = LocalBillType.TYPE_EXPENSE,
            assetName = "建设银行",
            merchant = "岭南通",
            source = "WECHAT",
            channel = "微信支付",
        )
        val incomeLater = capture(
            id = "card-income",
            billType = LocalBillType.TYPE_INCOME,
            assetName = "公交卡",
            merchant = "岭南通",
            source = "SMS",
            channel = "银行短信",
            rawJson = """{"title":"充值到账","text":"本次充值：50.00 元"}""",
        )
        val mergedParent = DuplicateDetector.merge(expenseFirst, incomeLater)
        dao.insert(mergedParent)
        dao.insert(incomeLater.copy(status = CaptureStatus.DUPLICATE, groupId = mergedParent.id))

        val outcome = repo.splitMergedTransfer(mergedParent.id)!!
        assertEquals(false, outcome.wasManualMerge)

        val parentAfter = dao.items[mergedParent.id]!!
        assertEquals(LocalBillType.TYPE_EXPENSE, parentAfter.billType)
        assertEquals(LocalBillType.SUBTYPE_NORMAL, parentAfter.subType)
        assertEquals("建设银行", parentAfter.assetName)
        assertNull(parentAfter.toAssetName)
        assertEquals("微信支付", parentAfter.channel)

        val childAfter = dao.items["card-income"]!!
        assertEquals(CaptureStatus.PENDING, childAfter.status)
        assertNull(childAfter.groupId)
    }

    @Test
    fun `split auto-merged native wallet recharge transfer plus expense keeps parent as transfer`() = runBlocking {
        val dao = FakePaymentCaptureDao()
        val repo = CaptureRepository(dao)

        val nativeRecharge = capture(
            id = "wallet-recharge",
            billType = LocalBillType.TYPE_TRANSFER,
            assetName = null,
            toAssetName = "公交卡",
            merchant = "充值成功",
            source = "com.finshell.wallet",
            channel = "OPPO/一加钱包[充值]",
            rawJson = """{"title":"充值成功","walletKind":"recharge"}""",
        )
        val topUpExpense = capture(
            id = "wechat-expense",
            billType = LocalBillType.TYPE_EXPENSE,
            assetName = "建设银行",
            merchant = "岭南通",
            source = "WECHAT",
            channel = "微信支付",
        )
        val mergedParent = DuplicateDetector.merge(nativeRecharge, topUpExpense)
        dao.insert(mergedParent)
        dao.insert(topUpExpense.copy(status = CaptureStatus.DUPLICATE, groupId = mergedParent.id))

        repo.splitMergedTransfer(mergedParent.id)!!

        val parentAfter = dao.items[mergedParent.id]!!
        assertEquals(LocalBillType.TYPE_TRANSFER, parentAfter.billType)
        assertEquals("OPPO/一加钱包[充值]", parentAfter.channel)
        assertEquals(CaptureStatus.PENDING, dao.items["wechat-expense"]?.status)
        assertNull(dao.items["wechat-expense"]?.groupId)
    }

    @Test
    fun `split auto-merged native transfer plus bank income keeps parent as transfer`() = runBlocking {
        val dao = FakePaymentCaptureDao()
        val repo = CaptureRepository(dao)

        val transfer = capture(
            id = "wx-withdraw",
            billType = LocalBillType.TYPE_TRANSFER,
            assetName = "微信零钱",
            toAssetName = "招商银行",
            merchant = "提现",
            source = "WECHAT",
            channel = "微信支付",
        )
        val bankIncome = capture(
            id = "cmb-income",
            billType = LocalBillType.TYPE_INCOME,
            assetName = "招商银行",
            merchant = "招商银行",
            source = "SMS",
            channel = "招商银行短信",
            status = CaptureStatus.DUPLICATE,
            groupId = transfer.id,
        )
        dao.insert(transfer)
        dao.insert(bankIncome)

        repo.splitMergedTransfer(transfer.id)!!

        val parentAfter = dao.items[transfer.id]!!
        assertEquals(LocalBillType.TYPE_TRANSFER, parentAfter.billType)
        assertEquals("微信支付", parentAfter.channel)
        assertEquals(CaptureStatus.PENDING, dao.items["cmb-income"]?.status)
        assertNull(dao.items["cmb-income"]?.groupId)
    }

    @Test
    fun `single transfer split and type conversions update fields as specified`() = runBlocking {
        val dao = FakePaymentCaptureDao()
        val repo = CaptureRepository(dao)

        val t1 = capture(
            id = "t-split",
            billType = LocalBillType.TYPE_TRANSFER,
            subType = LocalBillType.SUBTYPE_REPAYMENT,
            assetName = "建设银行",
            paymentMethodRaw = "建设银行储蓄卡(3529)",
            toAssetName = "花呗",
            merchant = "还款到花呗",
            note = "11月账单",
            channel = "支付宝",
        )
        dao.insert(t1)

        val (expense, income) = repo.splitSingleTransferToExpenseAndIncome("t-split")!!
        assertNotEquals(expense.id, income.id)
        assertEquals("t-split", expense.id)
        assertEquals(LocalBillType.TYPE_EXPENSE, expense.billType)
        assertEquals(LocalBillType.SUBTYPE_NORMAL, expense.subType)
        assertEquals("建设银行", expense.assetName)
        assertNull(expense.toAssetName)
        assertNull(expense.categoryName)

        assertEquals(CaptureStatus.PENDING, income.status)
        assertEquals(LocalBillType.TYPE_INCOME, income.billType)
        assertEquals(LocalBillType.SUBTYPE_NORMAL, income.subType)
        assertEquals("花呗", income.assetName)
        assertEquals("花呗", income.paymentMethodRaw)
        assertNull(income.toAssetName)
        assertNull(income.sourceTxnId)
        assertEquals(5000L, income.amountCents)
        assertEquals("还款到花呗", income.merchant)
        assertEquals("11月账单", income.note)
        assertEquals("日常账本", income.bookName)
        assertEquals("支付宝", income.channel)
        assertEquals(income, dao.items[income.id])

        // Convert to expense
        val t2 = capture(
            id = "t-exp",
            billType = LocalBillType.TYPE_TRANSFER,
            assetName = "建设银行",
            toAssetName = "招商银行",
        )
        dao.insert(t2)
        val asExpense = repo.convertTransferToExpense("t-exp")!!
        assertEquals(LocalBillType.TYPE_EXPENSE, asExpense.billType)
        assertEquals(LocalBillType.SUBTYPE_NORMAL, asExpense.subType)
        assertEquals("建设银行", asExpense.assetName)
        assertNull(asExpense.toAssetName)

        // Convert to income (uses toAssetName when present, falls back to assetName when blank)
        val t3 = capture(
            id = "t-inc",
            billType = LocalBillType.TYPE_TRANSFER,
            assetName = "建设银行",
            toAssetName = "招商银行",
        )
        dao.insert(t3)
        val asIncome = repo.convertTransferToIncome("t-inc")!!
        assertEquals(LocalBillType.TYPE_INCOME, asIncome.billType)
        assertEquals(LocalBillType.SUBTYPE_NORMAL, asIncome.subType)
        assertEquals("招商银行", asIncome.assetName)
        assertEquals("招商银行", asIncome.paymentMethodRaw)
        assertNull(asIncome.toAssetName)

        val t4 = capture(
            id = "t-inc-fallback",
            billType = LocalBillType.TYPE_TRANSFER,
            assetName = "建设银行",
            toAssetName = null,
        )
        dao.insert(t4)
        val asIncomeFallback = repo.convertTransferToIncome("t-inc-fallback")!!
        assertEquals("建设银行", asIncomeFallback.assetName)
    }
}
