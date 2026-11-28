package com.taostudio.tapaccounting.data.local.dao

import androidx.room.*
import kotlinx.coroutines.flow.Flow
import com.taostudio.tapaccounting.data.local.entity.Bill

@Dao
interface BillDao {
    data class CategoryExpenseSum(
        val categoryId: Long?,
        val categoryName: String? = null,
        val total: Double
    )

    /** Distinct category name snapshots of bills that currently hold no category id. */
    data class UncategorizedBillName(
        val categoryName: String,
        val type: Int
    )

    @Query(
        "SELECT DISTINCT categoryName, type FROM bills " +
            "WHERE categoryId IS NULL AND categoryName <> ''"
    )
    suspend fun getUncategorizedNameSnapshots(): List<UncategorizedBillName>

    /**
     * Reconnects bills that lost their category id to the category their own name snapshot names.
     * Guarded by the caller to unambiguous (leaf name, type) matches only.
     */
    @Query(
        "UPDATE bills SET categoryId=:categoryId " +
            "WHERE categoryId IS NULL AND categoryName=:categoryName AND type=:type"
    )
    suspend fun relinkCategoryId(categoryName: String, type: Int, categoryId: Long): Int

    /** 历史空分类账单一次性回填到「其他」；只处理收支，不动转账/还款。 */
    @Query(
        "UPDATE bills SET categoryName=:name, categoryId=:categoryId " +
            "WHERE type=:type AND (categoryName IS NULL OR TRIM(categoryName)='')"
    )
    suspend fun backfillEmptyCategory(type: Int, name: String, categoryId: Long): Int

    /** 规则修正“撤销这次自动分类”：把单笔账单落回「其他」。 */
    @Query("UPDATE bills SET categoryName=:name, categoryId=:categoryId WHERE id=:billId")
    suspend fun updateBillCategory(billId: Long, name: String, categoryId: Long): Int

    @Delete
    suspend fun delete(bill: Bill)

    @Delete
    suspend fun delete(bills: List<Bill>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertBill(bill: Bill): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertBills(bills: List<Bill>)

    @Update
    suspend fun updateBill(bill: Bill)

    @Update
    suspend fun updateBills(bills: List<Bill>)

    @Query("SELECT * FROM bills")
    suspend fun getAllBillsList(): List<Bill>

    @Query("SELECT * FROM bills WHERE bookName=:bookName")
    suspend fun getAllByBookName(bookName: String): List<Bill>

    @Query("SELECT * FROM bills WHERE sharedId=:sharedId LIMIT 1")
    suspend fun getBySharedId(sharedId: String): Bill?

    @Query("""
        UPDATE bills SET sharedId=NULL, memberId=NULL, isShared=0, sharedRevision=0,
            sharedDeviceId=NULL, relatedSharedId=NULL WHERE bookName=:bookName AND isShared=1
    """)
    suspend fun clearSharedState(bookName: String)

    /** 退出共享并只保留本机账单：删除其他成员记的账，以及退出后仍带外部归属的离线账单。 */
    @Query("""
        DELETE FROM bills
        WHERE bookName = :bookName
          AND (
              (isShared = 1 AND memberId IS NOT NULL AND memberId != :localMemberId)
              OR (
                  (isShared = 0 OR memberId IS NULL OR memberId != :localMemberId)
                  AND ownerTag IS NOT NULL
                  AND TRIM(ownerTag) != ''
                  AND TRIM(ownerTag) != :localMemberId
              )
          )
    """)
    suspend fun deleteExternalMemberBills(bookName: String, localMemberId: String)

    /** 远端成员换名/获得 profileId 后，同步刷新其历史账单的归属快照。 */
    @Query("""
        UPDATE bills
        SET ownerTag = :ownerTag, ownerName = :ownerName
        WHERE bookName = :bookName AND isShared = 1 AND memberId = :memberId
    """)
    suspend fun updateSharedMemberOwnerMeta(
        bookName: String,
        memberId: String,
        ownerTag: String,
        ownerName: String
    )

    @Query("UPDATE bills SET relatedBillId=:sourceId WHERE relatedSharedId=:sourceSharedId")
    suspend fun linkPendingSharedRefunds(sourceSharedId: String, sourceId: Long)

    @Query("SELECT * FROM bills WHERE time BETWEEN :startTime AND :endTime ORDER BY time DESC")
    fun getBillsBetweenTimes(startTime: Long, endTime: Long): Flow<List<Bill>>

    @Query("SELECT * FROM bills WHERE time BETWEEN :startTime AND :endTime ORDER BY time DESC")
    suspend fun getBillsBetweenTimesList(startTime: Long, endTime: Long): List<Bill>

    @Query("""
        SELECT COALESCE(SUM(
            CASE
                WHEN type = :expenseType AND subType != :refundSubtype THEN amount * exchangeRate
                WHEN subType = :refundSubtype
                     AND relatedBillId IS NULL
                     AND (relatedSharedId IS NULL OR TRIM(relatedSharedId) = '')
                    THEN -amount * exchangeRate
                ELSE 0.0
            END
        ), 0.0) FROM bills
        WHERE time BETWEEN :startTime AND :endTime
          AND (:bookName = '' OR bookName = :bookName)
          AND excludeFromStats = 0
          AND subType != :balanceAdjustmentExcludedSubtype
          AND (
              (type = :expenseType AND subType != :refundSubtype)
              OR (subType = :refundSubtype AND relatedBillId IS NULL
                  AND (relatedSharedId IS NULL OR TRIM(relatedSharedId) = ''))
          )
    """)
    suspend fun sumBudgetExpense(
        startTime: Long,
        endTime: Long,
        bookName: String,
        expenseType: Int = Bill.TYPE_EXPENSE,
        refundSubtype: Int = Bill.SUBTYPE_REFUND,
        balanceAdjustmentExcludedSubtype: Int = Bill.SUBTYPE_BALANCE_ADJUSTMENT_EXCLUDED
    ): Double

    @Query("""
        SELECT COALESCE(SUM(
            CASE
                WHEN type = :expenseType AND subType != :refundSubtype THEN amount * exchangeRate
                WHEN subType = :refundSubtype
                     AND relatedBillId IS NULL
                     AND (relatedSharedId IS NULL OR TRIM(relatedSharedId) = '')
                    THEN -amount * exchangeRate
                ELSE 0.0
            END
        ), 0.0) FROM bills
        WHERE time BETWEEN :startTime AND :endTime
          AND (:bookName = '' OR bookName = :bookName)
          AND excludeFromStats = 0
          AND subType != :balanceAdjustmentExcludedSubtype
          AND (
              (type = :expenseType AND subType != :refundSubtype)
              OR (subType = :refundSubtype AND relatedBillId IS NULL
                  AND (relatedSharedId IS NULL OR TRIM(relatedSharedId) = ''))
          )
          AND (categoryName = :categoryName
               OR categoryName LIKE '% - ' || :categoryName
               OR categoryName = '退款：' || :categoryName
               OR categoryName LIKE '退款：% - ' || :categoryName
               OR categoryName = '退款·' || :categoryName
               OR categoryName LIKE '退款·% - ' || :categoryName)
    """)
    suspend fun sumBudgetExpenseByCategoryName(
        startTime: Long, endTime: Long, bookName: String, categoryName: String,
        expenseType: Int = Bill.TYPE_EXPENSE, refundSubtype: Int = Bill.SUBTYPE_REFUND,
        balanceAdjustmentExcludedSubtype: Int = Bill.SUBTYPE_BALANCE_ADJUSTMENT_EXCLUDED
    ): Double

    @Query("""
        SELECT categoryId AS categoryId, NULL AS categoryName, COALESCE(SUM(
            CASE
                WHEN type = :expenseType AND subType != :refundSubtype THEN amount * exchangeRate
                WHEN subType = :refundSubtype
                     AND relatedBillId IS NULL
                     AND (relatedSharedId IS NULL OR TRIM(relatedSharedId) = '')
                    THEN -amount * exchangeRate
                ELSE 0.0
            END
        ), 0.0) AS total
        FROM bills
        WHERE time BETWEEN :startTime AND :endTime
          AND (:bookName = '' OR bookName = :bookName)
          AND excludeFromStats = 0
          AND subType != :balanceAdjustmentExcludedSubtype
          AND (
              (type = :expenseType AND subType != :refundSubtype)
              OR (subType = :refundSubtype AND relatedBillId IS NULL
                  AND (relatedSharedId IS NULL OR TRIM(relatedSharedId) = ''))
          )
          AND categoryId IN (:categoryIds)
        GROUP BY categoryId
    """)
    suspend fun sumBudgetExpenseByCategories(
        startTime: Long,
        endTime: Long,
        bookName: String,
        categoryIds: List<Long>,
        expenseType: Int = Bill.TYPE_EXPENSE,
        refundSubtype: Int = Bill.SUBTYPE_REFUND,
        balanceAdjustmentExcludedSubtype: Int = Bill.SUBTYPE_BALANCE_ADJUSTMENT_EXCLUDED
    ): List<CategoryExpenseSum>

    @Query("""
        SELECT categoryId AS categoryId, MAX(categoryName) AS categoryName, COALESCE(SUM(
            CASE
                WHEN type = :expenseType AND subType != :refundSubtype THEN amount * exchangeRate
                WHEN subType = :refundSubtype
                     AND relatedBillId IS NULL
                     AND (relatedSharedId IS NULL OR TRIM(relatedSharedId) = '')
                    THEN -amount * exchangeRate
                ELSE 0.0
            END
        ), 0.0) AS total
        FROM bills
        WHERE time BETWEEN :startTime AND :endTime
          AND (:bookName = '' OR bookName = :bookName)
          AND excludeFromStats = 0
          AND subType != :balanceAdjustmentExcludedSubtype
          AND (
              (type = :expenseType AND subType != :refundSubtype)
              OR (subType = :refundSubtype AND relatedBillId IS NULL
                  AND (relatedSharedId IS NULL OR TRIM(relatedSharedId) = ''))
          )
          AND categoryId IS NOT NULL
        GROUP BY categoryId
        ORDER BY total DESC
    """)
    suspend fun sumBudgetExpenseByAllCategories(
        startTime: Long,
        endTime: Long,
        bookName: String,
        expenseType: Int = Bill.TYPE_EXPENSE,
        refundSubtype: Int = Bill.SUBTYPE_REFUND,
        balanceAdjustmentExcludedSubtype: Int = Bill.SUBTYPE_BALANCE_ADJUSTMENT_EXCLUDED
    ): List<CategoryExpenseSum>

    @Query("""
        SELECT * FROM bills
        WHERE bookName IN (:bookNames)
          AND time BETWEEN :startTime AND :endTime
        ORDER BY time DESC
    """)
    fun getBillsByBookNamesBetweenTimes(bookNames: List<String>, startTime: Long, endTime: Long): Flow<List<Bill>>

    @Query("SELECT * FROM bills WHERE accountId = :assetId OR toAccountId = :assetId ORDER BY time DESC")
    fun getBillsByAssetId(assetId: Long): Flow<List<Bill>>

    @Query("""
        SELECT * FROM bills
        WHERE accountId = :assetId
           OR toAccountId = :assetId
           OR (:assetName != '' AND accountName = :assetName)
           OR (:assetName != '' AND toAccountName = :assetName)
        ORDER BY time DESC
    """)
    fun getBillsByAssetIdOrName(assetId: Long, assetName: String): Flow<List<Bill>>

    /** 批量回填：将 accountName 映射到 accountId（兼容旧账单） */
    @Query("""
        UPDATE bills
        SET accountId = (
            SELECT assets.id FROM assets
            WHERE assets.name = bills.accountName
            LIMIT 1
        )
        WHERE accountId IS NULL
          AND accountName IS NOT NULL
          AND accountName != ''
    """)
    suspend fun backfillAccountIdByName()

    /** 批量回填：将 toAccountName 映射到 toAccountId（兼容旧账单） */
    @Query("""
        UPDATE bills
        SET toAccountId = (
            SELECT assets.id FROM assets
            WHERE assets.name = bills.toAccountName
            LIMIT 1
        )
        WHERE toAccountId IS NULL
          AND toAccountName IS NOT NULL
          AND toAccountName != ''
    """)
    suspend fun backfillToAccountIdByName()

    /** 资产改名场景：按旧名称把未绑定 accountId 的账单补绑定到当前资产 */
    @Query("""
        UPDATE bills
        SET accountId = :assetId
        WHERE accountId IS NULL
          AND accountName = :oldName
    """)
    suspend fun bindAccountIdByLegacyName(assetId: Long, oldName: String)

    /** 资产改名场景：按旧名称把未绑定 toAccountId 的账单补绑定到当前资产 */
    @Query("""
        UPDATE bills
        SET toAccountId = :assetId
        WHERE toAccountId IS NULL
          AND toAccountName = :oldName
    """)
    suspend fun bindToAccountIdByLegacyName(assetId: Long, oldName: String)

    /** 同步展示名称：绑定到该资产的账单账户名统一更新为新名称 */
    @Query("UPDATE bills SET accountName = :newName WHERE accountId = :assetId")
    suspend fun syncAccountNameByAssetId(assetId: Long, newName: String)

    /** 同步展示名称：绑定到该资产的转入账户名统一更新为新名称 */
    @Query("UPDATE bills SET toAccountName = :newName WHERE toAccountId = :assetId")
    suspend fun syncToAccountNameByAssetId(assetId: Long, newName: String)

    /**
     * 同步展示名称：把绑定到该分类的账单分类名统一刷成分类树里的当前路径。
     *
     * 退款账单的 categoryName 是「退款：<路径>」，直接整体覆盖会把前缀吃掉（退款在统计里
     * 要靠前缀单独识别），所以这里按前缀还原而不是无脑替换。
     * 回收站里的同分类账单一起刷——它们从回收站还原时是直接写库的，不经过写入漏斗，
     * 只刷 bills 的话，还原出来的账单会带着旧名字复活成统计页上的「幽灵分类」。
     */
    @Transaction
    suspend fun syncCategoryNameByCategoryId(categoryId: Long, newName: String) {
        updateBillCategoryNameByCategoryId(categoryId, newName)
        updateDeletedBillCategoryNameByCategoryId(categoryId, newName)
    }

    @Query("""
        UPDATE bills
        SET categoryName = CASE
            WHEN categoryName LIKE '退款：%' THEN '退款：' || :newName
            WHEN categoryName LIKE '退款·%' THEN '退款·' || :newName
            ELSE :newName
        END
        WHERE categoryId = :categoryId
    """)
    suspend fun updateBillCategoryNameByCategoryId(categoryId: Long, newName: String)

    @Query("""
        UPDATE deleted_bills
        SET categoryName = CASE
            WHEN categoryName LIKE '退款：%' THEN '退款：' || :newName
            WHEN categoryName LIKE '退款·%' THEN '退款·' || :newName
            ELSE :newName
        END
        WHERE categoryId = :categoryId
    """)
    suspend fun updateDeletedBillCategoryNameByCategoryId(categoryId: Long, newName: String)

    /**
     * 同步分类图标：分类换图标后，把该分类下账单的 cateIcon 快照刷成新图标。
     *
     * 图标已打包进 App，展示时会实时按分类解析；刷快照有两个作用：
     * 1. 首页列表监听 bills 表变化后会重绑，改完图标切回来立即生效；
     * 2. 快照是共享账单等场景的展示兜底（见 HomeAdapter），跟着分类走才不会过期。
     */
    @Query("UPDATE bills SET cateIcon = :icon WHERE categoryId = :categoryId")
    suspend fun syncCateIconByCategoryId(categoryId: Long, icon: String)

    /**
     * 同步展示名称：无外键但分类名匹配旧叶子名的账单也一并更新。
     *
     * 除了「自己改名」（旧叶子在路径末尾），还要覆盖「祖先改名」——一级分类改名后，
     * 其子分类下那些没有 categoryId 的历史账单存的是 "OldParent - Child"，旧叶子出现在
     * 路径开头。所以要按位置精确替换：整串相等、开头、末尾三种形态各处理一次。
     *
     * 这里**不能**用 REPLACE(categoryName, :oldLeaf, :newLeaf)：它是全局替换，分类名互为子串时
     * 会误伤——「餐 - 三餐」在「餐」改名后会变成「新餐 - 三新餐」。
     *
     * 同时刷 `deleted_bills`：回收站里的账单名字也是同一份快照，不跟着改就会在还原后显示旧名。
     */
    @Transaction
    suspend fun syncCategoryNameByOldName(oldLeaf: String, newLeaf: String) {
        updateBillCategoryNameByOldName(oldLeaf, newLeaf)
        updateDeletedBillCategoryNameByOldName(oldLeaf, newLeaf)
    }

    @Query("""
        UPDATE bills
        SET categoryName = CASE
            WHEN categoryName = '退款：' || :oldLeaf
                THEN '退款：' || :newLeaf
            WHEN categoryName LIKE '退款：' || :oldLeaf || ' - %'
                THEN '退款：' || :newLeaf || SUBSTR(categoryName, LENGTH('退款：' || :oldLeaf) + 1)
            WHEN categoryName LIKE '退款：% - ' || :oldLeaf
                THEN SUBSTR(categoryName, 1, LENGTH(categoryName) - LENGTH(:oldLeaf)) || :newLeaf
            WHEN categoryName = :oldLeaf
                THEN :newLeaf
            WHEN categoryName LIKE :oldLeaf || ' - %'
                THEN :newLeaf || SUBSTR(categoryName, LENGTH(:oldLeaf) + 1)
            ELSE SUBSTR(categoryName, 1, LENGTH(categoryName) - LENGTH(:oldLeaf)) || :newLeaf
        END
        WHERE categoryId IS NULL
          AND (
              categoryName = :oldLeaf
              OR categoryName LIKE '% - ' || :oldLeaf
              OR categoryName LIKE :oldLeaf || ' - %'
              OR categoryName = '退款：' || :oldLeaf
              OR categoryName LIKE '退款：% - ' || :oldLeaf
              OR categoryName LIKE '退款：' || :oldLeaf || ' - %'
          )
    """)
    suspend fun updateBillCategoryNameByOldName(oldLeaf: String, newLeaf: String)

    @Query("""
        UPDATE deleted_bills
        SET categoryName = CASE
            WHEN categoryName = '退款：' || :oldLeaf
                THEN '退款：' || :newLeaf
            WHEN categoryName LIKE '退款：' || :oldLeaf || ' - %'
                THEN '退款：' || :newLeaf || SUBSTR(categoryName, LENGTH('退款：' || :oldLeaf) + 1)
            WHEN categoryName LIKE '退款：% - ' || :oldLeaf
                THEN SUBSTR(categoryName, 1, LENGTH(categoryName) - LENGTH(:oldLeaf)) || :newLeaf
            WHEN categoryName = :oldLeaf
                THEN :newLeaf
            WHEN categoryName LIKE :oldLeaf || ' - %'
                THEN :newLeaf || SUBSTR(categoryName, LENGTH(:oldLeaf) + 1)
            ELSE SUBSTR(categoryName, 1, LENGTH(categoryName) - LENGTH(:oldLeaf)) || :newLeaf
        END
        WHERE categoryId IS NULL
          AND (
              categoryName = :oldLeaf
              OR categoryName LIKE '% - ' || :oldLeaf
              OR categoryName LIKE :oldLeaf || ' - %'
              OR categoryName = '退款：' || :oldLeaf
              OR categoryName LIKE '退款：% - ' || :oldLeaf
              OR categoryName LIKE '退款：' || :oldLeaf || ' - %'
          )
    """)
    suspend fun updateDeletedBillCategoryNameByOldName(oldLeaf: String, newLeaf: String)

    @Transaction
    suspend fun backfillAssetLinksByName() {
        backfillAccountIdByName()
        backfillToAccountIdByName()
    }

    @Query("SELECT * FROM bills WHERE isSynced = 0")
    suspend fun getUnsyncedBills(): List<Bill>

    @Query("UPDATE bills SET isSynced = 1 WHERE id IN (:billIds)")
    suspend fun markAsSynced(billIds: List<Long>)
    
    @Query("SELECT * FROM bills WHERE id = :id LIMIT 1")
    suspend fun getBillById(id: Long): Bill?

    @Query("SELECT * FROM bills WHERE id IN (:ids)")
    suspend fun getBillsByIds(ids: List<Long>): List<Bill>

    @Query("SELECT * FROM bills WHERE relatedBillId = :sourceBillId AND subType = :refundSubtype ORDER BY time DESC")
    suspend fun getRefundBillsBySourceId(sourceBillId: Long, refundSubtype: Int = Bill.SUBTYPE_REFUND): List<Bill>

    @Query("""
        SELECT * FROM bills
        WHERE type = :expenseType
          AND subType != :refundSubtype
          AND bookName = :bookName
          AND categoryName = :categoryName
          AND amount + 0.000001 >= :refundAmount
          AND time <= :refundTime
        ORDER BY
          CASE WHEN ABS(amount - :refundAmount) <= 0.01 THEN 0 ELSE 1 END,
          time DESC,
          CASE WHEN accountName = :refundAccountName THEN 0 ELSE 1 END,
          ABS(amount - :refundAmount) ASC,
          id DESC
        LIMIT 1
    """)
    suspend fun findLikelyRefundSourceBill(
        bookName: String,
        categoryName: String,
        refundAmount: Double,
        refundAccountName: String,
        refundTime: Long,
        expenseType: Int = Bill.TYPE_EXPENSE,
        refundSubtype: Int = Bill.SUBTYPE_REFUND
    ): Bill?

    @Query("SELECT COALESCE(SUM(amount), 0.0) FROM bills WHERE relatedBillId = :sourceBillId AND subType = :refundSubtype")
    suspend fun getRefundTotalBySourceId(sourceBillId: Long, refundSubtype: Int = Bill.SUBTYPE_REFUND): Double

    @Query("SELECT DISTINCT bookName FROM bills ORDER BY bookName ASC")
    suspend fun getAllBookNames(): List<String>

    @Query("SELECT * FROM bills WHERE bookName IN (:bookNames)")
    suspend fun getBillsByBookNamesList(bookNames: List<String>): List<Bill>

    @Query("SELECT COUNT(*) FROM bills WHERE bookName = :bookName")
    suspend fun countBillsByBookName(bookName: String): Int

    @Query("UPDATE bills SET bookName = :newBookName WHERE bookName = :oldBookName")
    suspend fun renameBookName(oldBookName: String, newBookName: String)

    /** 批量将指定 id 的账单移动到新账本 */
    @Query("UPDATE bills SET bookName = :newBookName WHERE id IN (:ids)")
    suspend fun moveBillsToBook(ids: List<Long>, newBookName: String)

    /** 查询与某资产相关的所有账单（用于删除资产前统计/处理） */
    @Query("SELECT * FROM bills WHERE accountId = :assetId OR toAccountId = :assetId")
    suspend fun getBillsByAssetIdList(assetId: Long): List<Bill>

    @Query("""
        SELECT * FROM bills
        WHERE accountId = :assetId
           OR toAccountId = :assetId
           OR (:assetName != '' AND accountName = :assetName)
           OR (:assetName != '' AND toAccountName = :assetName)
        ORDER BY time DESC, id DESC
    """)
    suspend fun getBillsByAssetIdOrNameList(assetId: Long, assetName: String): List<Bill>

    @Query("""
        SELECT * FROM bills
        WHERE accountId = :assetId
           OR toAccountId = :assetId
           OR (:assetName != '' AND accountName = :assetName)
           OR (:assetName != '' AND toAccountName = :assetName)
        ORDER BY time DESC, id DESC
        LIMIT :limit
    """)
    suspend fun getBillsByAssetIdOrNameListLimited(assetId: Long, assetName: String, limit: Int): List<Bill>

    /** 查询某分类下的所有账单 */
    @Query("SELECT * FROM bills WHERE categoryId = :categoryId")
    suspend fun getBillsByCategoryIdList(categoryId: Long): List<Bill>

    @Query("SELECT id FROM bills WHERE categoryId = :categoryId")
    suspend fun getBillIdsByCategoryIdList(categoryId: Long): List<Long>

    @Query("""
        SELECT * FROM bills
        WHERE categoryId IS NULL
          AND (
              categoryName = :name
              OR categoryName LIKE '% - ' || :name
              OR categoryName = '退款：' || :name
              OR categoryName LIKE '退款：% - ' || :name
          )
    """)
    suspend fun getBillsByCategoryNameList(name: String): List<Bill>

    @Query("""
        SELECT id FROM bills
        WHERE categoryId IS NULL
          AND (
              categoryName = :name
              OR categoryName LIKE '% - ' || :name
              OR categoryName = '退款：' || :name
              OR categoryName LIKE '退款：% - ' || :name
          )
    """)
    suspend fun getBillIdsByCategoryNameList(name: String): List<Long>

    /** 将转账/还款类账单中该资产的 accountId 置 null（解除关联，不删除账单） */
    @Query("UPDATE bills SET accountId = NULL WHERE accountId = :assetId")
    suspend fun clearAccountId(assetId: Long)

    /** 将转账/还款类账单中该资产的 toAccountId 置 null（解除关联，不删除账单） */
    @Query("UPDATE bills SET toAccountId = NULL WHERE toAccountId = :assetId")
    suspend fun clearToAccountId(assetId: Long)

    /** 删除资产后，为原账户名添加删除标记，避免未来同名资产被自动回填绑定。 */
    @Query(
        """
        UPDATE bills
        SET accountName = :deletedLabel
        WHERE accountId IS NULL
          AND accountName = :oldName
        """
    )
    suspend fun markDeletedAccountName(oldName: String, deletedLabel: String)

    /** 删除资产后，为转入账户名添加删除标记，避免未来同名资产被自动回填绑定。 */
    @Query(
        """
        UPDATE bills
        SET toAccountName = :deletedLabel
        WHERE toAccountId IS NULL
          AND toAccountName = :oldName
        """
    )
    suspend fun markDeletedToAccountName(oldName: String, deletedLabel: String)

    /** 统计某分类下的账单数量 */
    @Query("SELECT COUNT(*) FROM bills WHERE categoryId = :categoryId")
    suspend fun countBillsByCategoryId(categoryId: Long): Int

    /** 将某分类下所有账单的 categoryId 迁移到新分类 */
    @Query("UPDATE bills SET categoryId = :newCategoryId WHERE categoryId = :oldCategoryId")
    suspend fun migrateCategoryId(oldCategoryId: Long, newCategoryId: Long)

    /** 将某分类下所有账单的 categoryId 置 null */
    @Query("UPDATE bills SET categoryId = NULL WHERE categoryId = :categoryId")
    suspend fun clearCategoryId(categoryId: Long)

    /**
     * 统计 categoryName 精确匹配或以 "% - name" 结尾的账单数量
     * 用于补充统计 categoryId 为 null 但 categoryName 仍关联的旧账单
     */
    @Query("""
        SELECT COUNT(*) FROM bills
        WHERE categoryName = :name
           OR categoryName LIKE '% - ' || :name
           OR categoryName = '退款：' || :name
           OR categoryName LIKE '退款：% - ' || :name
    """)
    suspend fun countBillsByCategoryName(name: String): Int

    /**
     * 将 categoryName 精确匹配或以 "% - name" 结尾的账单 categoryId 迁移到新分类
     */
    @Query("""
        UPDATE bills
        SET categoryId = :newCategoryId
        WHERE categoryId IS NULL
          AND (
              categoryName = :name
              OR categoryName LIKE '% - ' || :name
              OR categoryName = '退款：' || :name
              OR categoryName LIKE '退款：% - ' || :name
          )
    """)
    suspend fun migrateCategoryByName(name: String, newCategoryId: Long)

    /**
     * 清除已删除分类关联的账单 categoryName（categoryId 已被外键 SET NULL，此处清理残留名称）
     */
    @Query("""
        UPDATE bills
        SET categoryName = '', cateIcon = NULL
        WHERE categoryId IS NULL
          AND (
              categoryName = :name
              OR categoryName LIKE '% - ' || :name
              OR categoryName LIKE :name || ' - %'
              OR categoryName = '退款：' || :name
              OR categoryName LIKE '退款：% - ' || :name
              OR categoryName LIKE '退款：' || :name || ' - %'
          )
    """)
    suspend fun clearCategoryByName(name: String)

    @Query("DELETE FROM bills")
    suspend fun deleteAll()

    @Query("DELETE FROM bills WHERE isShared = 0 AND bookName NOT IN (:excludedBookNames)")
    suspend fun deleteNonSharedExcludingBooks(excludedBookNames: List<String>)

    /**
     * 去重查询：判断是否存在相同账单（时间+金额+类型+账户名）
     * 用于合并恢复时跳过重复账单
     */
    @Query("""
        SELECT COUNT(*) FROM bills
        WHERE time = :time
          AND ABS(amount - :amount) < 0.001
          AND type = :type
          AND accountName = :accountName
        LIMIT 1
    """)
    suspend fun countDuplicateBills(time: Long, amount: Double, type: Int, accountName: String): Int

    @Query("DELETE FROM bills WHERE time BETWEEN :startTime AND :endTime")
    suspend fun deleteBillsBetweenTimes(startTime: Long, endTime: Long)

    @Query("DELETE FROM bills WHERE bookName = :bookName AND time BETWEEN :startTime AND :endTime")
    suspend fun deleteBillsByBookNameBetweenTimes(bookName: String, startTime: Long, endTime: Long)

    @Query("SELECT COUNT(*) FROM bills WHERE time BETWEEN :startTime AND :endTime")
    suspend fun countBillsBetweenTimes(startTime: Long, endTime: Long): Int

    @Query("SELECT COUNT(*) FROM bills WHERE bookName = :bookName AND time BETWEEN :startTime AND :endTime")
    suspend fun countBillsByBookNameBetweenTimes(bookName: String, startTime: Long, endTime: Long): Int

    @Query("SELECT COALESCE(SUM(amount), 0.0) FROM bills WHERE time BETWEEN :startTime AND :endTime")
    suspend fun sumAmountBetweenTimes(startTime: Long, endTime: Long): Double

    @Query("SELECT COALESCE(SUM(amount), 0.0) FROM bills WHERE bookName = :bookName AND time BETWEEN :startTime AND :endTime")
    suspend fun sumAmountByBookNameBetweenTimes(bookName: String, startTime: Long, endTime: Long): Double

    /** 更新单条账单的不计入统计状态 */
    @Query("UPDATE bills SET excludeFromStats = :exclude WHERE id = :billId")
    suspend fun updateExcludeStats(billId: Long, exclude: Boolean)

    /** 批量更新账单的不计入统计状态 */
    @Query("UPDATE bills SET excludeFromStats = :exclude WHERE id IN (:billIds)")
    suspend fun updateExcludeStatsForBills(billIds: List<Long>, exclude: Boolean)

    /** 删除指定账本下的所有账单 */
    @Query("DELETE FROM bills WHERE bookName = :bookName")
    suspend fun deleteAllByBookName(bookName: String)

    @Query("""
        SELECT * FROM bills
        WHERE type = :expenseType
          AND subType != :refundSubtype
        ORDER BY time DESC
        LIMIT :limit
    """)
    suspend fun getRecentExpenseBills(
        limit: Int,
        expenseType: Int = Bill.TYPE_EXPENSE,
        refundSubtype: Int = Bill.SUBTYPE_REFUND
    ): List<Bill>

    /**
     * 退款来源候选分页查询：全部账本、支出（非退款）、时间倒序。
     *
     * - [afterTime] 为调用方传入的窗口下限；传 0 表示不限时（利用已有 `>= :afterTime` 查全历史），
     *   搜索时传 0，默认列表传近 180 天；
     * - [keyword] 非空时按分类名/备注模糊匹配（调用方负责转义 LIKE 通配符）；
     * - 共享账单仅保留自己创建的（memberId 在 shared_ledger.localMemberId 中），避免选到退不了的账单；
     * - ORDER BY 对历史秒级时间戳统一 ×1000 后再排序，与展示层的归一化保持一致，避免翻页乱序。
     */
    /**
     * 退款来源候选分页查询（纯文本版）：只按分类名/备注模糊匹配。
     *
     * `PRINTF('%.2f', amount)` / `CAST(amount AS TEXT)` 会对全表逐行做格式化，
     * 纯文本关键词（如「餐饮」「星巴克」）走它毫无意义；只有当关键词含数字/小数点
     * 时才走 [getRefundCandidateBillsPageWithAmount]（路由见
     * [com.taostudio.tapaccounting.logic.BillSearchQueryRouter]）。
     * 两条查询除金额谓词外完全一致，分页语义不变。
     */
    @Query("""
        SELECT * FROM bills
        WHERE type = :expenseType
          AND subType != :refundSubtype
          AND amount > 0.0
          AND (CASE WHEN time BETWEEN 1 AND 9999999999 THEN time * 1000 ELSE time END) >= :afterTime
          AND (isShared = 0 OR memberId IS NULL OR memberId = '' OR memberId IN (SELECT localMemberId FROM shared_ledger))
          AND (:keyword = '' OR categoryName LIKE '%' || :keyword || '%' ESCAPE '\'
               OR remark LIKE '%' || :keyword || '%' ESCAPE '\')
        ORDER BY (CASE WHEN time BETWEEN 1 AND 9999999999 THEN time * 1000 ELSE time END) DESC, id DESC
        LIMIT :limit OFFSET :offset
    """)
    suspend fun getRefundCandidateBillsPage(
        keyword: String,
        afterTime: Long,
        limit: Int,
        offset: Int,
        expenseType: Int = Bill.TYPE_EXPENSE,
        refundSubtype: Int = Bill.SUBTYPE_REFUND
    ): List<Bill>

    /**
     * 退款来源候选分页查询（含金额版）：关键词含数字/小数点时使用，额外匹配
     * `PRINTF('%.2f', amount)` 与 `CAST(amount AS TEXT)`。
     */
    @Query("""
        SELECT * FROM bills
        WHERE type = :expenseType
          AND subType != :refundSubtype
          AND amount > 0.0
          AND (CASE WHEN time BETWEEN 1 AND 9999999999 THEN time * 1000 ELSE time END) >= :afterTime
          AND (isShared = 0 OR memberId IS NULL OR memberId = '' OR memberId IN (SELECT localMemberId FROM shared_ledger))
          AND (:keyword = '' OR categoryName LIKE '%' || :keyword || '%' ESCAPE '\'
               OR remark LIKE '%' || :keyword || '%' ESCAPE '\'
               OR PRINTF('%.2f', amount) LIKE '%' || :keyword || '%' ESCAPE '\'
               OR CAST(amount AS TEXT) LIKE '%' || :keyword || '%' ESCAPE '\')
        ORDER BY (CASE WHEN time BETWEEN 1 AND 9999999999 THEN time * 1000 ELSE time END) DESC, id DESC
        LIMIT :limit OFFSET :offset
    """)
    suspend fun getRefundCandidateBillsPageWithAmount(
        keyword: String,
        afterTime: Long,
        limit: Int,
        offset: Int,
        expenseType: Int = Bill.TYPE_EXPENSE,
        refundSubtype: Int = Bill.SUBTYPE_REFUND
    ): List<Bill>
}
