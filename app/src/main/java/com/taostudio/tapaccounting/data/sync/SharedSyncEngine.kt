package com.taostudio.tapaccounting.data.sync

import android.content.Context
import androidx.room.withTransaction
import com.google.gson.Gson
import com.taostudio.tapaccounting.DeviceIdManager
import com.taostudio.tapaccounting.Prefs
import com.taostudio.tapaccounting.data.backup.WebDavCooldownStore
import com.taostudio.tapaccounting.data.local.AppDatabase
import com.taostudio.tapaccounting.data.local.entity.Bill
import com.taostudio.tapaccounting.data.local.entity.Budget
import com.taostudio.tapaccounting.data.local.entity.Category
import com.taostudio.tapaccounting.data.local.entity.SharedMember
import com.taostudio.tapaccounting.data.local.entity.SyncOperation
import com.taostudio.tapaccounting.data.local.entity.SyncState
import com.taostudio.tapaccounting.data.sync.protocol.ManifestValidator
import com.taostudio.tapaccounting.data.sync.protocol.Operation
import com.taostudio.tapaccounting.logic.CategoryPathResolver
import com.taostudio.tapaccounting.widget.ExpenseWidgetUpdater
import kotlinx.coroutines.delay

data class SharedSyncRunResult(
    val attemptedLedgerCount: Int,
    val failedLedgerCount: Int
)

class SharedSyncEngine(private val context: Context, private val db: AppDatabase) {
    private val gson = Gson()
    private val webDav = SharedWebDavClient()

    suspend fun syncAll(forceFull: Boolean = false) = SharedSyncGate.global.run {
        val ledgers = db.sharedLedgerDao().getAll()
        var attemptedLedgerCount = 0
        var failedLedgerCount = 0
        ledgers.forEachIndexed { index, ledger ->
            val state = db.syncStateDao().get(ledger.id)
            val pendingUploadCount = db.syncQueueDao().count(ledger.id)
            val mode = SharedSyncPolicy.backgroundMode(
                pendingUploadCount = pendingUploadCount,
                lastSyncTime = state?.lastSyncTime ?: 0L,
                now = System.currentTimeMillis(),
                forceFull = forceFull,
                hasLastError = !state?.lastError.isNullOrBlank()
            )
            if (mode != SharedSyncPolicy.BackgroundMode.SKIP) {
                attemptedLedgerCount++
                runCatching {
                    syncLedgerSerial(
                        ledgerId = ledger.id,
                        fullSync = mode == SharedSyncPolicy.BackgroundMode.FULL
                    )
                }.onFailure { failedLedgerCount++ }
            }
            if (index < ledgers.lastIndex) delay(INTER_LEDGER_DELAY_MS)
        }
        SharedSyncRunResult(attemptedLedgerCount, failedLedgerCount)
    }

    suspend fun syncLedger(ledgerId: Long) = SharedSyncGate.global.run {
        syncLedgerSerial(ledgerId, fullSync = true)
    }

    private suspend fun syncLedgerSerial(ledgerId: Long, fullSync: Boolean) {
        val ledger = db.sharedLedgerDao().getById(ledgerId) ?: return
        UserProfileIdentity.rememberId(context, ledger.localMemberId)
        val current = db.syncStateDao().get(ledgerId) ?: SyncState(ledgerId, DeviceIdManager.getDeviceId(context))
        try {
            val password = SharedCredentials.load(context, ledger.uuid) ?: error("缺少 WebDAV 应用密码")
            val config = SharedWebDavClient.Config(ledger.webdavUrl, ledger.webdavUser, password)
            throwIfCoolingDown(config)
            db.syncStateDao().save(current.copy(isSyncing = true, lastError = null))
            val localBookName = db.bookDao().getById(ledger.bookId)?.name ?: error("本地账本不存在")
            // Authorization is checked before every upload, not only during periodic full pulls.
            if (webDav.exists(config, "${ledger.remotePath}/closed.json")) {
                SharedLedgerService(context, db).exitKeepingLocalCopy(ledgerId, syncFirst = false)
                return
            }
            val ledgerKey = SharedCredentials.loadLedgerKey(context, ledger.uuid)
            refreshMembersV2(ledgerId, ledger.uuid, ledger.remotePath, ledger.localMemberId, localBookName, config)
            enqueueMissingIcons(ledger.id, ledger.uuid, ledger.localMemberId, localBookName)
            val pendingCount = db.syncQueueDao().count(ledgerId)
            val headEtag = SharedV2StateStore.getMemberHeadEtag(context, ledger.uuid, ledger.localMemberId)
            if (headEtag == null) {
                // 首次 bootstrap：不论有没有待上传内容，都先拉自己的云端历史，避免空 head 覆盖。
                reconcileTombstones(ledgerId)
                downloadV2Shards(
                    ledgerId, ledger.uuid, ledger.bookId, ledger.remotePath,
                    ledger.localMemberId, localBookName, config, ledgerKey,
                    includeSelfForBootstrap = true
                )
                val postPullHeadEtag = SharedV2StateStore.getMemberHeadEtag(
                    context, ledger.uuid, ledger.localMemberId
                )
                val postPullPending = db.syncQueueDao().count(ledgerId)
                val postPullHasBills = hasLocalMemberSharedBills(localBookName, ledger.localMemberId)
                if (postPullPending > 0 || (postPullHeadEtag == null && postPullHasBills)) {
                    uploadV2Shards(
                        ledgerId, ledger.uuid, ledger.bookId, ledger.remotePath,
                        ledger.localMemberId, localBookName, config, ledgerKey
                    )
                }
            } else {
                if (pendingCount > 0) {
                    uploadV2Shards(
                        ledgerId, ledger.uuid, ledger.bookId, ledger.remotePath,
                        ledger.localMemberId, localBookName, config, ledgerKey
                    )
                }
                if (fullSync) {
                    reconcileTombstones(ledgerId)
                    downloadV2Shards(
                        ledgerId, ledger.uuid, ledger.bookId, ledger.remotePath,
                        ledger.localMemberId, localBookName, config, ledgerKey,
                        includeSelfForBootstrap = false
                    )
                }
            }
            db.syncStateDao().save(current.copy(
                lastSyncTime = if (fullSync) System.currentTimeMillis() else current.lastSyncTime,
                isSyncing = false,
                lastError = null
            ))
            // 远端账单/预算落地后刷新桌面小组件，避免共享成员记账后本机小组件仍旧数据。
            ExpenseWidgetUpdater.refreshAllDebounced(context)
        } catch (e: Exception) {
            if (e is WebDavHttpException) recordCooldown(e, ledger.webdavUrl, ledger.webdavUser)
            db.syncStateDao().save(current.copy(isSyncing = false, lastError = e.message ?: "同步失败"))
            throw e
        }
    }

    private fun throwIfCoolingDown(config: SharedWebDavClient.Config) {
        WebDavCooldownStore.throwIfCoolingDown(context, config.baseUrl, config.username)
    }

    private suspend fun hasLocalMemberSharedBills(bookName: String, localMemberId: String): Boolean =
        db.billDao().getAllByBookName(bookName).any {
            it.isShared && it.memberId == localMemberId && it.sharedId != null
        }

    private fun recordCooldown(error: WebDavHttpException, baseUrl: String, username: String) {
        WebDavCooldownStore.record(context, baseUrl, username, error.statusCode, error.retryAfterMillis)
    }

    /**
     * V2 条件刷新 meta.json：304 时只做本地成员存在性检查，省掉一次下载和 DB 事务。
     */
    private suspend fun refreshMembersV2(
        ledgerId: Long,
        ledgerUuid: String,
        remotePath: String,
        localMemberId: String,
        localBookName: String,
        config: SharedWebDavClient.Config
    ) {
        val cached = SharedV2StateStore.getMetaEtag(context, ledgerUuid)
        val res = webDav.getTextIfModified(config, "$remotePath/meta.json", cached)
        if (res.notModified) {
            require(db.sharedMemberDao().get(ledgerId, localMemberId) != null) {
                "本机成员已被移出或已退出该共享账本"
            }
            return
        }
        val raw = res.content ?: error("云端共享账本信息为空")
        val manifest = SharedLedgerService(context, db).decodeManifest(raw)
        require(manifest.sharedBookId == ledgerUuid && ManifestValidator.validate(manifest).isValid) {
            "远端共享账本信息无效"
        }
        require(manifest.members.any { it.memberId == localMemberId && it.leftAt == null }) {
            "本机成员已被移出或已退出该共享账本"
        }
        db.withTransaction {
            val activeRemoteIds = manifest.members.filter { it.leftAt == null }.mapTo(hashSetOf()) { it.memberId }
            db.sharedMemberDao().getByLedgerId(ledgerId)
                .filterNot { it.memberId in activeRemoteIds }
                .forEach { db.sharedMemberDao().delete(ledgerId, it.memberId) }
            manifest.members.filter { it.leftAt == null }.forEach { remote ->
                val local = db.sharedMemberDao().get(ledgerId, remote.memberId)
                db.sharedMemberDao().insert(
                    SharedMember(
                        id = local?.id ?: 0L,
                        ledgerId = ledgerId,
                        memberId = remote.memberId,
                        displayName = remote.displayName,
                        joinOrder = remote.joinOrder,
                        isLocal = remote.memberId == localMemberId,
                        profileId = remote.profileId,
                        joinedAt = remote.joinedAt
                            ?: if (remote.joinOrder == 1 || (remote.invitedAt == null && remote.displayName.isNotBlank())) 1L else null
                    )
                )
                if (remote.memberId != localMemberId &&
                    (remote.profileId != null || remote.displayName.isNotBlank())
                ) {
                    db.billDao().updateSharedMemberOwnerMeta(
                        bookName = localBookName,
                        memberId = remote.memberId,
                        ownerTag = remote.profileId ?: remote.memberId,
                        ownerName = remote.displayName.ifBlank { "成员${remote.joinOrder}" }
                    )
                }
            }
        }
        SharedV2StateStore.setMetaEtag(context, ledgerUuid, res.etag)
    }

    /**
     * V2 增量分片上传：只有哈希变化的月份才加密上传；空分片顺手删除。
     */
    private suspend fun uploadV2Shards(
        ledgerId: Long,
        ledgerUuid: String,
        bookId: Long,
        remotePath: String,
        localMemberId: String,
        bookName: String,
        config: SharedWebDavClient.Config,
        ledgerKey: ByteArray?
    ) {
        webDav.ensureDirectory(config, "$remotePath/members/$localMemberId/months")
        // 在读取账单前先快照本次待上传 operationId，避免上传期间新记账单被误删队列
        val capturedQueueIds = db.syncQueueDao().getByLedgerId(ledgerId).map { it.operationId }
        val now = System.currentTimeMillis()
        val deviceId = DeviceIdManager.getDeviceId(context)
        val bills = db.billDao().getAllByBookName(bookName)
            .filter {
                it.isShared &&
                    it.memberId == localMemberId &&
                    it.sharedId != null &&
                    SharedLedgerService.run { it.isShareable() }
            }
        val grouped = bills.groupBy { SharedV2Codec.monthKey(it.time) }
        val uploadedMonths = SharedV2StateStore.getMemberMonthHashes(context, ledgerUuid, localMemberId)
        val newHashes = mutableMapOf<String, String>()
        grouped.forEach { (ym, monthBills) ->
            val sanitizedBills = monthBills
                .sortedWith(compareBy<Bill> { it.time }.thenBy { it.sharedId })
                .map { sanitizeBillForUpload(it) }
            val hash = SharedV2Codec.monthContentHash(sanitizedBills)
            newHashes[ym] = hash
            if (uploadedMonths[ym] != hash) {
                val shard = SharedMonthShard(
                    ledgerId = ledgerUuid,
                    memberId = localMemberId,
                    yearMonth = ym,
                    updatedAt = now,
                    bills = sanitizedBills
                )
                val plain = SharedV2Codec.canonicalJson(shard)
                webDav.putBytes(
                    config,
                    "$remotePath/members/$localMemberId/months/$ym.enc",
                    SharedV2Codec.encodePayload(
                        plain,
                        ledgerKey,
                        SharedV2Codec.monthAad(ledgerUuid, localMemberId, ym)
                    )
                )
            }
        }
        (uploadedMonths.keys - newHashes.keys).forEach { ym ->
            runCatching {
                webDav.deleteIfExists(config, "$remotePath/members/$localMemberId/months/$ym.enc")
            }
        }
        val budgetsHash = uploadBudgetShard(
            ledgerId, ledgerUuid, bookId, remotePath, localMemberId, now, deviceId, config, ledgerKey
        )
        val hints = bills.mapNotNull { bill ->
            val name = bill.categoryName.trim()
            if (name.isBlank()) null
            else SharedCategoryHint(
                name = name,
                type = bill.type,
                icon = bill.cateIcon?.trim()?.takeIf { it.isNotBlank() }
            )
        }.distinct().take(200)
        val head = SharedMemberHead(
            ledgerId = ledgerUuid,
            memberId = localMemberId,
            deviceId = deviceId,
            updatedAt = now,
            months = newHashes.toSortedMap(),
            budgetsHash = budgetsHash,
            categoryHints = hints
        )
        val headPlain = SharedV2Codec.canonicalJson(head)
        val headEtag = webDav.putBytes(
            config,
            "$remotePath/members/$localMemberId/head.json.enc",
            SharedV2Codec.encodePayload(
                headPlain,
                ledgerKey,
                SharedV2Codec.headAad(ledgerUuid, localMemberId)
            )
        )
        // 部分 WebDAV 实现 PUT 不返回 ETag：用 head 哈希做已上传标记，
        // 条件 GET 时自然不命中 304（多一次小的 head 下载），但不会触发重复上传。
        SharedV2StateStore.setMemberHeadEtag(
            context, ledgerUuid, localMemberId,
            headEtag ?: "sha256:${SharedV2Codec.sha256Hex(headPlain)}"
        )
        SharedV2StateStore.setMemberMonthHashes(context, ledgerUuid, localMemberId, newHashes)
        SharedV2StateStore.setMemberBudgetsHash(context, ledgerUuid, localMemberId, budgetsHash)
        capturedQueueIds.forEach { db.syncQueueDao().delete(it) }
    }

    /**
     * 创建共享账本时为预留的历史成员席位直接上传其分片（同一个 ledgerKey/AAD）。
     *
     * 返回 headEtag 与各月哈希，调用方写入 [SharedV2StateStore]，避免创建者首次同步时重复下载。
     */
    internal suspend fun uploadInitialMemberShards(
        config: SharedWebDavClient.Config,
        remotePath: String,
        ledgerUuid: String,
        memberId: String,
        deviceId: String,
        bills: List<Bill>,
        ledgerKey: ByteArray
    ): Pair<String?, Map<String, String>> {
        webDav.ensureDirectory(config, "$remotePath/members/$memberId/months")
        val now = System.currentTimeMillis()
        val monthHashes = linkedMapOf<String, String>()
        bills.groupBy { SharedV2Codec.monthKey(it.time) }
            .toSortedMap()
            .forEach { (yearMonth, monthBills) ->
                val sanitizedBills = monthBills
                    .sortedWith(compareBy<Bill> { it.time }.thenBy { it.sharedId })
                    .map { sanitizeBillForUpload(it) }
                val hash = SharedV2Codec.monthContentHash(sanitizedBills)
                monthHashes[yearMonth] = hash
                val shard = SharedMonthShard(
                    ledgerId = ledgerUuid,
                    memberId = memberId,
                    yearMonth = yearMonth,
                    updatedAt = now,
                    bills = sanitizedBills
                )
                val plain = SharedV2Codec.canonicalJson(shard)
                webDav.putBytes(
                    config,
                    "$remotePath/members/$memberId/months/$yearMonth.enc",
                    SharedV2Codec.encodePayload(
                        plain,
                        ledgerKey,
                        SharedV2Codec.monthAad(ledgerUuid, memberId, yearMonth)
                    )
                )
            }
        val hints = bills.mapNotNull { bill ->
            val name = bill.categoryName.trim()
            if (name.isBlank()) null
            else SharedCategoryHint(
                name = name,
                type = bill.type,
                icon = bill.cateIcon?.trim()?.takeIf { it.isNotBlank() }
            )
        }.distinct().take(200)
        val head = SharedMemberHead(
            ledgerId = ledgerUuid,
            memberId = memberId,
            deviceId = deviceId,
            updatedAt = now,
            months = monthHashes.toSortedMap(),
            budgetsHash = null,
            categoryHints = hints
        )
        val headPlain = SharedV2Codec.canonicalJson(head)
        val headEtag = webDav.putBytes(
            config,
            "$remotePath/members/$memberId/head.json.enc",
            SharedV2Codec.encodePayload(
                headPlain,
                ledgerKey,
                SharedV2Codec.headAad(ledgerUuid, memberId)
            )
        )
        return (headEtag ?: "sha256:${SharedV2Codec.sha256Hex(headPlain)}") to monthHashes
    }

    /**
     * 预算分片上传：本地共享预算 + 已入队的预算删除墓碑。无预算时返回 null
     *（远端残留的旧 budgets.enc 一并清理）。
     */
    private suspend fun uploadBudgetShard(
        ledgerId: Long,
        ledgerUuid: String,
        bookId: Long,
        remotePath: String,
        localMemberId: String,
        now: Long,
        deviceId: String,
        config: SharedWebDavClient.Config,
        ledgerKey: ByteArray?
    ): String? {
        val live = db.budgetDao().getAllByBookId(bookId)
            .filter { it.isShared && it.sharedId != null }
            .map { toSharedBudgetRecord(it, deviceId) }
        val tombstones = db.syncOperationDao().getDeletedEntityIds(ledgerId, "budget")
            .mapNotNull { buildBudgetTombstone(ledgerId, it, now) }
        val tombstoneIds = tombstones.map { it.sharedId }.toSet()
        val records = (live.filterNot { it.sharedId in tombstoneIds } + tombstones)
            .sortedBy { it.sharedId }
        val lastHash = SharedV2StateStore.getMemberBudgetsHash(context, ledgerUuid, localMemberId)
        if (records.isEmpty()) {
            if (lastHash != null) {
                runCatching {
                    webDav.deleteIfExists(config, "$remotePath/members/$localMemberId/budgets.enc")
                }
            }
            return null
        }
        val hash = SharedV2Codec.budgetsContentHash(records)
        if (hash != lastHash) {
            val shard = SharedBudgetShard(
                ledgerId = ledgerUuid,
                memberId = localMemberId,
                updatedAt = now,
                budgets = records
            )
            val plain = SharedV2Codec.canonicalJson(shard)
            webDav.putBytes(
                config,
                "$remotePath/members/$localMemberId/budgets.enc",
                SharedV2Codec.encodePayload(
                    plain,
                    ledgerKey,
                    SharedV2Codec.budgetsAad(ledgerUuid, localMemberId)
                )
            )
        }
        return hash
    }

    private fun toSharedBudgetRecord(budget: Budget, fallbackDeviceId: String): SharedBudgetRecord =
        SharedBudgetRecord(
            sharedId = budget.sharedId!!,
            yearMonth = budget.yearMonth,
            categoryName = budget.categoryName,
            categoryKey = budget.categoryKey,
            amount = budget.amount,
            alertThreshold = budget.alertThreshold,
            revision = budget.revision,
            updatedAt = budget.updatedAt,
            deviceId = budget.sharedDeviceId ?: fallbackDeviceId,
            deleted = false
        )

    private suspend fun buildBudgetTombstone(
        ledgerId: Long,
        sharedId: String,
        now: Long
    ): SharedBudgetRecord? {
        val history = db.syncOperationDao().getHistory(ledgerId, "budget", sharedId)
        if (history.isEmpty()) return null
        val winner = history.first()
        var yearMonth: String? = null
        var categoryName: String? = null
        var categoryKey = 0L
        var amount = 0.0
        var alertThreshold = 0.8
        for (row in history) {
            val raw = row.payload ?: continue
            val op = SharedOperationCodec.decode(raw) ?: continue
            val budget = SharedBudgetPayloadCodec.decode(op.payload) ?: continue
            yearMonth = budget.yearMonth
            categoryName = budget.categoryName
            categoryKey = budget.categoryKey
            amount = budget.amount
            alertThreshold = budget.alertThreshold
            break
        }
        return SharedBudgetRecord(
            sharedId = sharedId,
            yearMonth = yearMonth ?: SharedV2Codec.monthKey(now),
            categoryName = categoryName,
            categoryKey = categoryKey,
            amount = amount,
            alertThreshold = alertThreshold,
            revision = winner.revision,
            updatedAt = winner.appliedAt,
            deviceId = winner.deviceId,
            deleted = true
        )
    }

    private fun sanitizeBillForUpload(bill: Bill): Bill = bill.copy(
        id = 0,
        bookName = "",
        accountId = null,
        toAccountId = null,
        accountName = "",
        toAccountName = "",
        accountBalanceAfter = null,
        toAccountBalanceAfter = null,
        ownerTag = null,
        ownerName = null
    )

    /**
     * V2 条件拉取：head 304 直接跳过（0 流量）；变化的月份逐月下载并做权威 diff。
     */
    private suspend fun downloadV2Shards(
        ledgerId: Long,
        ledgerUuid: String,
        bookId: Long,
        remotePath: String,
        localMemberId: String,
        bookName: String,
        config: SharedWebDavClient.Config,
        ledgerKey: ByteArray?,
        includeSelfForBootstrap: Boolean
    ) {
        val members = db.sharedMemberDao().getByLedgerId(ledgerId)
            .filter { includeSelfForBootstrap || it.memberId != localMemberId }
        val allCategories = db.categoryDao().getAllCategoriesList()
        members.forEach { member ->
            val cached = SharedV2StateStore.getMemberHeadEtag(context, ledgerUuid, member.memberId)
            val res = webDav.getBytesIfModified(
                config,
                "$remotePath/members/${member.memberId}/head.json.enc",
                cached
            )
            if (res.notModified || res.bytes == null) return@forEach
            val head = SharedV2Codec.decodePayload(
                res.bytes,
                SharedMemberHead::class.java,
                ledgerKey,
                SharedV2Codec.headAad(ledgerUuid, member.memberId)
            ) ?: return@forEach
            if (!SharedV2Codec.isValidHead(head, ledgerUuid, member.memberId)) return@forEach
            val appliedMonths = SharedV2StateStore.getMemberMonthHashes(context, ledgerUuid, member.memberId)
            val cleared = appliedMonths.keys - head.months.keys
            val changedMonths = head.months.filter { (ym, hash) -> appliedMonths[ym] != hash }
            val shards = mutableMapOf<String, SharedMonthShard>()
            var monthsOk = true
            changedMonths.keys.forEach { ym ->
                val bytes = runCatching {
                    webDav.getBytes(config, "$remotePath/members/${member.memberId}/months/$ym.enc")
                }.getOrNull()
                val shard = bytes?.let {
                    SharedV2Codec.decodePayload(
                        it,
                        SharedMonthShard::class.java,
                        ledgerKey,
                        SharedV2Codec.monthAad(ledgerUuid, member.memberId, ym)
                    )
                }?.takeIf { SharedV2Codec.isValidMonthShard(it, ledgerUuid, member.memberId, ym) }
                if (shard == null) {
                    monthsOk = false
                    return@forEach
                }
                shards[ym] = shard
            }
            val appliedBudgetsHash =
                SharedV2StateStore.getMemberBudgetsHash(context, ledgerUuid, member.memberId)
            var budgetShard: SharedBudgetShard? = null
            var budgetsOk = true
            if (head.budgetsHash != null && head.budgetsHash != appliedBudgetsHash) {
                val bytes = runCatching {
                    webDav.getBytes(config, "$remotePath/members/${member.memberId}/budgets.enc")
                }.getOrNull()
                val decoded = bytes?.let {
                    SharedV2Codec.decodePayload(
                        it,
                        SharedBudgetShard::class.java,
                        ledgerKey,
                        SharedV2Codec.budgetsAad(ledgerUuid, member.memberId)
                    )
                }?.takeIf { SharedV2Codec.isValidBudgetShard(it, ledgerUuid, member.memberId) }
                if (decoded == null) {
                    budgetsOk = false
                } else {
                    budgetShard = decoded
                }
            }
            db.withTransaction {
                if (cleared.isNotEmpty()) {
                    db.billDao().getAllByBookName(bookName)
                        .filter {
                            it.isShared && it.memberId == member.memberId && it.sharedId != null &&
                                SharedV2Codec.monthKey(it.time) in cleared
                        }
                        .forEach { db.billDao().delete(it) }
                }
                shards.forEach { (ym, shard) ->
                    applyMonthShard(
                        bookName = bookName,
                        memberId = member.memberId,
                        localMemberId = localMemberId,
                        yearMonth = ym,
                        shard = shard,
                        allCategories = allCategories,
                        memberProfileId = member.profileId,
                        memberResolvedName = member.resolvedName(),
                        isBootstrapSelfPull = includeSelfForBootstrap && member.memberId == localMemberId
                    )
                }
                budgetShard?.let { applyBudgetShard(bookId, bookName, it, allCategories) }
            }
            if (!budgetsOk || !monthsOk) return@forEach
            SharedV2StateStore.setMemberHeadEtag(context, ledgerUuid, member.memberId, res.etag)
            SharedV2StateStore.setMemberMonthHashes(context, ledgerUuid, member.memberId, head.months)
            SharedV2StateStore.setMemberBudgetsHash(context, ledgerUuid, member.memberId, head.budgetsHash)
        }
    }

    private suspend fun applyMonthShard(
        bookName: String,
        memberId: String,
        localMemberId: String,
        yearMonth: String,
        shard: SharedMonthShard,
        allCategories: List<Category>,
        memberProfileId: String?,
        memberResolvedName: String,
        isBootstrapSelfPull: Boolean
    ) {
        val incomingById = shard.bills.associateBy { it.sharedId!! }
        val current = db.billDao().getAllByBookName(bookName)
            .filter {
                it.isShared && it.memberId == memberId && it.sharedId != null &&
                    SharedV2Codec.monthKey(it.time) == yearMonth
            }
        // bootstrap 拉自己时只做增量合并：本地刚入队、云端暂未出现的账单不能被删掉。
        if (!isBootstrapSelfPull) {
            current.filter { it.sharedId !in incomingById }.forEach { db.billDao().delete(it) }
        }
        val ownedByLocal = memberId == localMemberId
        val ownerTag = if (ownedByLocal) null
        else memberProfileId?.takeIf { it.isNotBlank() } ?: memberId
        val ownerName = if (ownedByLocal) null else memberResolvedName
        incomingById.forEach { (sharedId, remote) ->
            val existing = db.billDao().getBySharedId(sharedId)
            val localCategoryId = remote.categoryName.takeIf { it.isNotBlank() }?.let { rawName ->
                resolveCategoryWithLeafFallback(allCategories, remote.type, rawName)
            }
            val incoming = SharedBillAssetBindingPolicy.merge(existing, remote.copy(
                id = existing?.id ?: 0,
                bookName = bookName,
                categoryId = localCategoryId,
                memberId = memberId,
                isShared = true,
                relatedBillId = remote.relatedSharedId?.let { db.billDao().getBySharedId(it)?.id },
                ownerTag = ownerTag,
                ownerName = ownerName
            ), ownedByLocalMember = ownedByLocal)
            if (existing == null) db.billDao().insertBill(incoming) else db.billDao().updateBill(incoming)
            db.billDao().linkPendingSharedRefunds(sharedId, existing?.id ?: db.billDao().getBySharedId(sharedId)?.id ?: 0)
        }
    }

    private fun resolveCategoryWithLeafFallback(
        allCategories: List<Category>,
        type: Int,
        rawName: String
    ): Long? {
        CategoryPathResolver.resolve(allCategories, type, rawName)?.let { return it.id }
        val leaf = rawName.split(" - ").lastOrNull()?.trim().orEmpty()
        if (leaf.isEmpty()) return null
        val candidates = allCategories.filter { it.type == type && it.name.equals(leaf, ignoreCase = true) }
        return if (candidates.size == 1) candidates.single().id else null
    }

    private suspend fun applyBudgetShard(
        bookId: Long,
        bookName: String,
        shard: SharedBudgetShard,
        allCategories: List<Category>
    ) {
        shard.budgets.forEach { record ->
            val existing = db.budgetDao().getBySharedId(record.sharedId)
            if (existing == null) {
                if (record.deleted) return@forEach
                db.budgetDao().insert(newBudgetFromRecord(record, 0L, record.updatedAt, bookId, bookName, allCategories))
                return@forEach
            }
            val wins = record.revision > existing.revision ||
                (record.revision == existing.revision &&
                    (record.updatedAt > existing.updatedAt ||
                        (record.updatedAt == existing.updatedAt &&
                            record.deviceId > existing.sharedDeviceId.orEmpty())))
            if (!wins) return@forEach
            if (record.deleted) {
                db.budgetDao().delete(existing)
                return@forEach
            }
            db.budgetDao().update(
                newBudgetFromRecord(record, existing.id, existing.createdAt, bookId, bookName, allCategories)
            )
        }
        Prefs.enableSharedBudgetDisplayDefaultsIfUnset(context, bookName)
    }

    private fun newBudgetFromRecord(
        record: SharedBudgetRecord,
        id: Long,
        createdAt: Long,
        bookId: Long,
        bookName: String,
        allCategories: List<Category>
    ): Budget {
        val localCategoryId = record.categoryName?.takeIf { it.isNotBlank() }?.let {
            resolveCategoryWithLeafFallback(allCategories, Bill.TYPE_EXPENSE, it)
        }
        val localCategoryKey = when {
            record.categoryKey == Budget.TOTAL_CATEGORY_KEY -> Budget.TOTAL_CATEGORY_KEY
            localCategoryId != null -> localCategoryId
            else -> stableNegativeKey(record.sharedId)
        }
        return Budget(
            id = id,
            bookId = bookId,
            bookName = bookName,
            categoryId = localCategoryId,
            categoryKey = localCategoryKey,
            categoryName = record.categoryName,
            yearMonth = record.yearMonth,
            amount = record.amount,
            currency = "CNY",
            alertThreshold = record.alertThreshold,
            createdAt = createdAt,
            updatedAt = record.updatedAt,
            sharedId = record.sharedId,
            revision = record.revision,
            isShared = true,
            sharedDeviceId = record.deviceId
        )
    }

    /**
     * Older clients could persist a delete operation without materialising it
     * when a same-entity update had already won locally. Re-applying known
     * tombstones is idempotent and repairs those existing ledgers.
     */
    private suspend fun reconcileTombstones(ledgerId: Long) = db.withTransaction {
        db.syncOperationDao().getDeletedEntityIds(ledgerId, "bill").forEach { sharedId ->
            db.billDao().getBySharedId(sharedId)?.let { db.billDao().delete(it) }
        }
        db.syncOperationDao().getDeletedEntityIds(ledgerId, "budget").forEach { sharedId ->
            db.budgetDao().getBySharedId(sharedId)?.let { db.budgetDao().delete(it) }
        }
    }

    private suspend fun enqueueMissingIcons(ledgerId: Long, ledgerUuid: String, localMemberId: String, bookName: String) {
        db.billDao().getAllByBookName(bookName)
            .filter { it.isShared && it.memberId == localMemberId && it.sharedId != null && it.cateIcon.isNullOrBlank() }
            .forEach { bill ->
                val icon = com.taostudio.tapaccounting.CategoryIconHelper
                    .findCategoryIcon(context, bill.categoryName, bill.type)
                    .takeIf { it.isNotBlank() } ?: return@forEach
                val revision = db.syncOperationDao().maxRevision(ledgerId, "bill", bill.sharedId!!) + 1
                val updated = bill.copy(cateIcon = icon, sharedRevision = revision,
                    sharedDeviceId = DeviceIdManager.getDeviceId(context))
                db.billDao().updateBill(updated)
                SharedLedgerService(context, db).enqueue(
                    ledgerId, ledgerUuid, "bill", bill.sharedId, "update", revision, localMemberId,
                    gson.toJsonTree(updated.copy(id = 0, accountId = null, toAccountId = null,
                        accountName = "", toAccountName = "", accountBalanceAfter = null,
                        toAccountBalanceAfter = null)).asJsonObject
                )
            }
    }

    companion object {
        private const val INTER_LEDGER_DELAY_MS = 750L

        internal fun wins(
            old: SyncOperation?,
            incoming: Operation,
            existingRevision: Long = 0L,
            existingDeviceId: String? = null
        ): Boolean = when {
            old == null -> if (existingRevision > 0L) {
                incoming.revision > existingRevision ||
                    (incoming.revision == existingRevision && incoming.deviceId > existingDeviceId.orEmpty())
            } else {
                true
            }
            old.action == "delete" -> incoming.type == "delete" && isLaterThan(old, incoming)
            // 删除也要比 revision：过期删除不能覆盖更新的编辑
            incoming.type == "delete" -> isLaterThan(old, incoming)
            else -> isLaterThan(old, incoming)
        }

        private fun isLaterThan(old: SyncOperation, incoming: Operation): Boolean =
            incoming.revision > old.revision ||
                incoming.revision == old.revision && incoming.deviceId > old.deviceId
        private fun stableNegativeKey(id: String): Long {
            val bytes = java.security.MessageDigest.getInstance("SHA-256").digest(id.toByteArray())
            var value = 0L
            repeat(8) { value = (value shl 8) or (bytes[it].toLong() and 0xff) }
            return if (value == Long.MIN_VALUE) Long.MIN_VALUE + 1 else -kotlin.math.abs(value).coerceAtLeast(1)
        }
    }
}
