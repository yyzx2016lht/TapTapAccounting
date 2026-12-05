package com.taostudio.tapaccounting.capture.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.taostudio.tapaccounting.ImagePickerActivity
import com.taostudio.tapaccounting.ui.common.BillUndoController
import com.taostudio.tapaccounting.capture.CaptureApp
import com.taostudio.tapaccounting.capture.CaptureInboxEvents
import com.taostudio.tapaccounting.capture.bridge.CaptureBridgeClient
import com.taostudio.tapaccounting.capture.bridge.CaptureNoteClassifier
import com.taostudio.tapaccounting.capture.bridge.CaptureReconciler
import com.taostudio.tapaccounting.capture.bridge.RuleLearningManager
import com.taostudio.tapaccounting.capture.contract.AccountingContext
import com.taostudio.tapaccounting.capture.contract.CaptureContract
import com.taostudio.tapaccounting.capture.contract.CapturePayload
import com.taostudio.tapaccounting.capture.contract.CaptureSource
import com.taostudio.tapaccounting.capture.contract.CaptureSources
import com.taostudio.tapaccounting.capture.contract.CaptureStatus
import com.taostudio.tapaccounting.capture.contract.ImportBill
import com.taostudio.tapaccounting.capture.contract.ImportItemStatus
import com.taostudio.tapaccounting.capture.contract.LocalBillType
import com.taostudio.tapaccounting.capture.data.AssetMappingRule
import com.taostudio.tapaccounting.capture.data.CaptureMerchant
import com.taostudio.tapaccounting.capture.data.CapturePrefs
import com.taostudio.tapaccounting.capture.data.CaptureRepository
import com.taostudio.tapaccounting.capture.data.CaptureTypeRules
import com.taostudio.tapaccounting.capture.data.CategorySource
import com.taostudio.tapaccounting.capture.data.PaymentCapture
import com.taostudio.tapaccounting.capture.data.RuleBundleCodec
import com.taostudio.tapaccounting.data.local.AppDatabase
import com.taostudio.tapaccounting.data.local.entity.AccountingRule
import com.taostudio.tapaccounting.data.local.entity.Bill
import com.taostudio.tapaccounting.Prefs
import com.taostudio.tapaccounting.R
import com.taostudio.tapaccounting.Utils
import com.taostudio.tapaccounting.ui.dialog.OverlayDialogs
import com.taostudio.tapaccounting.capture.data.RuleBundleStore
import com.taostudio.tapaccounting.capture.notify.CaptureBubbleManager
import com.taostudio.tapaccounting.capture.notify.CaptureNotifier
import com.taostudio.tapaccounting.capture.parse.AutoAccountingRuleEngine
import com.taostudio.tapaccounting.capture.parse.CaptureRuleMatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * 待记页共享选择器（自 [PendingListActivity] 原样抽出）：
 * 账本、资产、分类、退款原账单、转入账户，以及转账/还款确认面板。
 * 只负责弹窗与回写，不改变任何入账判定。
 */

/**
 * 待记入账/展示用的账本。
 *
 * 还款优先默认账本（用户正在看别的账本也一样），其他类型跟当前选中；
 * 用户手动改过 [PaymentCapture.bookName] 时两种都优先用用户的选择。
 */
internal fun PendingListActivity.resolveCaptureBook(
    item: PaymentCapture,
    ctx: com.taostudio.tapaccounting.capture.contract.AccountingContext? =
        latestSnapshot?.accountingContext,
): String = com.taostudio.tapaccounting.BookAccountManager.resolveImportBook(
    this,
    item.bookName,
    ctx?.books?.map { it.name },
    preferDefaultBook = CaptureTypeRules.isRepayment(item.billType, item.subType),
)

internal fun PendingListActivity.showBookPicker(
    item: PaymentCapture,
    ctx: AccountingContext?,
    onResult: ((String) -> Unit)? = null,
) {
    val self = this
    val latestItem = resolveLatestPendingItem(item)
    val bookNames = ctx?.books?.map { it.name }?.filter { it.isNotBlank() }.orEmpty()
    val availableBooks = (if (bookNames.isNotEmpty()) bookNames
    else com.taostudio.tapaccounting.BookAccountManager.getBookAccounts(this))
        .filter { it != com.taostudio.tapaccounting.BookAccountManager.ALL_BOOK }
    val currentBook = resolveCaptureBook(latestItem, ctx)

    OverlayDialogs.showBookPickerDialog(
        ctx = this,
        books = availableBooks,
        currentBook = currentBook,
    ) { chosenBook ->
        updatePendingBook(latestItem.id, chosenBook)
        onResult?.invoke(chosenBook)
        scope.launch {
            withContext(Dispatchers.IO) {
                CaptureApp.from(self).repository
                    .updateBookName(latestItem.id, chosenBook)
            }
        }
    }
}

internal fun PendingListActivity.showAssetPicker(
    item: PaymentCapture,
    ctx: AccountingContext? = null,
    onPicked: ((String) -> Unit)? = null,
) {
    val self = this
    val latestItem = resolveLatestPendingItem(item)
    val rawChannel = latestItem.paymentMethodRaw?.trim().orEmpty()
    OverlayDialogs.showGridAssetPicker(
        ctx = this,
        currentSelectionText = latestItem.assetName.orEmpty(),
        title = "选择对应账户资产",
        allowClear = true,
    ) { chosenAsset ->
        scope.launch {
            val freshItem = resolveLatestPendingItem(latestItem)
            withContext(Dispatchers.IO) {
                CaptureApp.from(self).repository.updateDraft(
                    context = self,
                    id = freshItem.id,
                    note = freshItem.note,
                    assetName = chosenAsset,
                    categoryName = freshItem.categoryName,
                    rememberAssetMapping = rawChannel.isNotEmpty() && chosenAsset.isNotBlank(),
                )
            }
            updatePendingAsset(
                itemId = freshItem.id,
                assetName = chosenAsset,
                rawChannel = rawChannel,
                isRefund = CaptureTypeRules.isRefundLike(freshItem.subType, freshItem.needsRefundLink),
            )
            applyPendingAssetUpdate(freshItem.id, chosenAsset.takeIf { it.isNotBlank() })
            onPicked?.invoke(chosenAsset)
        }
    }
}

internal fun PendingListActivity.showCategoryPicker(
    item: PaymentCapture,
    ctx: AccountingContext? = null,
    title: String = "选择账单分类",
    onResult: ((String?) -> Unit)? = null,
) {
    val self = this
    val latestItem = resolveLatestPendingItem(item)
    val isIncome = latestItem.billType == LocalBillType.TYPE_INCOME
    val isRefund = latestItem.subType == LocalBillType.SUBTYPE_REFUND || latestItem.needsRefundLink
    val pickerType = if (isIncome || isRefund) Prefs.TYPE_INCOME else Prefs.TYPE_EXPENSE
    val allowClear = latestItem.status != CaptureStatus.RECORDED && onResult == null

    OverlayDialogs.showGridCategoryPicker(
        ctx = this,
        currentSelectionText = latestItem.categoryName.orEmpty(),
        type = pickerType,
        allowClear = allowClear,
        title = title,
        onCancel = { onResult?.invoke(null) },
    ) { chosenCat ->
        val cleanCat = chosenCat.trim().takeIf { it.isNotEmpty() }
        val cleanSource = if (cleanCat != null) CategorySource.MANUAL else null
        if (onResult == null) {
            scope.launch {
                val freshItem = resolveLatestPendingItem(latestItem)
                withContext(Dispatchers.IO) {
                    CaptureApp.from(self).repository.updateDraft(
                        context = self,
                        id = freshItem.id,
                        note = freshItem.note,
                        assetName = freshItem.assetName,
                        categoryName = cleanCat,
                        categorySource = CategorySource.MANUAL,
                    )
                }
                updatePendingCategory(freshItem.id, cleanCat, cleanSource)
            }
        } else {
            scope.launch {
                val freshItem = resolveLatestPendingItem(latestItem)
                val updated = runCatching {
                    withContext(Dispatchers.IO) {
                        CaptureApp.from(self).repository.updateDraft(
                            context = self,
                            id = freshItem.id,
                            note = freshItem.note,
                            assetName = freshItem.assetName,
                            categoryName = cleanCat,
                            categorySource = CategorySource.MANUAL,
                        )
                    }
                }.getOrNull()
                if (updated == null) {
                    toast("保存分类失败")
                } else {
                    updatePendingCategory(freshItem.id, cleanCat, cleanSource)
                }
                onResult.invoke(if (updated != null) cleanCat else null)
            }
        }
    }
}

internal fun PendingListActivity.showRefundSourcePicker(item: PaymentCapture) {
    val self = this
    // 全账本近 180 天选择器；选中后账本跟随原支出账单，用户可在账本 chip 再改。
    val alreadyLinked = (item.refundSourceBillId ?: 0L) > 0L
    val currentBook = item.bookName?.takeIf { it.isNotBlank() }.orEmpty()
    OverlayDialogs.showRefundBillPickerDialog(
        ctx = this,
        afterTimeMillis = System.currentTimeMillis() - 180L * 24 * 60 * 60 * 1000,
        showUnlink = alreadyLinked,
        onConfirm = { bill ->
            scope.launch {
                val targetBook = com.taostudio.tapaccounting.BookAccountManager.resolveWritableBook(
                    self, bill.bookName
                )
                withContext(Dispatchers.IO) {
                    val repo = CaptureApp.from(self).repository
                    if (item.subType != LocalBillType.SUBTYPE_REFUND && !item.needsRefundLink) {
                        repo.markAsRefund(item.id, bill, targetBook)
                    } else {
                        repo.updateRefundSourceBillId(item.id, bill.id)
                        repo.updateBookName(item.id, targetBook)
                    }
                }
                if (targetBook != currentBook) {
                    toast(getString(R.string.refund_book_switched_fmt, targetBook))
                }
                toast("已关联：${bill.categoryName.ifBlank { "支出" }}")
                load()
            }
        },
        onUnlink = {
            scope.launch {
                withContext(Dispatchers.IO) {
                    CaptureApp.from(self).repository
                        .unlinkRefundSource(item.id)
                }
                toast("已取消关联")
                load()
            }
        },
    )
}

internal fun PendingListActivity.showToAssetPicker(
    item: PaymentCapture,
    onPicked: ((String) -> Unit)? = null,
) {
    val self = this
    val latestItem = resolveLatestPendingItem(item)
    OverlayDialogs.showGridAssetPicker(
        ctx = this,
        currentSelectionText = latestItem.toAssetName.orEmpty(),
        title = "选择转入账户",
        allowClear = true,
    ) { chosenAsset ->
        scope.launch {
            val freshItem = resolveLatestPendingItem(latestItem)
            val correction = resolveTransferCorrection(freshItem, chosenAsset)
            val cleanToAsset = chosenAsset.takeIf { it.isNotBlank() }
            withContext(Dispatchers.IO) {
                val repository = CaptureApp.from(self).repository
                if (chosenAsset.isNotBlank()) {
                    repository.rememberToAssetMapping(self, freshItem.toAssetName, chosenAsset)
                }
                repository.updateToAssetName(freshItem.id, chosenAsset)
                if (correction != null) {
                    repository.updateBillTypeAndSubType(freshItem.id, correction.first, correction.second)
                }
            }
            latestSnapshot?.let { snapshot ->
                val updatedItems = snapshot.pendingItems.map { pending ->
                    if (pending.id == freshItem.id) {
                        if (correction != null) {
                            pending.copy(
                                billType = correction.first,
                                subType = correction.second,
                                toAssetName = cleanToAsset,
                            )
                        } else {
                            pending.copy(toAssetName = cleanToAsset)
                        }
                    } else {
                        pending
                    }
                }
                latestSnapshot = snapshot.copy(pendingItems = updatedItems)
            }
            if (correction != null) {
                toast(if (correction.second == LocalBillType.SUBTYPE_REPAYMENT) "已按还款处理" else "已按转账处理")
            } else {
                toast(if (chosenAsset.isBlank()) "已清除转入账户" else "转入账户：$chosenAsset")
            }
            if (onPicked != null) onPicked(chosenAsset) else load()
        }
    }
}

/**
 * 按转入资产的 `assetCategory` 决定转账/还款（返回 `(billType, subType)`）。
 * ctx 为 null 或资产查不到时返回 null（不猜，保持原样）。
 */
internal fun PendingListActivity.resolveTransferCorrection(item: PaymentCapture, chosenAsset: String): Pair<Int, Int>? {
    if (chosenAsset.isBlank()) return null
    if (!CaptureTypeRules.isTransferLike(item.billType, item.subType)) return null
    val assets = latestSnapshot?.accountingContext?.assets ?: return null
    val target = assets.firstOrNull { it.name.trim() == chosenAsset.trim() } ?: return null
    val mapped = if (target.assetCategory == "CREDIT_CARD") {
        LocalBillType.TYPE_TRANSFER to LocalBillType.SUBTYPE_REPAYMENT
    } else {
        LocalBillType.TYPE_TRANSFER to LocalBillType.SUBTYPE_NORMAL
    }
    return if (item.billType == mapped.first && item.subType == mapped.second) null else mapped
}

/**
 * 转账确认面板统一入口：选转入账户回来重新弹面板核对，不直接入账。
 * 面板 ID 以 updated 为准，保证待记卡和其他入口看到同一个转入值。
 */
internal fun PendingListActivity.showTransferConfirmSheet(
    item: PaymentCapture,
    asNormalIncome: Boolean = false,
    skipDuplicateConfirm: Boolean = false,
    skipInvestmentConfirm: Boolean = false,
) {
    TransferConfirmSheet.show(
        context = this,
        item = item,
        onConfirm = {
            directImport(
                item,
                asNormalIncome = asNormalIncome,
                skipTransferConfirm = true,
                skipDuplicateConfirm = skipDuplicateConfirm,
                skipInvestmentConfirm = skipInvestmentConfirm,
            )
        },
        onPickToAsset = {
            showToAssetPicker(item) { chosen ->
                if (chosen.isNotBlank()) {
                    val updated = correctedImportItem(item.copy(toAssetName = chosen))
                    showTransferConfirmSheet(
                        item = updated,
                        asNormalIncome = asNormalIncome,
                        skipDuplicateConfirm = skipDuplicateConfirm,
                        skipInvestmentConfirm = skipInvestmentConfirm,
                    )
                }
            }
        },
        onPickBook = {
            showBookPicker(item, latestSnapshot?.accountingContext) { chosen ->
                if (chosen.isNotBlank()) {
                    showTransferConfirmSheet(
                        item = item.copy(bookName = chosen),
                        asNormalIncome = asNormalIncome,
                        skipDuplicateConfirm = skipDuplicateConfirm,
                        skipInvestmentConfirm = skipInvestmentConfirm,
                    )
                }
            }
        },
        bookName = resolveCaptureBook(item),
    )
}

