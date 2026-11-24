package com.taostudio.tapaccounting

import android.content.Context
import android.net.Uri
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import androidx.room.withTransaction
import com.taostudio.tapaccounting.data.backup.CsvManager
import com.taostudio.tapaccounting.data.local.AppDatabase
import com.taostudio.tapaccounting.data.local.entity.Asset
import com.taostudio.tapaccounting.data.local.entity.Bill
import com.taostudio.tapaccounting.logic.CategoryNameNormalizer
import com.taostudio.tapaccounting.ui.dialog.OverlayDialogs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * CSV / 第三方账单迁移：解析、图书选择、批量入库、资产映射与修复。
 *
 * 纯映射函数保持在文件末尾，便于 JVM 单测；所有 DB 与流 IO 使用 application context。
 */
internal class BackupCsvMigrationService(private val activity: BackupActivity) {
    private val appContext: Context = activity.applicationContext

    fun performCsvExport(uri: Uri) {
        activity.lifecycleScope.launch(Dispatchers.IO) {
            try {
                val bills = AppDatabase.getDatabase(appContext).billDao().getAllBillsList()
                appContext.contentResolver.openOutputStream(uri)?.use { CsvManager.export(bills, it) }
                withContext(Dispatchers.Main) {
                    activity.runOnUiIfAlive {
                        Utils.toast(activity, activity.getString(R.string.exported_bills_fmt, bills.size))
                        activity.finishIfCsvQuickOneShot()
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    activity.runOnUiIfAlive {
                        Utils.toast(activity, activity.getString(R.string.export_failed))
                    }
                }
            }
        }
    }

    fun performCsvImport(uri: Uri) {
        val books = BookAccountManager.getBookAccounts(appContext)
        if (books.isEmpty()) {
            Utils.toast(activity, activity.getString(R.string.no_available_book))
            return
        }
        val selectedBook = BookAccountManager.getSelectedBook(appContext, books)
        var selectedIndex = books.indexOf(selectedBook).coerceAtLeast(0)
        val dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.select_import_book)
            .setSingleChoiceItems(books.toTypedArray(), selectedIndex) { _, which -> selectedIndex = which }
            .setMessage(R.string.csv_import_hint)
            .setPositiveButton(R.string.continue_btn) { _, _ ->
                val targetBook = books.getOrNull(selectedIndex) ?: BookAccountManager.getDefaultBook(appContext)
                performCsvImportInternal(uri, targetBook)
            }
            .setNegativeButton(R.string.cancel, null)
            .create()
        OverlayDialogs.showPageCenterDialog(dialog = dialog, ctx = activity, cancelOnTouchOutside = true, useSolidPanelBackground = true)
    }

    fun performCsvImportInternal(uri: Uri, targetBook: String) {
        activity.lifecycleScope.launch(Dispatchers.IO) {
            try {
                val bills = appContext.contentResolver.openInputStream(uri)?.use {
                    CsvManager.import(it, fallbackBookName = targetBook)
                } ?: emptyList()
                if (bills.isEmpty()) {
                    withContext(Dispatchers.Main) {
                        activity.runOnUiIfAlive {
                            Utils.toast(activity, activity.getString(R.string.parse_failed))
                        }
                    }
                    return@launch
                }
                withContext(Dispatchers.Main) {
                    activity.runOnUiIfAlive {
                        val dialog = AlertDialog.Builder(activity)
                            .setTitle(R.string.confirm_import_title)
                            .setMessage(activity.getString(R.string.confirm_import_message, bills.size, targetBook))
                            .setPositiveButton(R.string.import_btn) { _, _ ->
                                activity.lifecycleScope.launch(Dispatchers.IO) {
                                    try {
                                        val db = AppDatabase.getDatabase(appContext)
                                        val importResult = importCsvBills(db, bills)
                                        withContext(Dispatchers.Main) {
                                            activity.runOnUiIfAlive {
                                                val assetHint = if (importResult.createdAssetNames.isNotEmpty()) {
                                                    activity.getString(R.string.import_asset_hint_fmt, importResult.createdAssetNames.size)
                                                } else {
                                                    ""
                                                }
                                                Utils.toast(activity, activity.getString(R.string.import_success_fmt, importResult.billCount, assetHint))

                                                // P0-3: CSV 导入后若有临时资产，跳转审查页
                                                if (importResult.createdAssetNames.isNotEmpty()) {
                                                    activity.startActivity(android.content.Intent(activity, com.taostudio.tapaccounting.ui.import.ImportReviewActivity::class.java))
                                                }

                                                activity.finishIfCsvQuickOneShot()
                                            }
                                        }
                                    } catch (e: Exception) {
                                        withContext(Dispatchers.Main) {
                                            activity.runOnUiIfAlive {
                                                Utils.toast(activity, activity.getString(R.string.import_failed))
                                            }
                                        }
                                    }
                                }
                            }
                            .setNegativeButton(R.string.cancel, null)
                            .create()
                        OverlayDialogs.showPageCenterDialog(dialog = dialog, ctx = activity, cancelOnTouchOutside = true, useSolidPanelBackground = true)
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    activity.runOnUiIfAlive {
                        Utils.toast(activity, activity.getString(R.string.csv_parse_failed))
                    }
                }
            }
        }
    }

    fun repairMissingCsvAssetBindings() {
        activity.lifecycleScope.launch(Dispatchers.IO) {
            try {
                val db = AppDatabase.getDatabase(appContext)
                val result = repairMissingAssetBindings(db)
                withContext(Dispatchers.Main) {
                    activity.runOnUiIfAlive {
                        val message = if (result.updatedBillCount == 0 && result.createdAssetNames.isEmpty()) {
                            activity.getString(R.string.fix_binding_none)
                        } else {
                            activity.getString(R.string.fix_binding_result_fmt, result.updatedBillCount) +
                                if (result.createdAssetNames.isNotEmpty()) {
                                    activity.getString(R.string.fix_binding_created_assets_fmt, result.createdAssetNames.size)
                                } else {
                                    ""
                                }
                        }
                        Utils.toast(activity, message)
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    activity.runOnUiIfAlive {
                        Utils.toast(activity, activity.getString(R.string.fix_failed))
                    }
                }
            }
        }
    }

    private suspend fun importCsvBills(db: AppDatabase, bills: List<Bill>): CsvImportResult {
        return db.withTransaction {
            val importedIdMap = mutableMapOf<Long, Long>()
            val pendingRelations = mutableListOf<Pair<Long, Long>>()
            val importedIds = bills.mapNotNull { it.id.takeIf { id -> id > 0L } }.toSet()
            val assetResolution = ensureCsvImportAssets(db, bills)
            val assetByName = assetResolution.assetByName

            for (bill in bills) {
                val accountAsset = assetByName[normalizeAssetImportName(bill.accountName)]
                val toAccountAsset = assetByName[normalizeAssetImportName(bill.toAccountName)]
                // CSV 只带分类名、不带 id，导入时按名字对齐到本机分类。
                // 漏了这一步，导入进来的账单会全部是 categoryId IS NULL，对分类预算完全隐形。
                val prepared = com.taostudio.tapaccounting.logic.BillMutationService.alignCategoryLinkForDirectWrite(
                    db,
                    bill.copy(
                        id = 0L,
                        accountId = accountAsset?.id,
                        toAccountId = toAccountAsset?.id,
                        categoryName = CategoryNameNormalizer.normalizeForStorage(bill.categoryName),
                        relatedBillId = null
                    )
                )
                val newId = db.billDao().insertBill(prepared)
                if (bill.id > 0L) {
                    importedIdMap[bill.id] = newId
                }
                val oldRelatedId = bill.relatedBillId
                if (oldRelatedId != null && oldRelatedId in importedIds) {
                    pendingRelations += newId to oldRelatedId
                }
            }

            pendingRelations.forEach { (newBillId, oldRelatedId) ->
                val mappedRelatedId = importedIdMap[oldRelatedId] ?: return@forEach
                val savedBill = db.billDao().getBillById(newBillId) ?: return@forEach
                db.billDao().updateBill(savedBill.copy(relatedBillId = mappedRelatedId))
            }

            db.billDao().backfillAssetLinksByName()
            CsvImportResult(
                billCount = bills.size,
                createdAssetNames = assetResolution.createdAssetNames
            )
        }
    }

    private suspend fun repairMissingAssetBindings(db: AppDatabase): CsvAssetRepairResult {
        val bills = db.billDao().getAllBillsList().filter { bill ->
            (normalizeAssetImportName(bill.accountName).isNotBlank() && bill.accountId == null) ||
                (normalizeAssetImportName(bill.toAccountName).isNotBlank() && bill.toAccountId == null)
        }
        if (bills.isEmpty()) return CsvAssetRepairResult()

        val assetResolution = ensureCsvImportAssets(db, bills)
        var updatedCount = 0
        bills.forEach { bill ->
            val accountAsset = assetResolution.assetByName[normalizeAssetImportName(bill.accountName)]
            val toAccountAsset = assetResolution.assetByName[normalizeAssetImportName(bill.toAccountName)]
            val updated = bill.copy(
                accountId = bill.accountId ?: accountAsset?.id,
                toAccountId = bill.toAccountId ?: toAccountAsset?.id
            )
            if (updated.accountId != bill.accountId || updated.toAccountId != bill.toAccountId) {
                db.billDao().updateBill(updated)
                updatedCount += 1
            }
        }

        return CsvAssetRepairResult(
            updatedBillCount = updatedCount,
            createdAssetNames = assetResolution.createdAssetNames
        )
    }

    private suspend fun ensureCsvImportAssets(db: AppDatabase, bills: List<Bill>): CsvImportAssetResolution {
        val assetDao = db.assetDao()
        val existing = assetDao.getAllAssetsList().associateBy { normalizeAssetImportName(it.name) }.toMutableMap()
        val createdAssetNames = mutableListOf<String>()
        val required = linkedMapOf<String, String>()
        bills.forEach { bill ->
            listOf(bill.accountName to bill.currency, bill.toAccountName to bill.currency).forEach { (rawName, currency) ->
                val name = normalizeAssetImportName(rawName)
                if (name.isBlank() || existing.containsKey(name) || required.containsKey(name)) return@forEach
                required[name] = currency.ifBlank { "CNY" }
            }
        }

        var nextSortOrder = (assetDao.getMaxSortOrderInCategory(Asset.CATEGORY_FUND) ?: 0) + 10
        required.forEach { (name, currency) ->
            val category = inferImportedAssetCategory(name)
            val sortOrder = if (category == Asset.CATEGORY_FUND) {
                nextSortOrder.also { nextSortOrder += 10 }
            } else {
                (assetDao.getMaxSortOrderInCategory(category) ?: 0) + 10
            }
            val asset = Asset(
                name = name,
                type = CSV_TEMP_ASSET_TYPE,
                balance = 0.0,
                initialBalance = 0.0,
                currency = currency,
                remark = CSV_TEMP_ASSET_MARKER,
                includeInNetAsset = false,
                sortOrder = sortOrder,
                pickerSortOrder = sortOrder,
                assetCategory = category
            )
            val newId = assetDao.insertAsset(asset)
            existing[name] = asset.copy(id = newId)
            createdAssetNames += name
        }

        return CsvImportAssetResolution(existing, createdAssetNames)
    }
}

internal const val CSV_TEMP_ASSET_TYPE = "CSV导入待确认"
internal const val CSV_TEMP_ASSET_MARKER = "CSV导入自动创建，请检查资产类型、币种和余额"

internal fun isCsvTempAsset(asset: Asset): Boolean =
    asset.type == CSV_TEMP_ASSET_TYPE || asset.remark.contains(CSV_TEMP_ASSET_MARKER)

private data class CsvImportResult(
    val billCount: Int,
    val createdAssetNames: List<String>
)

private data class CsvImportAssetResolution(
    val assetByName: Map<String, Asset>,
    val createdAssetNames: List<String>
)

private data class CsvAssetRepairResult(
    val updatedBillCount: Int = 0,
    val createdAssetNames: List<String> = emptyList()
)

internal fun normalizeAssetImportName(raw: String): String {
    val name = raw.trim()
    return when {
        name.isBlank() -> ""
        name == "选择资产" || name == "未知账户" -> ""
        else -> name
    }
}

internal fun inferImportedAssetCategory(name: String): String {
    return if (
        name.contains("信用卡") ||
        name.contains("花呗") ||
        name.contains("白条") ||
        name.contains("美团月付")
    ) {
        Asset.CATEGORY_CREDIT_CARD
    } else {
        Asset.CATEGORY_FUND
    }
}
