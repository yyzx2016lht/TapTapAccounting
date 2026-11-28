package com.taostudio.tapaccounting.data.sync

import android.content.Context
import androidx.room.withTransaction
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.taostudio.tapaccounting.DeviceIdManager
import com.taostudio.tapaccounting.Prefs
import com.taostudio.tapaccounting.data.backup.CloudWebDavPresets
import com.taostudio.tapaccounting.data.local.AppDatabase
import com.taostudio.tapaccounting.data.local.entity.*
import com.taostudio.tapaccounting.data.sync.protocol.Manifest
import com.taostudio.tapaccounting.data.sync.protocol.ManifestMember
import com.taostudio.tapaccounting.data.sync.protocol.ManifestValidator
import com.taostudio.tapaccounting.data.sync.protocol.Operation
import com.taostudio.tapaccounting.data.sync.protocol.StrictJsonParser
import com.taostudio.tapaccounting.logic.billToDeletedBill
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

class SharedLedgerService(private val context: Context, private val db: AppDatabase) {
    private val gson = Gson()
    private val webDav = SharedWebDavClient()

    suspend fun create(
        bookName: String,
        ledgerName: String,
        creatorName: String,
        webdavUrl: String,
        webdavUser: String,
        password: String
    ): Long {
        val normalizedCreatorName = creatorName.trim()
        require(normalizedCreatorName.isNotBlank()) { "请输入你的成员名称" }
        require(normalizedCreatorName.length <= Manifest.MAX_MEMBER_DISPLAY_NAME_LENGTH) { "成员名称过长" }
        val normalizedWebdavUrl = normalizeWebDavUrl(webdavUrl)
        val creatorProfileId = UserProfileIdentity.getProfileId(context)
        val localKnownIds = UserProfileIdentity.getKnownIds(context)
        val bookId = db.bookDao().resolveOrCreateId(bookName)
        val book = db.bookDao().getById(bookId) ?: error("无法创建账本身份")
        check(db.sharedLedgerDao().getByBookId(book.id) == null) { "该账本已经是共享账本" }

        val ledgerUuid = UUID.randomUUID().toString()
        val createdAt = System.currentTimeMillis()
        val creatorMemberId = UUID.randomUUID().toString()
        val allShareableBills = db.billDao().getAllByBookName(book.name)
            .filter { it.isShareable() }
        val reservedGroups = SharedOwnershipPolicy.extractReservedOwnerGroups(
            allShareableBills, localKnownIds
        )
        val members = buildList {
            add(
                ManifestMember(
                    memberId = creatorMemberId,
                    displayName = normalizedCreatorName,
                    joinOrder = SharedInvitePolicy.CREATOR_JOIN_ORDER,
                    joinedAt = createdAt,
                    profileId = creatorProfileId
                )
            )
            reservedGroups.forEachIndexed { index, group ->
                add(
                    ManifestMember(
                        memberId = UUID.randomUUID().toString(),
                        displayName = group.ownerName,
                        joinOrder = index + 2,
                        invitedAt = createdAt,
                        joinedAt = null,
                        profileId = group.ownerTag
                    )
                )
            }
        }
        val remotePath = "/shared-ledger/$ledgerUuid"
        val config = SharedWebDavClient.Config(normalizedWebdavUrl, webdavUser, password)
        webDav.ensureDirectory(config, "$remotePath/operations")
        val manifest = Manifest(sharedBookId = ledgerUuid, name = ledgerName, createdAt = createdAt, members = members)
        require(ManifestValidator.validate(manifest).isValid) { "共享账本信息无效" }
        webDav.put(config, "$remotePath/meta.json", gson.toJson(manifest))

        val ledgerKey = SharedLedgerCrypto.generateKey()
        val deviceId = DeviceIdManager.getDeviceId(context)
        val allocatedBills = allocateSharedBills(
            bills = allShareableBills,
            members = members,
            reservedGroups = reservedGroups,
            creatorMemberId = creatorMemberId,
            deviceId = deviceId
        )
        var reservedShardState = emptyMap<String, Pair<String?, Map<String, String>>>()
        val ledgerId = try {
            // 预留席位的历史账单先直传云端，避免创建者队列重复上传；失败则写 closed.json 回滚。
            reservedShardState = members.drop(1).mapNotNull { seat ->
                val seatBills = allocatedBills
                    .filter { it.memberId == seat.memberId }
                    .map { it.asShardBill() }
                if (seatBills.isEmpty()) null
                else seat.memberId to SharedSyncEngine(context, db).uploadInitialMemberShards(
                    config = config,
                    remotePath = remotePath,
                    ledgerUuid = ledgerUuid,
                    memberId = seat.memberId,
                    deviceId = deviceId,
                    bills = seatBills,
                    ledgerKey = ledgerKey
                )
            }.toMap()

            db.withTransaction {
                val ledgerId = db.sharedLedgerDao().insert(SharedLedger(
                    uuid = ledgerUuid, bookId = book.id, name = ledgerName, webdavUrl = normalizedWebdavUrl,
                    webdavUser = webdavUser, remotePath = remotePath, localMemberId = creatorMemberId,
                    createdAt = manifest.createdAt
                ))
                db.sharedMemberDao().insertAll(members.map {
                    SharedMember(
                        ledgerId = ledgerId,
                        memberId = it.memberId,
                        displayName = it.displayName,
                        joinOrder = it.joinOrder,
                        isLocal = it.memberId == creatorMemberId,
                        profileId = it.profileId,
                        joinedAt = it.joinedAt
                    )
                })
                db.syncStateDao().save(SyncState(ledgerId, deviceId))
                allocatedBills.sortedBy { it.bill.subType == Bill.SUBTYPE_REFUND }.forEach { allocation ->
                    val bill = allocation.asShardBill()
                    db.billDao().updateBill(bill)
                    if (allocation.memberId == creatorMemberId) {
                        enqueue(ledgerId, ledgerUuid, "bill", allocation.entityId, "create", 1, creatorMemberId, billPayload(bill))
                    }
                }
                seedBudgetHistory(ledgerId, ledgerUuid, book.id, book.name, creatorMemberId)
                ledgerId
            }
        } catch (e: Exception) {
            // P1-15: 远端已建目录但本地失败 → 标记 closed，避免孤儿共享账本
            runCatching {
                webDav.put(config, "$remotePath/closed.json", gson.toJson(mapOf(
                    "closedAt" to System.currentTimeMillis(),
                    "reason" to "local_create_failed"
                )))
            }
            throw e
        }
        SharedCredentials.save(context, ledgerUuid, password)
        runCatching { SharedCredentials.saveLedgerKey(context, ledgerUuid, ledgerKey) }
        reservedShardState.forEach { (memberId, state) ->
            SharedV2StateStore.setMemberHeadEtag(context, ledgerUuid, memberId, state.first)
            SharedV2StateStore.setMemberMonthHashes(context, ledgerUuid, memberId, state.second)
        }
        UserProfileIdentity.rememberId(context, creatorMemberId)
        SharedSyncScheduler.enqueueNow(context)
        return ledgerId
    }

    suspend fun join(
        invite: SharedInvite,
        password: String,
        memberName: String,
        existingBookName: String? = null,
        ledgerKey: ByteArray? = null,
        seedExistingLocalBills: Boolean = false,
        claimMemberId: String? = null
    ): Long {
        check(db.sharedLedgerDao().getByUuid(invite.ledgerId) == null) { "已经加入该共享账本" }
        val config = SharedWebDavClient.Config(invite.webdavUrl, invite.webdavUser, password)
        check(!webDav.exists(config, "${invite.remotePath}/closed.json")) { "该共享账本已解散" }
        var previousTargetSeat: ManifestMember? = null
        var releasedInvitedSeat: ManifestMember? = null
        var previousTargetProfileId: String? = null
        val myProfileId = UserProfileIdentity.getProfileId(context)
        val (manifest, effectiveMemberId) = updateManifest(config, "${invite.remotePath}/meta.json") { current ->
            require(current.sharedBookId == invite.ledgerId) { "邀请与远端账本不一致" }
            val invitedMember = current.members.singleOrNull { it.memberId == invite.memberId }
                ?: error("邀请成员不存在")
            require(invitedMember.joinOrder == invite.joinOrder) { "邀请成员顺序不一致" }
            val resolution = SharedOwnershipPolicy.resolveJoinSeats(
                current, invite.memberId, UserProfileIdentity.getKnownIds(context)
            )
            val targetSeat = when {
                claimMemberId != null -> current.members.singleOrNull { it.memberId == claimMemberId }
                    ?: error("所选历史席位不存在")
                resolution.autoMatchedSeat != null -> resolution.autoMatchedSeat
                else -> invitedMember
            }
            previousTargetSeat = targetSeat
            previousTargetProfileId = targetSeat.profileId
            // 认领已退出席位时，原 joinOrder 可能已被其他活跃成员占用，冲突就借用本次新邀请的序号。
            val reclaimingDeparted = targetSeat.leftAt != null
            val reassignedOrder = if (reclaimingDeparted) {
                val orderTakenByActiveMember = current.members.any { other ->
                    other.leftAt == null &&
                        other.memberId != targetSeat.memberId &&
                        other.memberId != invitedMember.memberId &&
                        other.joinOrder == targetSeat.joinOrder
                }
                if (orderTakenByActiveMember) invitedMember.joinOrder else null
            } else {
                null
            }
            val joinedMember = SharedInvitePolicy.joinWithName(
                targetSeat,
                memberName,
                profileId = myProfileId,
                allowReclaimDeparted = reclaimingDeparted,
                reassignedJoinOrder = reassignedOrder
            )
            var updatedMembers = current.members.map { member ->
                if (member.memberId == joinedMember.memberId) joinedMember else member
            }
            // 认领历史席位后，原空白临时邀请席位顺手释放，避免白占名额。
            if (targetSeat.memberId != invitedMember.memberId &&
                invitedMember.profileId.isNullOrBlank() &&
                invitedMember.joinedAt == null &&
                invitedMember.invitedAt != null
            ) {
                releasedInvitedSeat = invitedMember
                updatedMembers = updatedMembers.filterNot { it.memberId == invitedMember.memberId }
            }
            current.copy(members = updatedMembers) to joinedMember.memberId
        }
        // 从远端席位已改写开始，后续任何失败都必须回滚远端成员状态。
        val ledgerId = try {
            val localName = existingBookName?.trim()?.takeIf { it.isNotBlank() } ?: uniqueBookName(manifest.name)
            val isMergingExisting = existingBookName?.trim()?.isNotBlank() == true
            val bookId = db.bookDao().resolveOrCreateId(localName)
            check(db.sharedLedgerDao().getByBookId(bookId) == null) { "所选账本已经是共享账本" }
            // 合并已有账本时必须在事务外先拉齐远端账单再做防重，绝不在 Room 写事务内做网络 IO，
            // 也不依赖尚未保存的 SharedCredentials。
            val preFetchedRemoteBills = if (isMergingExisting) {
                fetchRemoteBillsForDedup(config, invite.remotePath, invite.ledgerId, manifest, ledgerKey)
            } else {
                emptyList()
            }
            db.withTransaction {
                val id = db.sharedLedgerDao().insert(SharedLedger(
                    uuid = manifest.sharedBookId, bookId = bookId, name = manifest.name,
                    webdavUrl = invite.webdavUrl, webdavUser = invite.webdavUser,
                    remotePath = invite.remotePath, localMemberId = effectiveMemberId, createdAt = manifest.createdAt
                ))
                db.sharedMemberDao().insertAll(
                    manifest.members
                        .filter { it.leftAt == null }
                        .map {
                            SharedMember(
                                ledgerId = id,
                                memberId = it.memberId,
                                displayName = it.displayName,
                                joinOrder = it.joinOrder,
                                isLocal = it.memberId == effectiveMemberId,
                                profileId = it.profileId,
                                joinedAt = it.joinedAt
                                    ?: if (it.joinOrder == 1 || (it.invitedAt == null && it.displayName.isNotBlank())) 1L else null
                            )
                        }
                )
                db.syncStateDao().save(SyncState(id, DeviceIdManager.getDeviceId(context)))
                if (isMergingExisting) {
                    val otherMemberProfileIds = manifest.members
                        .filter { it.leftAt == null && it.memberId != effectiveMemberId }
                        .mapNotNull { it.profileId?.trim()?.takeIf(String::isNotEmpty) }
                        .toSet()
                    // 合并已有账本：只上传云端不存在且非其他活跃成员归属的独有账单，并清掉已匹配远端的未共享旧副本避免本地翻倍
                    seedUniqueLocalHistory(
                        id, manifest.sharedBookId, localName, bookId, effectiveMemberId,
                        preFetchedRemoteBills, otherMemberProfileIds
                    )
                }
                id
            }
        } catch (e: Exception) {
            // P1-15: 远端已标记加入但后续失败 → 只回滚本次改动，绝不覆盖他人并发修改
            runCatching {
                updateManifest(config, "${invite.remotePath}/meta.json") { current ->
                    current.copy(
                        members = mergeJoinRollbackMembers(
                            current.members,
                            previousTargetSeat,
                            releasedInvitedSeat
                        )
                    ) to Unit
                }
            }
            throw e
        }
        SharedCredentials.save(context, invite.ledgerId, password)
        if (ledgerKey != null) {
            runCatching { SharedCredentials.saveLedgerKey(context, invite.ledgerId, ledgerKey) }
        }
        UserProfileIdentity.rememberId(context, effectiveMemberId)
        UserProfileIdentity.rememberId(context, previousTargetProfileId)
        runCatching { SharedSyncEngine(context, db).syncLedger(ledgerId) }
            .onFailure { SharedSyncScheduler.enqueueFullNow(context) }
        return ledgerId
    }

    /** 只读远端 meta.json，判断这次邀请应自动认领历史席位，还是让用户选择。 */
    suspend fun inspectJoinSeats(
        invite: SharedInvite,
        password: String
    ): SharedOwnershipPolicy.JoinSeatResolution {
        val config = SharedWebDavClient.Config(invite.webdavUrl, invite.webdavUser, password)
        check(!webDav.exists(config, "${invite.remotePath}/closed.json")) { "该共享账本已解散" }
        val manifest = decodeManifest(webDav.get(config, "${invite.remotePath}/meta.json"))
        require(manifest.sharedBookId == invite.ledgerId && ManifestValidator.validate(manifest).isValid) {
            "远端共享账本信息无效"
        }
        return SharedOwnershipPolicy.resolveJoinSeats(
            manifest, invite.memberId, UserProfileIdentity.getKnownIds(context)
        )
    }

    private suspend fun markMemberLeftRemote(ledger: SharedLedger) {
        val password = SharedCredentials.load(context, ledger.uuid) ?: return
        val config = SharedWebDavClient.Config(ledger.webdavUrl, ledger.webdavUser, password)
        runCatching {
            updateManifest(config, "${ledger.remotePath}/meta.json") { current ->
                require(current.sharedBookId == ledger.uuid) { "远端共享账本信息无效" }
                val updated = current.members.map { member ->
                    if (member.memberId == ledger.localMemberId && member.leftAt == null) {
                        // 只有非创建者写 leftAt；创建者退出走解散/保留副本，仍标记以便清理
                        member.copy(leftAt = System.currentTimeMillis())
                    } else member
                }
                // 非创建者才写 leftAt；创建者退出不改变远端成员（避免误伤创建者席位校验）
                val isCreator = current.members.any { it.memberId == ledger.localMemberId && it.joinOrder == 1 }
                if (isCreator) current to Unit else current.copy(members = updated) to Unit
            }
        }
    }

    suspend fun exitKeepingLocalCopy(ledgerId: Long, syncFirst: Boolean = false) {
        val ledger = db.sharedLedgerDao().getById(ledgerId) ?: return
        if (syncFirst) {
            SharedSyncEngine(context, db).syncLedger(ledgerId)
            check(db.syncQueueDao().count(ledgerId) == 0) { "仍有内容未上传，请联网同步后重试" }
        }
        UserProfileIdentity.rememberId(context, ledger.localMemberId)
        runCatching { markMemberLeftRemote(ledger) }
        val bookName = db.bookDao().getById(ledger.bookId)?.name ?: ledger.name
        db.withTransaction {
            db.billDao().clearSharedState(bookName)
            db.budgetDao().clearSharedState(ledger.bookId)
            db.sharedLedgerDao().deleteById(ledgerId)
        }
        SharedCredentials.clear(context, ledger.uuid)
        SharedV2StateStore.clearLedger(context, ledger.uuid)
        cancelPendingSyncIfNoSharedLedgers()
    }

    /** 退出共享但只保留自己记的账：删除其他成员账单后回到普通本地账本。 */
    suspend fun exitKeepingOnlyLocalBills(ledgerId: Long, syncFirst: Boolean = false) {
        val ledger = db.sharedLedgerDao().getById(ledgerId) ?: return
        if (syncFirst) {
            SharedSyncEngine(context, db).syncLedger(ledgerId)
            check(db.syncQueueDao().count(ledgerId) == 0) { "仍有内容未上传，请联网同步后重试" }
        }
        UserProfileIdentity.rememberId(context, ledger.localMemberId)
        runCatching { markMemberLeftRemote(ledger) }
        val bookName = db.bookDao().getById(ledger.bookId)?.name ?: ledger.name
        db.withTransaction {
            db.billDao().deleteExternalMemberBills(bookName, ledger.localMemberId)
            db.billDao().clearSharedState(bookName)
            db.budgetDao().clearSharedState(ledger.bookId)
            db.sharedLedgerDao().deleteById(ledgerId)
        }
        SharedCredentials.clear(context, ledger.uuid)
        SharedV2StateStore.clearLedger(context, ledger.uuid)
        cancelPendingSyncIfNoSharedLedgers()
    }

    suspend fun exitDeletingLocalCopy(ledgerId: Long) {
        val ledger = db.sharedLedgerDao().getById(ledgerId) ?: return
        UserProfileIdentity.rememberId(context, ledger.localMemberId)
        runCatching { markMemberLeftRemote(ledger) }
        val bookName = db.bookDao().getById(ledger.bookId)?.name ?: ledger.name
        db.withTransaction {
            db.billDao().deleteAllByBookName(bookName)
            db.budgetDao().deleteAllByBookId(ledger.bookId)
            db.chatMessageDao().deleteAllByBookName(bookName)
            db.sharedLedgerDao().deleteById(ledgerId)
        }
        SharedCredentials.clear(context, ledger.uuid)
        SharedV2StateStore.clearLedger(context, ledger.uuid)
        cancelPendingSyncIfNoSharedLedgers()
    }

    suspend fun dissolve(ledgerId: Long) {
        val ledger = db.sharedLedgerDao().getById(ledgerId) ?: return
        val localMember = db.sharedMemberDao().get(ledgerId, ledger.localMemberId)
        check(localMember?.joinOrder == 1) { "只有创建者可以解散共享账本" }
        SharedSyncEngine(context, db).syncLedger(ledgerId)
        check(db.syncQueueDao().count(ledgerId) == 0) { "仍有内容未上传，请联网同步后重试" }
        val password = SharedCredentials.load(context, ledger.uuid) ?: error("缺少 WebDAV 应用密码")
        val config = SharedWebDavClient.Config(ledger.webdavUrl, ledger.webdavUser, password)
        webDav.put(config, "${ledger.remotePath}/closed.json", gson.toJson(mapOf(
            "sharedBookId" to ledger.uuid,
            "dissolvedBy" to ledger.localMemberId,
            "dissolvedAt" to System.currentTimeMillis()
        )))
        exitKeepingLocalCopy(ledgerId, syncFirst = false)
    }

    suspend fun createInvite(ledgerId: Long, pin: String? = null): String {
        val ledger = db.sharedLedgerDao().getById(ledgerId) ?: error("共享账本不存在")
        val localMember = db.sharedMemberDao().get(ledgerId, ledger.localMemberId)
            ?: error("本机成员不存在")
        check(SharedInvitePolicy.canCreateInvite(localMember.joinOrder)) { "只有创建者可以邀请新成员" }
        val password = SharedCredentials.load(context, ledger.uuid) ?: error("缺少 WebDAV 应用密码")
        val config = SharedWebDavClient.Config(ledger.webdavUrl, ledger.webdavUser, password)
        val (_, remoteMember) = updateManifest(config, "${ledger.remotePath}/meta.json") { manifest ->
            require(manifest.sharedBookId == ledger.uuid) { "远端共享账本信息无效" }
            val invited = SharedInvitePolicy.newMember(manifest.members, UUID.randomUUID().toString())
            manifest.copy(members = (manifest.members + invited).sortedBy { it.joinOrder }) to invited
        }
        db.sharedMemberDao().insert(
            SharedMember(
                ledgerId = ledgerId,
                memberId = remoteMember.memberId,
                displayName = remoteMember.displayName,
                joinOrder = remoteMember.joinOrder,
                isLocal = false
            )
        )
        return encodeInvite(ledger, remoteMember, pin)
    }

    suspend fun inviteText(ledgerId: Long, memberId: String, pin: String? = null): String {
        val ledger = db.sharedLedgerDao().getById(ledgerId) ?: error("共享账本不存在")
        val localMember = db.sharedMemberDao().get(ledgerId, ledger.localMemberId)
            ?: error("本机成员不存在")
        check(SharedInvitePolicy.canCreateInvite(localMember.joinOrder)) { "只有创建者可以发送成员邀请" }
        val password = SharedCredentials.load(context, ledger.uuid) ?: error("缺少 WebDAV 应用密码")
        val config = SharedWebDavClient.Config(ledger.webdavUrl, ledger.webdavUser, password)
        val manifest = decodeManifest(webDav.get(config, "${ledger.remotePath}/meta.json"))
        require(manifest.sharedBookId == ledger.uuid && ManifestValidator.validate(manifest).isValid) {
            "远端共享账本信息无效"
        }
        val member = manifest.members.singleOrNull { it.memberId == memberId }
            ?: error("邀请成员不存在")
        require(member.joinOrder in 2..Manifest.MAX_MEMBER_COUNT) { "不能生成创建者身份邀请" }
        if (member.invitedAt != null) check(member.joinedAt == null) { "该成员已经加入" }
        return encodeInvite(ledger, member, pin)
    }

    suspend fun removeMember(ledgerId: Long, targetMemberId: String) {
        val ledger = db.sharedLedgerDao().getById(ledgerId) ?: error("共享账本不存在")
        val localMember = db.sharedMemberDao().get(ledgerId, ledger.localMemberId)
            ?: error("本机成员不存在")
        val target = db.sharedMemberDao().get(ledgerId, targetMemberId) ?: error("成员不存在")
        check(SharedInvitePolicy.canRemoveMember(localMember.joinOrder, remoteManifestMember(ledger, target))) {
            "只有创建者可以移除已加入的非创建者成员"
        }
        val password = SharedCredentials.load(context, ledger.uuid) ?: error("缺少 WebDAV 应用密码")
        val config = SharedWebDavClient.Config(ledger.webdavUrl, ledger.webdavUser, password)
        updateManifest(config, "${ledger.remotePath}/meta.json") { manifest ->
            require(manifest.sharedBookId == ledger.uuid) { "远端共享账本信息无效" }
            val member = manifest.members.singleOrNull { it.memberId == targetMemberId }
                ?: error("成员不存在")
            check(member.leftAt == null) { "该成员已退出" }
            check(member.joinOrder != SharedInvitePolicy.CREATOR_JOIN_ORDER) { "不能移除创建者" }
            manifest.copy(members = manifest.members.map {
                if (it.memberId == targetMemberId) it.copy(leftAt = System.currentTimeMillis()) else it
            }) to Unit
        }
        db.sharedMemberDao().delete(ledgerId, targetMemberId)
    }

    private suspend fun remoteManifestMember(ledger: SharedLedger, target: SharedMember): ManifestMember {
        val password = SharedCredentials.load(context, ledger.uuid)
        if (password != null) {
            runCatching {
                val config = SharedWebDavClient.Config(ledger.webdavUrl, ledger.webdavUser, password)
                val manifest = decodeManifest(webDav.get(config, "${ledger.remotePath}/meta.json"))
                manifest.members.singleOrNull { it.memberId == target.memberId }?.let { return it }
            }
        }
        return ManifestMember(target.memberId, target.displayName, target.joinOrder)
    }

    suspend fun previewMerge(invite: SharedInvite, password: String, existingBookName: String, ledgerKey: ByteArray? = null): SharedBillDedup.MergePreview {
        val config = SharedWebDavClient.Config(invite.webdavUrl, invite.webdavUser, password)
        val manifest = decodeManifest(webDav.get(config, "${invite.remotePath}/meta.json"))
        val localBills = db.billDao().getAllByBookName(existingBookName).filter { it.isShareable() }
        val remoteBills = fetchRemoteBillsForDedup(config, invite.remotePath, invite.ledgerId, manifest, ledgerKey)
        return SharedBillDedup.preview(localBills, remoteBills)
    }

    private suspend fun fetchRemoteBillsForDedup(
        config: SharedWebDavClient.Config,
        remotePath: String,
        ledgerUuid: String,
        manifest: Manifest,
        suppliedLedgerKey: ByteArray? = null
    ): List<Bill> {
        val ledgerKey = suppliedLedgerKey ?: SharedCredentials.loadLedgerKey(context, ledgerUuid)
        return SharedRemoteBillFetch.read(webDav, config, remotePath, ledgerUuid, manifest, ledgerKey)
    }

    suspend fun cancelInvite(ledgerId: Long, memberId: String) {
        val ledger = db.sharedLedgerDao().getById(ledgerId) ?: error("共享账本不存在")
        val localMember = db.sharedMemberDao().get(ledgerId, ledger.localMemberId)
            ?: error("本机成员不存在")
        check(SharedInvitePolicy.canCreateInvite(localMember.joinOrder)) { "只有创建者可以撤销成员邀请" }
        val bookName = db.bookDao().getById(ledger.bookId)?.name ?: ledger.name
        check(
            db.billDao().getAllByBookName(bookName).none {
                it.isShared && it.memberId == memberId
            }
        ) { "该席位保留了历史账单归属，无法撤销，请发送邀请供成员认领" }
        val password = SharedCredentials.load(context, ledger.uuid) ?: error("缺少 WebDAV 应用密码")
        val config = SharedWebDavClient.Config(ledger.webdavUrl, ledger.webdavUser, password)
        updateManifest(config, "${ledger.remotePath}/meta.json") { manifest ->
            require(manifest.sharedBookId == ledger.uuid) { "远端共享账本信息无效" }
            val invitedMember = manifest.members.singleOrNull { it.memberId == memberId }
                ?: error("邀请成员不存在")
            check(SharedInvitePolicy.canCancelInvite(invitedMember)) { "该邀请已被使用或属于旧版成员，不能撤销" }
            manifest.copy(members = manifest.members.filterNot { it.memberId == memberId }) to Unit
        }
        db.sharedMemberDao().delete(ledgerId, memberId)
    }

    suspend fun updateLocalMemberName(ledgerId: Long, displayName: String) {
        val ledger = db.sharedLedgerDao().getById(ledgerId) ?: error("共享账本不存在")
        val normalized = displayName.trim()
        require(normalized.isNotBlank()) { "请输入你的成员名称" }
        require(normalized.length <= Manifest.MAX_MEMBER_DISPLAY_NAME_LENGTH) { "成员名称过长" }
        val password = SharedCredentials.load(context, ledger.uuid) ?: error("缺少 WebDAV 应用密码")
        val config = SharedWebDavClient.Config(ledger.webdavUrl, ledger.webdavUser, password)
        updateManifest(config, "${ledger.remotePath}/meta.json") { manifest ->
            require(manifest.sharedBookId == ledger.uuid) { "远端共享账本信息无效" }
            require(manifest.members.any { it.memberId == ledger.localMemberId }) { "本机成员不存在" }
            manifest.copy(members = manifest.members.map { member ->
                if (member.memberId == ledger.localMemberId) {
                    member.copy(
                        displayName = normalized,
                        joinedAt = member.joinedAt ?: System.currentTimeMillis(),
                        profileId = member.profileId ?: UserProfileIdentity.getProfileId(context)
                    )
                } else member
            }) to Unit
        }
        db.sharedMemberDao().updateDisplayName(ledgerId, ledger.localMemberId, normalized)
        SharedSyncScheduler.enqueueNow(context)
    }

    suspend fun updateJianguoyunPassword(ledgerId: Long, password: String) {
        require(password.isNotBlank()) { "请输入 WebDAV 应用密码" }
        val ledger = db.sharedLedgerDao().getById(ledgerId) ?: error("共享账本不存在")
        val config = SharedWebDavClient.Config(ledger.webdavUrl, ledger.webdavUser, password)
        check(!webDav.exists(config, "${ledger.remotePath}/closed.json")) { "该共享账本已解散" }
        val manifest = decodeManifest(webDav.get(config, "${ledger.remotePath}/meta.json"))
        require(manifest.sharedBookId == ledger.uuid && ManifestValidator.validate(manifest).isValid) {
            "云端共享账本信息不匹配"
        }
        require(manifest.members.any { it.memberId == ledger.localMemberId && it.leftAt == null }) { "本机成员身份不在远端活跃成员中" }
        SharedCredentials.save(context, ledger.uuid, password)
        SharedSyncScheduler.enqueueFullNow(context)
    }

    /** 最后一个共享账本退出后取消残留的主任务与 15 秒安全网任务，停止空转。 */
    private suspend fun cancelPendingSyncIfNoSharedLedgers() {
        if (db.sharedLedgerDao().getAll().isEmpty()) {
            runCatching { SharedSyncScheduler.cancelPending(context) }
        }
    }

    private fun encodeInvite(ledger: SharedLedger, member: ManifestMember, pin: String? = null): String {        val password = SharedCredentials.load(context, ledger.uuid) ?: error("缺少 WebDAV 应用密码")
        val ledgerKey = SharedCredentials.loadLedgerKey(context, ledger.uuid)
        return InviteCodec.encodeBundle(
            InviteCodec.SharedInviteBundle(
                SharedInvite(
                    ledger.uuid, ledger.name, ledger.webdavUrl, ledger.webdavUser, ledger.remotePath,
                    member.memberId, member.displayName, member.joinOrder
                ),
                password, ledgerKey
            ),
            pin
        )
    }

    private suspend fun seedUniqueLocalHistory(
        ledgerId: Long,
        ledgerUuid: String,
        bookName: String,
        bookId: Long,
        memberId: String,
        remoteBills: List<Bill>,
        otherMemberProfileIds: Set<String> = emptySet()
    ) {
        val localBills = db.billDao().getAllByBookName(bookName).filter { it.isShareable() }
        if (localBills.isEmpty()) return
        val preview = SharedBillDedup.preview(localBills, remoteBills)
        val uniqueIds = preview.uniqueLocalBillIds
        val duplicateUnshared = localBills.filter { it.id !in uniqueIds && !it.isShared }
        if (duplicateUnshared.isNotEmpty()) {
            // R1-1: 判重可能有误（同一秒同金额同分类同备注的真实消费），删除前先入回收站，
            // 用户仍可在回收站里找回；这一步沿用调用方已开启的 db.withTransaction。
            val deletedAt = System.currentTimeMillis()
            db.deletedBillDao().insertAll(
                duplicateUnshared.map { billToDeletedBill(it, deletedAt = deletedAt) }
            )
            db.billDao().delete(duplicateUnshared)
        }
        // 不把明确归属其他活跃成员（例如创建者）的历史离线账单误归到本机成员名下上传。
        val unique = localBills.filter { bill ->
            bill.id in uniqueIds &&
                bill.ownerTag?.trim()?.takeIf(String::isNotEmpty)?.let { it !in otherMemberProfileIds } != false
        }
        val idMap = mutableMapOf<Long, String>()
        unique.forEach { idMap[it.id] = it.sharedId ?: UUID.randomUUID().toString() }
        unique.sortedBy { it.subType == Bill.SUBTYPE_REFUND }.forEach { old ->
            val entityId = idMap.getValue(old.id)
            val icon = old.cateIcon ?: com.taostudio.tapaccounting.CategoryIconHelper
                .findCategoryIcon(context, old.categoryName, old.type).takeIf { it.isNotBlank() }
            val bill = old.copy(sharedId = entityId, memberId = memberId, isShared = true, sharedRevision = 1,
                sharedDeviceId = DeviceIdManager.getDeviceId(context), relatedSharedId = old.relatedBillId?.let(idMap::get),
                ownerTag = null, ownerName = null)
                .copy(cateIcon = icon)
            db.billDao().updateBill(bill)
            enqueue(ledgerId, ledgerUuid, "bill", entityId, "create", 1, memberId, billPayload(bill))
        }
    }

    private suspend fun allocateSharedBills(
        bills: List<Bill>,
        members: List<ManifestMember>,
        reservedGroups: List<SharedOwnershipPolicy.ReservedOwnerGroup>,
        creatorMemberId: String,
        deviceId: String
    ): List<SharedBillAllocation> {
        val idMap = bills.associate { it.id to (it.sharedId ?: UUID.randomUUID().toString()) }
        val seatByTag = members.drop(1)
            .mapIndexed { index, seat -> reservedGroups[index].ownerTag to seat }
            .toMap()
        return bills.map { old ->
            val icon = old.cateIcon ?: com.taostudio.tapaccounting.CategoryIconHelper
                .findCategoryIcon(context, old.categoryName, old.type).takeIf { it.isNotBlank() }
            val tag = old.ownerTag?.trim()
            val seat = tag?.takeIf { it.isNotBlank() }?.let(seatByTag::get)
            if (seat == null) {
                SharedBillAllocation(old, idMap.getValue(old.id), creatorMemberId, null, null, icon, idMap, deviceId)
            } else {
                SharedBillAllocation(
                    bill = old,
                    entityId = idMap.getValue(old.id),
                    memberId = seat.memberId,
                    ownerTag = tag,
                    ownerName = seat.displayName.ifBlank { "成员${seat.joinOrder}" },
                    cateIcon = icon,
                    idMap = idMap,
                    deviceId = deviceId
                )
            }
        }
    }

    private suspend fun seedBudgetHistory(ledgerId: Long, ledgerUuid: String, bookId: Long, bookName: String, memberId: String) {
        db.budgetDao().getAllByBookId(bookId).forEach { old ->
            val slot = old.categoryName?.trim()?.lowercase().orEmpty().ifBlank { "__total__" }
            val entityId = old.sharedId ?: UUID.nameUUIDFromBytes("$ledgerUuid|${old.yearMonth}|$slot".toByteArray()).toString()
            val budget = old.copy(sharedId = entityId, revision = 1, isShared = true, sharedDeviceId = DeviceIdManager.getDeviceId(context))
            db.budgetDao().update(budget)
            Prefs.enableSharedBudgetDisplayDefaultsIfUnset(context, bookName)
            enqueue(ledgerId, ledgerUuid, "budget", entityId, "create", 1, memberId, SharedBudgetPayloadCodec.encode(budget))
        }
    }

    internal suspend fun enqueue(ledgerId: Long, ledgerUuid: String, type: String, entityId: String, action: String, revision: Long, memberId: String, payload: JsonObject?) {
        val op = Operation(UUID.randomUUID().toString(), action, type, entityId, revision, DeviceIdManager.getDeviceId(context), memberId, System.currentTimeMillis(), payload)
        val json = SharedOperationCodec.encode(op)
        val month = SimpleDateFormat("yyyy-MM", Locale.US).format(Date())
        db.syncOperationDao().insertIgnore(SyncOperation(op.operationId, ledgerId, type, entityId, action, revision, op.deviceId, memberId, json, op.timestamp))
        db.syncQueueDao().insertIgnore(SyncQueue(op.operationId, ledgerId, json, "/shared-ledger/$ledgerUuid/operations/$month/${op.deviceId}/${op.operationId}.json", op.timestamp))
    }

    private fun billPayload(bill: Bill) = gson.toJsonTree(bill.copy(id = 0, accountId = null, toAccountId = null, accountName = "", toAccountName = "", accountBalanceAfter = null, toAccountBalanceAfter = null)).asJsonObject
    internal fun decodeManifest(raw: String): Manifest {
        require(raw.length <= 131_072) { "远端共享账本信息过大" }
        val root = JsonParser.parseString(raw).asJsonObject
        require(StrictJsonParser.parseInt(root.get("schemaVersion"), "schemaVersion") != null)
        require(StrictJsonParser.parseLong(root.get("createdAt"), "createdAt") != null)
        root.getAsJsonArray("members").forEach {
            require(StrictJsonParser.parseInt(it.asJsonObject.get("joinOrder"), "joinOrder") != null)
        }
        return gson.fromJson(root, Manifest::class.java)
    }

    private fun <T> updateManifest(
        config: SharedWebDavClient.Config,
        path: String,
        transform: (Manifest) -> Pair<Manifest, T>
    ): Pair<Manifest, T> {
        repeat(3) { attempt ->
            val resource = webDav.getTextResource(config, path)
            val current = decodeManifest(resource.content)
            require(ManifestValidator.validate(current).isValid) { "远端共享账本信息无效" }
            val (updated, result) = transform(current)
            require(ManifestValidator.validate(updated).isValid) { "共享账本成员信息无效" }
            try {
                webDav.put(config, path, gson.toJson(updated), ifMatch = resource.etag)
                return updated to result
            } catch (error: WebDavHttpException) {
                if (error.statusCode != 412 || resource.etag.isNullOrBlank() || attempt == 2) throw error
            }
        }
        error("共享成员信息更新冲突，请重试")
    }
    private suspend fun uniqueBookName(name: String): String {
        if (db.bookDao().getByName(name) == null) return name
        var index = 2
        while (db.bookDao().getByName("$name ($index)") != null) index++
        return "$name ($index)"
    }

    companion object {
        const val JIANGUOYUN_WEBDAV_URL = "https://dav.jianguoyun.com/dav/"

        fun normalizeWebDavUrl(raw: String): String = CloudWebDavPresets.normalizeUrl(raw)

        fun webdavProviderLabel(url: String): String = CloudWebDavPresets.providerLabel(url)

        fun Bill.isShareable() =
            type in setOf(Bill.TYPE_EXPENSE, Bill.TYPE_INCOME) &&
                subType in setOf(Bill.SUBTYPE_NORMAL, Bill.SUBTYPE_REFUND)
    }
}

/**
 * 加入失败时按 memberId 精准合并回滚：只恢复本次 join 改写的目标席位，
 * 并补回被顺手释放的临时邀请席位，绝不覆盖其他成员在此期间产生的并发修改。
 */
internal fun mergeJoinRollbackMembers(
    current: List<ManifestMember>,
    previousTargetSeat: ManifestMember?,
    releasedInvitedSeat: ManifestMember?
): List<ManifestMember> {
    if (previousTargetSeat == null && releasedInvitedSeat == null) return current
    val merged = current.mapTo(mutableListOf()) { member ->
        if (previousTargetSeat != null && member.memberId == previousTargetSeat.memberId) {
            previousTargetSeat
        } else {
            member
        }
    }
    if (releasedInvitedSeat != null && merged.none { it.memberId == releasedInvitedSeat.memberId }) {
        merged += releasedInvitedSeat
        merged.sortBy { it.joinOrder }
    }
    return merged
}

/**
 * 合并已有账本前读取远端账单用于去重。
 *
 * 远端存在加密 head 时，任何密钥缺失、解密或校验失败都必须中止合并；
 * 静默返回空列表会把云端已有账单当成「独有账单」重复上传。
 */
internal object SharedRemoteBillFetch {
    fun read(
        webDav: SharedWebDavClient,
        config: SharedWebDavClient.Config,
        remotePath: String,
        ledgerUuid: String,
        manifest: Manifest,
        ledgerKey: ByteArray?
    ): List<Bill> {
        val remoteBills = mutableListOf<Bill>()
        // 已退出成员在云端的分片仍属于该共享账本历史账单；去重预检与合并必须包含全部成员，
        // 避免退出后再加入时把自己原本已在云端的账单当成“独有账单”重复上传。
        manifest.members.forEach { member ->
            val headPath = "$remotePath/members/${member.memberId}/head.json.enc"
            if (webDav.exists(config, headPath)) {
                if (ledgerKey == null) {
                    error("缺少共享账本加密密钥，无法读取云端账单去重")
                }
                val head = SharedV2Codec.decodePayload(
                    webDav.getBytes(config, headPath),
                    SharedMemberHead::class.java,
                    ledgerKey,
                    SharedV2Codec.headAad(ledgerUuid, member.memberId)
                )?.takeIf { SharedV2Codec.isValidHead(it, ledgerUuid, member.memberId) }
                    ?: error("云端成员账单校验失败，无法安全合并")
                head.months.keys.forEach { ym ->
                    val monthShard = SharedV2Codec.decodePayload(
                        webDav.getBytes(config, "$remotePath/members/${member.memberId}/months/$ym.enc"),
                        SharedMonthShard::class.java,
                        ledgerKey,
                        SharedV2Codec.monthAad(ledgerUuid, member.memberId, ym)
                    )?.takeIf { SharedV2Codec.isValidMonthShard(it, ledgerUuid, member.memberId, ym) }
                        ?: error("云端成员账单分片校验失败，无法安全合并")
                    remoteBills += monthShard.bills
                }
                return@forEach
            }
            // 兼容旧版：没有加密 head 时读取明文快照。
            val path = "$remotePath/snapshots/bills/${member.memberId}.json.gz"
            if (webDav.exists(config, path)) {
                SharedBillSnapshotCodec.decode(webDav.getBytes(config, path))?.let { snapshot ->
                    if (snapshot.ledgerId == ledgerUuid) remoteBills += snapshot.bills
                }
            }
        }
        return remoteBills
    }
}

/** 创建共享账本时对单条历史账单的归属分桶结果。 */
private data class SharedBillAllocation(
    val bill: Bill,
    val entityId: String,
    val memberId: String,
    val ownerTag: String?,
    val ownerName: String?,
    val cateIcon: String?,
    val idMap: Map<Long, String>,
    val deviceId: String
) {
    fun asShardBill(): Bill = bill.copy(
        sharedId = entityId,
        memberId = memberId,
        isShared = true,
        sharedRevision = 1,
        sharedDeviceId = deviceId,
        relatedSharedId = bill.relatedBillId?.let(idMap::get),
        ownerTag = ownerTag,
        ownerName = ownerName,
        cateIcon = cateIcon
    )
}

