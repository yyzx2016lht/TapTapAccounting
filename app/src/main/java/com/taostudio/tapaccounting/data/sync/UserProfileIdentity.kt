package com.taostudio.tapaccounting.data.sync

import android.content.Context
import com.taostudio.tapaccounting.data.local.entity.Bill
import com.taostudio.tapaccounting.data.sync.protocol.Manifest
import com.taostudio.tapaccounting.data.sync.protocol.ManifestMember
import com.taostudio.tapaccounting.data.sync.protocol.Operation
import org.json.JSONArray
import java.util.UUID

/**
 * 本机稳定个人身份编号。
 *
 * 与 [com.taostudio.tapaccounting.Prefs] / RestorePreferencesTransaction 共用 `flip_prefs`，
 * 因此备份恢复事务回滚时也会一起回滚。`profileId` 不随共享账本/成员席位变化，换云重建账本后
 * 仍可用它认出“这些历史账单是我记的”。
 */
object UserProfileIdentity {
    private const val PREFS_NAME = "flip_prefs"
    const val KEY_PROFILE_ID = "shared_profile_id_v1"
    const val KEY_KNOWN_PROFILE_IDS = "shared_known_profile_ids_v1"

    private const val MAX_KNOWN_IDS = 20
    private const val MAX_ID_LENGTH = 64

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun getProfileId(context: Context): String {
        val store = prefs(context)
        val existing = store.getString(KEY_PROFILE_ID, null)?.trim()
        if (!existing.isNullOrBlank() && Operation.UUID_PATTERN.matches(existing)) return existing
        val created = UUID.randomUUID().toString()
        store.edit().putString(KEY_PROFILE_ID, created).commit()
        return created
    }

    fun getKnownIds(context: Context): Set<String> {
        val result = linkedSetOf(getProfileId(context))
        result += readKnownIds(prefs(context))
        return result
    }

    fun rememberId(context: Context, id: String?) {
        val normalized = id?.trim().orEmpty()
        if (normalized.isEmpty() || normalized.length > MAX_ID_LENGTH) return
        if (normalized == getProfileId(context)) return
        val store = prefs(context)
        val existing = readKnownIds(store)
        if (existing.contains(normalized)) return
        val updated = (listOf(normalized) + existing).take(MAX_KNOWN_IDS)
        writeKnownIds(store, updated)
    }

    fun exportKnownIdsJson(context: Context): String =
        JSONArray(readKnownIds(prefs(context))).toString()

    fun restoreFromBackup(
        context: Context,
        backupProfileId: String?,
        backupKnownIdsJson: String?
    ) {
        val store = prefs(context)
        val currentProfileId = store.getString(KEY_PROFILE_ID, null)?.trim()
        val validBackupProfileId = backupProfileId?.trim()
            ?.takeIf { Operation.UUID_PATTERN.matches(it) }

        val merged = LinkedHashSet<String>()
        merged += readKnownIds(store)
        if (validBackupProfileId != null &&
            !currentProfileId.isNullOrBlank() &&
            currentProfileId != validBackupProfileId
        ) {
            merged += currentProfileId
        }
        merged += parseKnownIds(backupKnownIdsJson)
        if (validBackupProfileId != null) merged.remove(validBackupProfileId)
        val known = merged.take(MAX_KNOWN_IDS)

        val editor = store.edit()
        if (validBackupProfileId != null) {
            editor.putString(KEY_PROFILE_ID, validBackupProfileId)
        }
        editor.putString(KEY_KNOWN_PROFILE_IDS, JSONArray(known).toString())
        editor.commit()
    }

    private fun readKnownIds(store: android.content.SharedPreferences): List<String> =
        parseKnownIds(store.getString(KEY_KNOWN_PROFILE_IDS, null))

    private fun parseKnownIds(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            buildList {
                for (index in 0 until array.length()) {
                    val value = array.optString(index).trim()
                    if (value.isNotEmpty() &&
                        value.length <= MAX_ID_LENGTH &&
                        !contains(value)
                    ) {
                        add(value)
                    }
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun writeKnownIds(
        store: android.content.SharedPreferences,
        ids: List<String>
    ) {
        store.edit()
            .putString(KEY_KNOWN_PROFILE_IDS, JSONArray(ids).toString())
            .commit()
    }
}

/**
 * 纯 Kotlin 的共享归属策略，方便 JVM 单测。
 *
 * 创建共享账本时，把“历史上由外部成员记的账单”按 ownerTag 聚合成预留席位；加入时再用本机
 * knownIds 自动匹配/列出可认领席位。
 */
object SharedOwnershipPolicy {
    data class ReservedOwnerGroup(
        val ownerTag: String,
        val ownerName: String,
        val billCount: Int
    )

    data class JoinSeatResolution(
        val autoMatchedSeat: ManifestMember?,
        val claimableSeats: List<ManifestMember>,
        val inviteTargetSeat: ManifestMember
    )

    fun extractReservedOwnerGroups(
        bills: List<Bill>,
        localKnownIds: Set<String>,
        maxSlots: Int = Manifest.MAX_MEMBER_COUNT - 1
    ): List<ReservedOwnerGroup> {
        if (maxSlots <= 0) return emptyList()
        val known = localKnownIds.mapTo(hashSetOf()) { it.trim() }
        val grouped = bills.asSequence()
            .filter { SharedLedgerService.run { it.isShareable() } }
            .mapNotNull { bill ->
                val tag = bill.ownerTag?.trim()
                if (tag.isNullOrBlank() || tag in known) null else tag to bill
            }
            .groupBy({ it.first }, { it.second })

        return grouped.map { (tag, group) ->
            val latestTime = group.maxOf { it.time }
            val ownerName = group.asSequence()
                .sortedByDescending { it.time }
                .mapNotNull { it.ownerName?.trim()?.takeIf(String::isNotEmpty) }
                .firstOrNull()
                .orEmpty()
                .take(Manifest.MAX_MEMBER_DISPLAY_NAME_LENGTH)
            Triple(ReservedOwnerGroup(tag, ownerName, group.size), latestTime, tag)
        }
            .sortedWith(
                compareByDescending<Triple<ReservedOwnerGroup, Long, String>> { it.first.billCount }
                    .thenByDescending { it.second }
                    .thenBy { it.third }
            )
            .take(maxSlots)
            .map { it.first }
    }

    fun resolveJoinSeats(
        manifest: Manifest,
        inviteMemberId: String,
        localKnownIds: Set<String>
    ): JoinSeatResolution {
        val inviteTargetSeat = manifest.members.singleOrNull { it.memberId == inviteMemberId }
            ?: error("邀请成员不存在")
        val known = localKnownIds.mapTo(hashSetOf()) { it.trim() }
        val unclaimedReserved = manifest.members.filter { member ->
            SharedInvitePolicy.isPendingInvite(member) &&
                member.profileId?.trim()?.isNotEmpty() == true
        }
        // 已退出成员的历史席位：leftAt != null，但 joinedAt 与 profileId 仍保留，可凭本机 knownIds 重认领。
        val departedSeats = manifest.members.filter { member ->
            member.joinOrder in 2..Manifest.MAX_MEMBER_COUNT && member.leftAt != null
        }
        fun matches(member: ManifestMember): Boolean =
            member.profileId?.trim()?.let { it in known } == true ||
                member.memberId.trim() in known

        // 先匹配仍在预留中的席位，再匹配已退出的席位（多个命中时以最近退出者优先）。
        val autoMatched = unclaimedReserved.firstOrNull {
            it.memberId == inviteTargetSeat.memberId && matches(it)
        } ?: unclaimedReserved.firstOrNull(::matches)
            ?: departedSeats.filter(::matches).maxByOrNull { it.leftAt ?: 0L }
        if (autoMatched != null) {
            return JoinSeatResolution(
                autoMatchedSeat = autoMatched,
                claimableSeats = emptyList(),
                inviteTargetSeat = inviteTargetSeat
            )
        }

        val claimable = unclaimedReserved.sortedBy {
            if (it.memberId == inviteTargetSeat.memberId) 0 else 1
        }
        return JoinSeatResolution(
            autoMatchedSeat = null,
            claimableSeats = claimable,
            inviteTargetSeat = inviteTargetSeat
        )
    }
}
