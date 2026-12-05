package com.taostudio.tapaccounting.capture.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import com.taostudio.tapaccounting.capture.contract.CaptureStatus

@Dao
interface PaymentCaptureDao {

    /** 幂等插入：id 已存在时返回 -1，不覆盖已有记录。 */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(capture: PaymentCapture): Long

    @Update
    suspend fun update(capture: PaymentCapture): Int

    @Query("SELECT * FROM payment_captures ORDER BY paidAt DESC, createdAt DESC LIMIT :limit")
    suspend fun listRecent(limit: Int): List<PaymentCapture>

    @Query("SELECT * FROM payment_captures WHERE status IN (:statuses) ORDER BY paidAt DESC, createdAt DESC LIMIT :limit")
    suspend fun listByStatuses(statuses: List<String>, limit: Int): List<PaymentCapture>

    @Query(
        "SELECT * FROM payment_captures WHERE status IN (:statuses) " +
            "ORDER BY paidAt DESC, createdAt DESC LIMIT :limit OFFSET :offset"
    )
    suspend fun listByStatusesPage(
        statuses: List<String>,
        limit: Int,
        offset: Int,
    ): List<PaymentCapture>

    @Query("SELECT * FROM payment_captures WHERE id = :id LIMIT 1")
    suspend fun findById(id: String): PaymentCapture?

    @Query("SELECT * FROM payment_captures WHERE source = :source AND sourceTxnId = :sourceTxnId LIMIT 1")
    suspend fun findBySourceTxn(source: String, sourceTxnId: String): PaymentCapture?

    @Query("SELECT COUNT(*) FROM payment_captures WHERE status IN (:statuses)")
    suspend fun countByStatus(statuses: List<String>): Int

    @Query("UPDATE payment_captures SET status = :status, updatedAt = :updatedAt WHERE id = :id")
    suspend fun updateStatus(id: String, status: String, updatedAt: Long): Int

    @Query("UPDATE payment_captures SET note = :note, updatedAt = :updatedAt WHERE id = :id")
    suspend fun updateNote(id: String, note: String?, updatedAt: Long): Int

    @Query("UPDATE payment_captures SET billType = :billType, subType = :subType, updatedAt = :updatedAt WHERE id = :id")
    suspend fun updateBillTypeAndSubType(id: String, billType: Int?, subType: Int?, updatedAt: Long): Int

    @Query("UPDATE payment_captures SET assetName = :assetName, updatedAt = :updatedAt WHERE id = :id")
    suspend fun updateAssetName(id: String, assetName: String?, updatedAt: Long): Int

    @Query("UPDATE payment_captures SET toAssetName = :toAssetName, updatedAt = :updatedAt WHERE id = :id")
    suspend fun updateToAssetName(id: String, toAssetName: String?, updatedAt: Long): Int

    /** 把待记转账里还没解析的原始转入键（如 OPPO/一加钱包）统一换成真实资产名。 */
    @Query(
        "UPDATE payment_captures SET toAssetName = :newName, updatedAt = :updatedAt " +
            "WHERE toAssetName = :oldName AND status = 'PENDING'"
    )
    suspend fun resolvePendingToAssetName(oldName: String, newName: String, updatedAt: Long): Int

    /** 资产改名后，历史/待记里的转出资产名跟着走。 */
    @Query("UPDATE payment_captures SET assetName = :newName, updatedAt = :updatedAt WHERE assetName = :oldName")
    suspend fun renameAssetName(oldName: String, newName: String, updatedAt: Long): Int

    /** 资产改名后，历史/待记里的转入资产名跟着走。 */
    @Query("UPDATE payment_captures SET toAssetName = :newName, updatedAt = :updatedAt WHERE toAssetName = :oldName")
    suspend fun renameToAssetName(oldName: String, newName: String, updatedAt: Long): Int

    @Query(
        "UPDATE payment_captures SET refundSourceBillId = :billId, needsRefundLink = :needsLink, " +
            "updatedAt = :updatedAt WHERE id = :id"
    )
    suspend fun updateRefundSourceBillId(
        id: String,
        billId: Long?,
        needsLink: Boolean,
        updatedAt: Long,
    ): Int

    @Query(
        "UPDATE payment_captures SET refundSourceBillId = NULL, needsRefundLink = 1, " +
            "updatedAt = :updatedAt WHERE status IN ('PENDING', 'POSSIBLE_DUPLICATE', 'AI_DRAFT') " +
            "AND (subType = 2 OR refundSourceBillId IS NOT NULL)"
    )
    suspend fun resetPendingRefundLinks(updatedAt: Long): Int

    @Query("UPDATE payment_captures SET splitRequested = :splitRequested, updatedAt = :updatedAt WHERE id = :id")
    suspend fun updateSplitRequested(id: String, splitRequested: Boolean, updatedAt: Long): Int

    @Query("UPDATE payment_captures SET bookName = :bookName, updatedAt = :updatedAt WHERE id = :id")
    suspend fun updateBookName(id: String, bookName: String?, updatedAt: Long): Int

    @Query("UPDATE payment_captures SET excludeFromStats = :excludeFromStats, updatedAt = :updatedAt WHERE id = :id")
    suspend fun updateExcludeFromStats(id: String, excludeFromStats: Boolean, updatedAt: Long): Int

    @Query("UPDATE payment_captures SET categoryName = :categoryName, updatedAt = :updatedAt WHERE id = :id")
    suspend fun updateCategoryName(id: String, categoryName: String?, updatedAt: Long): Int

    @Query(
        "UPDATE payment_captures SET note = :note, assetName = :assetName, " +
            "categoryName = :categoryName, updatedAt = :updatedAt WHERE id = :id"
    )
    suspend fun updateDraftFields(
        id: String,
        note: String?,
        assetName: String?,
        categoryName: String?,
        updatedAt: Long,
    ): Int

    @Query(
        """
        SELECT * FROM payment_captures
        WHERE amountCents = :amountCents
          AND paidAt BETWEEN :startTime AND :endTime
          AND status IN (:statuses)
        ORDER BY paidAt ASC, createdAt ASC
        """
    )
    suspend fun findPotentialDuplicates(
        amountCents: Long,
        startTime: Long,
        endTime: Long,
        statuses: List<String>,
    ): List<PaymentCapture>

    @Query("SELECT * FROM payment_captures WHERE groupId = :groupId ORDER BY createdAt ASC")
    suspend fun listMergedChildren(groupId: String): List<PaymentCapture>

    @Query("UPDATE payment_captures SET status = :status, groupId = NULL, updatedAt = :updatedAt WHERE id = :id")
    suspend fun unmerge(id: String, status: String, updatedAt: Long): Int

    @Transaction
    suspend fun mergeManualTransferTransaction(
        syntheticTransfer: PaymentCapture,
        expenseId: String,
        incomeId: String,
        updatedAt: Long,
    ): Boolean {
        val expense = findById(expenseId) ?: return false
        val income = findById(incomeId) ?: return false
        if (expense.status !in CaptureStatus.PENDING_COUNT_STATUSES ||
            income.status !in CaptureStatus.PENDING_COUNT_STATUSES
        ) {
            return false
        }
        if (insert(syntheticTransfer) == -1L) return false
        update(
            expense.copy(
                status = CaptureStatus.DUPLICATE,
                groupId = syntheticTransfer.id,
                updatedAt = updatedAt,
            )
        )
        update(
            income.copy(
                status = CaptureStatus.DUPLICATE,
                groupId = syntheticTransfer.id,
                updatedAt = updatedAt,
            )
        )
        return true
    }

    @Transaction
    suspend fun unmergeAllAndDeleteParentTransaction(
        parentId: String,
        updatedAt: Long,
        extraChildId: String? = null,
    ): Int {
        val restoredIds = listMergedChildren(parentId).mapTo(linkedSetOf()) { it.id }
        if (!extraChildId.isNullOrBlank()) {
            restoredIds.add(extraChildId)
        }
        for (id in restoredIds) {
            unmerge(id, CaptureStatus.PENDING, updatedAt)
        }
        deleteById(parentId)
        return restoredIds.size
    }

    @Transaction
    suspend fun splitAutoMergedTransferTransaction(
        updatedParent: PaymentCapture,
        childIds: List<String>,
        updatedAt: Long,
    ): Int {
        for (childId in childIds) {
            unmerge(childId, CaptureStatus.PENDING, updatedAt)
        }
        update(updatedParent)
        return childIds.size
    }

    @Transaction
    suspend fun splitSingleTransferToExpenseAndIncomeTransaction(
        updatedExpense: PaymentCapture,
        newIncome: PaymentCapture,
    ): Boolean {
        if (update(updatedExpense) <= 0) return false
        if (insert(newIncome) == -1L) return false
        return true
    }

    @Query("DELETE FROM payment_captures WHERE id = :id")
    suspend fun deleteById(id: String): Int

    @Query("DELETE FROM payment_captures WHERE status IN (:statuses) AND paidAt < :cutoff")
    suspend fun deleteByStatusesOlderThan(statuses: List<String>, cutoff: Long): Int

    @Query("DELETE FROM payment_captures WHERE status IN (:statuses)")
    suspend fun deleteByStatuses(statuses: List<String>): Int
}
