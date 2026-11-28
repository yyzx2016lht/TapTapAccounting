package com.taostudio.tapaccounting.data.sync

import com.taostudio.tapaccounting.data.sync.protocol.Manifest
import com.taostudio.tapaccounting.data.sync.protocol.ManifestMember

object SharedInvitePolicy {
    const val CREATOR_JOIN_ORDER = 1

    fun canCreateInvite(localJoinOrder: Int): Boolean = localJoinOrder == CREATOR_JOIN_ORDER

    fun canCancelInvite(member: ManifestMember): Boolean =
        member.joinOrder in 2..Manifest.MAX_MEMBER_COUNT &&
            member.invitedAt != null &&
            member.joinedAt == null &&
            member.leftAt == null

    /** 待加入席位：有邀请时间或还是空白席位，且尚未真正加入、未退出。 */
    fun isPendingInvite(member: ManifestMember): Boolean =
        member.joinOrder in 2..Manifest.MAX_MEMBER_COUNT &&
            member.leftAt == null &&
            member.joinedAt == null &&
            (member.invitedAt != null || member.displayName.isBlank())

    fun newMember(
        existingMembers: List<ManifestMember>,
        memberId: String,
        invitedAt: Long = System.currentTimeMillis()
    ): ManifestMember {
        val usedOrders = existingMembers.filter { it.leftAt == null }.mapTo(mutableSetOf()) { it.joinOrder }
        val nextOrder = (2..Manifest.MAX_MEMBER_COUNT).firstOrNull { it !in usedOrders }
            ?: error("共享账本成员已满")
        return ManifestMember(
            memberId = memberId,
            displayName = "",
            joinOrder = nextOrder,
            invitedAt = invitedAt
        )
    }

    fun joinWithName(
        invitedMember: ManifestMember,
        displayName: String,
        joinedAt: Long = System.currentTimeMillis(),
        profileId: String? = null
    ): ManifestMember {
        require(invitedMember.joinOrder in 2..Manifest.MAX_MEMBER_COUNT) { "创建者身份不能通过成员邀请加入" }
        require(invitedMember.leftAt == null) { "该邀请席位已失效" }
        if (invitedMember.invitedAt != null) {
            require(invitedMember.joinedAt == null) { "该邀请已被使用" }
        }
        val normalizedName = displayName.trim()
        require(normalizedName.isNotBlank()) { "请输入你的成员名称" }
        require(normalizedName.length <= Manifest.MAX_MEMBER_DISPLAY_NAME_LENGTH) { "成员名称过长" }
        return invitedMember.copy(
            displayName = normalizedName,
            joinedAt = joinedAt,
            profileId = profileId?.trim()?.takeIf { it.isNotBlank() } ?: invitedMember.profileId
        )
    }

    fun canRemoveMember(localJoinOrder: Int, target: ManifestMember): Boolean =
        localJoinOrder == CREATOR_JOIN_ORDER && target.joinOrder != CREATOR_JOIN_ORDER && target.leftAt == null
}
