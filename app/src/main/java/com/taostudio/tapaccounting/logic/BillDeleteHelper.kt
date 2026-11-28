package com.taostudio.tapaccounting.logic

import androidx.room.withTransaction
import com.taostudio.tapaccounting.TapApplication
import com.taostudio.tapaccounting.Logger
import com.taostudio.tapaccounting.Prefs
import com.taostudio.tapaccounting.data.local.AppDatabase
import com.taostudio.tapaccounting.data.local.entity.Bill
import com.taostudio.tapaccounting.data.local.entity.DeletedBill
import com.taostudio.tapaccounting.data.sync.SharedMutationHooks
import com.taostudio.tapaccounting.widget.ExpenseWidgetUpdater

object BillDeleteHelper {
    private fun logFull(tag: String, message: String) {
        val ctx = runCatching { TapApplication.app() }.getOrNull() ?: return
        if (!Prefs.isDeveloperFullLoggingEnabled(ctx)) return
        Logger.d(ctx, tag, message)
    }

    /** 数据一致性告警：普通日志模式也会保留 */
    private fun logWarn(tag: String, message: String) {
        val ctx = runCatching { TapApplication.app() }.getOrNull() ?: return
        Logger.w(ctx, tag, message)
    }

    private fun notifyWidgetsChanged() {
        val ctx = runCatching { TapApplication.app() }.getOrNull() ?: return
        ExpenseWidgetUpdater.refreshAllDebounced(ctx)
    }

    suspend fun deleteBillAndRevertBalance(db: AppDatabase, bill: Bill) {
        deleteBillAndRevertBalanceInternal(
            db = db,
            bill = bill,
            backfillLinks = true,
            scopeBillIds = null
        )
        notifyWidgetsChanged()
    }

    suspend fun deleteBillsAndRevertBalance(db: AppDatabase, bills: List<Bill>) {
        deleteBillsAndRevertBalanceInternal(db, bills, scopeBillIds = null)
        notifyWidgetsChanged()
    }

    suspend fun deleteBillsAndRevertBalanceScoped(
        db: AppDatabase,
        bills: List<Bill>,
        scopeBillIds: Set<Long>
    ) {
        deleteBillsAndRevertBalanceInternal(
            db = db,
            bills = bills,
            scopeBillIds = scopeBillIds.filter { it > 0L }.toSet()
        )
        notifyWidgetsChanged()
    }

    private suspend fun deleteBillsAndRevertBalanceInternal(
        db: AppDatabase,
        bills: List<Bill>,
        scopeBillIds: Set<Long>?
    ) {
        if (bills.isEmpty()) return
        val uniqueBills = bills.distinctBy {
            if (it.id > 0L) {
                "id:${it.id}"
            } else {
                "tmp:${it.time}:${it.type}:${it.subType}:${it.amount}:${it.accountId}:${it.toAccountId}"
            }
        }
        if (uniqueBills.isEmpty()) return

        db.billDao().backfillAssetLinksByName()
        val latestBills = uniqueBills.map { bill ->
            if (bill.id > 0L) db.billDao().getBillById(bill.id) ?: bill else bill
        }
        latestBills.forEach { SharedMutationHooks.requireOwner(db, it) }
        db.withTransaction {
            latestBills.forEach { bill ->
                deleteBillAndRevertBalanceInternal(
                    db = db,
                    bill = bill,
                    backfillLinks = false,
                    scopeBillIds = scopeBillIds
                )
            }
        }
    }

    private suspend fun deleteBillAndRevertBalanceInternal(
        db: AppDatabase,
        bill: Bill,
        backfillLinks: Boolean,
        scopeBillIds: Set<Long>?
    ) {
        db.withTransaction {
            val billDao = db.billDao()
            val deletedBillDao = db.deletedBillDao()
            if (backfillLinks) {
                billDao.backfillAssetLinksByName()
            }
            // 已被级联删除的账单直接跳过，避免批量删除时二次回滚
            val latestBill = if (bill.id > 0L) {
                billDao.getBillById(bill.id) ?: return@withTransaction
            } else {
                bill
            }
            SharedMutationHooks.requireOwner(db, latestBill)
            SharedMutationHooks.enqueueDelete(db, latestBill)

            // 先保存到 deleted_bills 表
            deletedBillDao.insert(billToDeletedBill(latestBill))

            // 转入理财产生的本金批次与来源账单同生共死，避免删账单后继续虚构收益。
            if (latestBill.id > 0L) {
                db.investmentLotDao().deleteBySourceBillId(latestBill.id)
            }
            InvestmentInterestService.applyEstimateBillLotImpact(
                db = db,
                bill = latestBill,
                restoring = false
            )

            when {
                latestBill.subType == Bill.SUBTYPE_REFUND -> {
                    val sourceId = latestBill.relatedBillId
                    if (sourceId != null) {
                        val original = billDao.getBillById(sourceId)
                        if (original != null) {
                            val baseOriginal = if (original.originalAmount > 0.0) {
                                kotlin.math.max(original.originalAmount, original.amount)
                            } else {
                                original.amount
                            }
                            val restored = (original.amount + latestBill.amount).coerceAtMost(baseOriginal)
                            val savedOriginal = SharedMutationHooks.prepareLocalBill(db, original.copy(amount = restored, originalAmount = baseOriginal))
                            billDao.updateBill(savedOriginal)
                            SharedMutationHooks.enqueueSaved(db, savedOriginal)
                        }
                    }
                    val impacted = BillAssetImpactService.revertBillBalanceImpact(db, latestBill)
                    if (impacted == 0) {
                        logWarn("BILL_GUARD", "（警告）delete_refund 删除账单时资产未变化，billId=${latestBill.id}, asset=${latestBill.accountName}, toAsset=${latestBill.toAccountName}")
                    }
                    billDao.delete(latestBill)
                }

                // 兼容旧平账记录：旧 subtype 的删除逻辑保持原样
                latestBill.subType == Bill.SUBTYPE_BALANCE_ADJUSTMENT ||
                latestBill.subType == Bill.SUBTYPE_BALANCE_ADJUSTMENT_EXCLUDED -> {
                    val impacted = BillAssetImpactService.revertBillBalanceImpact(db, latestBill)
                    if (impacted == 0) {
                        logWarn("BILL_GUARD", "（警告）delete_adjust 删除账单时资产未变化，billId=${latestBill.id}, asset=${latestBill.accountName}, toAsset=${latestBill.toAccountName}")
                    }
                    billDao.delete(latestBill)
                }

                latestBill.type == Bill.TYPE_EXPENSE -> {
                    // P1-2: 删除支出时级联删除全部关联退款，再按全额 original 回滚，避免部分退款残留导致账实不符
                    val refunds = billDao.getRefundBillsBySourceId(latestBill.id)
                    if (refunds.isNotEmpty()) {
                        refunds.forEach { refund ->
                            SharedMutationHooks.requireOwner(db, refund)
                            SharedMutationHooks.enqueueDelete(db, refund)
                            deletedBillDao.insert(billToDeletedBill(refund))
                            val impacted = BillAssetImpactService.revertBillBalanceImpact(db, refund)
                            if (impacted == 0) {
                                logWarn("BILL_GUARD", "（警告）delete_refund_linked 删除关联退款时资产未变化，billId=${refund.id}, asset=${refund.accountName}, toAsset=${refund.toAccountName}")
                            }
                        }
                        billDao.delete(refunds)
                    }
                    val impacted = BillAssetImpactService.revertBillBalanceImpact(db, latestBill)
                    if (impacted == 0) {
                        logWarn("BILL_GUARD", "（警告）delete_expense 删除账单时资产未变化，billId=${latestBill.id}, asset=${latestBill.accountName}, toAsset=${latestBill.toAccountName}")
                    }
                    billDao.delete(latestBill)
                }

                latestBill.type == Bill.TYPE_INCOME -> {
                    val impacted = BillAssetImpactService.revertBillBalanceImpact(db, latestBill)
                    if (impacted == 0) {
                        logWarn("BILL_GUARD", "（警告）delete_income 删除账单时资产未变化，billId=${latestBill.id}, asset=${latestBill.accountName}, toAsset=${latestBill.toAccountName}")
                    }
                    billDao.delete(latestBill)
                }

                latestBill.type == Bill.TYPE_TRANSFER -> {
                    val impacted = BillAssetImpactService.revertBillBalanceImpact(db, latestBill)
                    if (impacted == 0) {
                        logWarn("BILL_GUARD", "（警告）delete_transfer 删除账单时资产未变化，billId=${latestBill.id}, asset=${latestBill.accountName}, toAsset=${latestBill.toAccountName}")
                    }
                    billDao.delete(latestBill)
                }

                else -> billDao.delete(latestBill)
            }
        }
    }
}

/**
 * `Bill` → 回收站行 `DeletedBill` 的唯一映射实现。
 *
 * 抽成顶层纯函数是为了让所有"删除前先入回收站"的调用方（用户删除、共享合并去重等）
 * 走同一套字段拷贝，避免某个删除路径漏字段导致还原后账目不一致，也便于 JVM 单测覆盖。
 */
internal fun billToDeletedBill(bill: Bill, deletedAt: Long = System.currentTimeMillis()): DeletedBill {
    return DeletedBill(
        originalBillId = bill.id,
        type = bill.type,
        subType = bill.subType,
        amount = bill.amount,
        originalAmount = bill.originalAmount,
        currency = bill.currency,
        exchangeRate = bill.exchangeRate,
        categoryId = bill.categoryId,
        accountId = bill.accountId,
        toAccountId = bill.toAccountId,
        categoryName = bill.categoryName,
        accountName = bill.accountName,
        toAccountName = bill.toAccountName,
        time = bill.time,
        remark = bill.remark,
        fee = bill.fee,
        bookName = bill.bookName,
        relatedBillId = bill.relatedBillId,
        excludeFromStats = bill.excludeFromStats,
        deletedAt = deletedAt
    )
}

/** 删除失败时展示给用户的原因（区分"缺汇率"和"越权"，其余归为通用失败）。 */
fun deleteFailureMessage(error: Throwable): String = when (error) {
    is MissingCurrencyRateException -> "删除失败：缺少汇率，请先在「汇率」页更新后重试"
    is IllegalArgumentException -> "只能删除自己创建的共享账单"
    else -> "删除失败，请稍后重试"
}

private fun toastDeleteFailure(error: Throwable) {
    val ctx = runCatching { TapApplication.app() }.getOrNull() ?: return
    com.taostudio.tapaccounting.Utils.toast(ctx, deleteFailureMessage(error))
}

/**
 * [BillDeleteHelper.deleteBillAndRevertBalance] 的安全版：捕获"缺汇率/越权"等业务异常并提示用户，
 * 返回 false 表示删除未完成。**UI 层的 fire-and-forget 协程必须用这个版本**——
 * 直接调用原版时，一旦抛异常会逃进未捕获异常处理器，直接让进程崩溃。
 */
suspend fun deleteBillAndRevertBalanceSafe(db: AppDatabase, bill: Bill): Boolean =
    try {
        BillDeleteHelper.deleteBillAndRevertBalance(db, bill)
        true
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Throwable) {
        toastDeleteFailure(e)
        false
    }

/** [deleteBillAndRevertBalanceSafe] 的批量版本。 */
suspend fun deleteBillsAndRevertBalanceSafe(db: AppDatabase, bills: List<Bill>): Boolean =
    try {
        BillDeleteHelper.deleteBillsAndRevertBalance(db, bills)
        true
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Throwable) {
        toastDeleteFailure(e)
        false
    }
