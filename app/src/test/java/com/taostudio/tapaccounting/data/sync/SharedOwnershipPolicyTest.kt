package com.taostudio.tapaccounting.data.sync

import com.taostudio.tapaccounting.data.local.entity.Bill
import com.taostudio.tapaccounting.data.sync.protocol.Manifest
import com.taostudio.tapaccounting.data.sync.protocol.ManifestMember
import com.taostudio.tapaccounting.data.sync.protocol.ManifestValidator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SharedOwnershipPolicyTest {

    private fun bill(
        ownerTag: String?,
        ownerName: String? = null,
        time: Long = 1L,
        type: Int = Bill.TYPE_EXPENSE,
        subType: Int = Bill.SUBTYPE_NORMAL
    ) = Bill(
        type = type,
        subType = subType,
        amount = 1.0,
        time = time,
        ownerTag = ownerTag,
        ownerName = ownerName
    )

    @Test
    fun `reserved groups skip known ids and non shareable bills and sort by count then recency`() {
        val bills = listOf(
            bill("tag-a", "阿A", 100L),
            bill("tag-a", null, 200L),
            bill("tag-b", "阿B", 300L),
            bill("tag-b", "阿B", 200L),
            bill("tag-b", "阿B", 100L),
            bill("tag-local", "我", 400L),
            bill("tag-transfer", "转账", 500L, type = Bill.TYPE_TRANSFER),
            bill(null, null, 600L)
        )

        val groups = SharedOwnershipPolicy.extractReservedOwnerGroups(
            bills = bills,
            localKnownIds = setOf("tag-local")
        )

        assertEquals(listOf("tag-b", "tag-a"), groups.map { it.ownerTag })
        assertEquals(listOf(3, 2), groups.map { it.billCount })
        // 最新一条 ownerName 为空时回退到组内最近的非空昵称。
        assertEquals("阿A", groups.single { it.ownerTag == "tag-a" }.ownerName)
        assertEquals("阿B", groups.single { it.ownerTag == "tag-b" }.ownerName)
    }

    @Test
    fun `reserved groups are capped at four slots`() {
        val bills = (1..6).flatMap { index ->
            (1..index).map { bill("tag-$index", "成员$index") }
        }

        val groups = SharedOwnershipPolicy.extractReservedOwnerGroups(
            bills = bills,
            localKnownIds = emptySet()
        )

        assertEquals(4, groups.size)
        assertEquals(listOf(6, 5, 4, 3), groups.map { it.billCount })
    }

    @Test
    fun `reserved owner name is truncated to manifest display limit`() {
        val longName = "很长的成员昵称".repeat(10)
        val groups = SharedOwnershipPolicy.extractReservedOwnerGroups(
            bills = listOf(bill("tag-a", longName)),
            localKnownIds = emptySet()
        )

        assertEquals(Manifest.MAX_MEMBER_DISPLAY_NAME_LENGTH, groups.single().ownerName.length)
    }

    private val creator = ManifestMember(
        memberId = "123e4567-e89b-42d3-a456-426614174001",
        displayName = "小陶",
        joinOrder = 1,
        joinedAt = 1L
    )
    private val blankInvite = ManifestMember(
        memberId = "123e4567-e89b-42d3-a456-426614174002",
        displayName = "",
        joinOrder = 2,
        invitedAt = 100L
    )
    private val reservedA = ManifestMember(
        memberId = "123e4567-e89b-42d3-a456-426614174003",
        displayName = "老婆",
        joinOrder = 3,
        invitedAt = 100L,
        profileId = "123e4567-e89b-42d3-a456-426614174093"
    )
    private val reservedB = ManifestMember(
        memberId = "123e4567-e89b-42d3-a456-426614174004",
        displayName = "老公",
        joinOrder = 4,
        invitedAt = 100L,
        profileId = "123e4567-e89b-42d3-a456-426614174094"
    )

    private fun manifest(vararg extra: ManifestMember) = Manifest(
        sharedBookId = "123e4567-e89b-42d3-a456-426614174000",
        name = "家庭",
        createdAt = 1L,
        members = listOf(creator, blankInvite) + extra
    )

    @Test
    fun `known profile id auto claims the reserved seat even when invite points elsewhere`() {
        val resolution = SharedOwnershipPolicy.resolveJoinSeats(
            manifest = manifest(reservedA, reservedB),
            inviteMemberId = blankInvite.memberId,
            localKnownIds = setOf(reservedA.profileId!!)
        )

        assertEquals(reservedA.memberId, resolution.autoMatchedSeat?.memberId)
        assertTrue(resolution.claimableSeats.isEmpty())
    }

    @Test
    fun `auto claim works regardless of the reserved display name`() {
        val renamed = reservedA.copy(displayName = "完全不同的昵称")
        val resolution = SharedOwnershipPolicy.resolveJoinSeats(
            manifest = manifest(renamed, reservedB),
            inviteMemberId = reservedB.memberId,
            localKnownIds = setOf(reservedA.profileId!!)
        )

        assertEquals(reservedA.memberId, resolution.autoMatchedSeat?.memberId)
    }

    @Test
    fun `unmatched invite lists claimable seats with the invite target first`() {
        val resolution = SharedOwnershipPolicy.resolveJoinSeats(
            manifest = manifest(reservedA, reservedB),
            inviteMemberId = reservedB.memberId,
            localKnownIds = emptySet()
        )

        assertNull(resolution.autoMatchedSeat)
        assertEquals(
            listOf(reservedB.memberId, reservedA.memberId),
            resolution.claimableSeats.map { it.memberId }
        )
    }

    @Test
    fun `joined and exited seats are not claimable`() {
        val joined = reservedA.copy(joinedAt = 200L)
        val exited = reservedB.copy(leftAt = 200L)
        val resolution = SharedOwnershipPolicy.resolveJoinSeats(
            manifest = manifest(joined, exited),
            inviteMemberId = blankInvite.memberId,
            localKnownIds = emptySet()
        )

        assertNull(resolution.autoMatchedSeat)
        assertTrue(resolution.claimableSeats.isEmpty())
    }

    @Test
    fun `departed seat is auto reclaimed by profile id`() {
        val exited = reservedA.copy(joinedAt = 50L, leftAt = 200L)
        val resolution = SharedOwnershipPolicy.resolveJoinSeats(
            manifest = manifest(exited, reservedB),
            inviteMemberId = blankInvite.memberId,
            localKnownIds = setOf(reservedA.profileId!!)
        )

        assertEquals(exited.memberId, resolution.autoMatchedSeat?.memberId)
        assertTrue(resolution.claimableSeats.isEmpty())
    }

    @Test
    fun `departed seat is auto reclaimed by member id`() {
        val exited = reservedA.copy(joinedAt = 50L, leftAt = 200L)
        val resolution = SharedOwnershipPolicy.resolveJoinSeats(
            manifest = manifest(exited, reservedB),
            inviteMemberId = blankInvite.memberId,
            localKnownIds = setOf(exited.memberId)
        )

        assertEquals(exited.memberId, resolution.autoMatchedSeat?.memberId)
    }

    @Test
    fun `departed seat reclaim prefers the most recently exited seat`() {
        val older = reservedA.copy(joinedAt = 50L, leftAt = 200L)
        val newer = reservedB.copy(joinedAt = 60L, leftAt = 300L)
        val resolution = SharedOwnershipPolicy.resolveJoinSeats(
            manifest = manifest(older, newer),
            inviteMemberId = blankInvite.memberId,
            localKnownIds = setOf(reservedA.profileId!!, reservedB.profileId!!)
        )

        assertEquals(newer.memberId, resolution.autoMatchedSeat?.memberId)
    }

    @Test
    fun `reclaiming a departed seat clears leftAt and refreshes identity`() {
        val exited = reservedA.copy(joinedAt = 50L, leftAt = 200L)
        val newProfileId = "123e4567-e89b-42d3-a456-426614174095"

        val joined = SharedInvitePolicy.joinWithName(
            exited,
            "新昵称",
            joinedAt = 300L,
            profileId = newProfileId,
            allowReclaimDeparted = true
        )

        assertNull(joined.leftAt)
        assertEquals("新昵称", joined.displayName)
        assertEquals(300L, joined.joinedAt)
        assertEquals(newProfileId, joined.profileId)
    }

    @Test
    fun `reclaiming borrowed order when old order is taken keeps manifest valid`() {
        val departed = reservedA.copy(joinedAt = 50L, leftAt = 200L, joinOrder = 3)
        val activeOther = ManifestMember(
            memberId = "123e4567-e89b-42d3-a456-426614174005",
            displayName = "阿C",
            joinOrder = 3,
            joinedAt = 150L
        )
        val withConflict = manifest(departed, activeOther)

        val resolution = SharedOwnershipPolicy.resolveJoinSeats(
            manifest = withConflict,
            inviteMemberId = blankInvite.memberId,
            localKnownIds = setOf(departed.profileId!!)
        )
        val target = requireNotNull(resolution.autoMatchedSeat)
        assertEquals(departed.memberId, target.memberId)

        // 旧 joinOrder 已被 activeOther 占用，认领时借用空白邀请席位的 joinOrder。
        val joined = SharedInvitePolicy.joinWithName(
            target,
            "老婆",
            joinedAt = 300L,
            profileId = departed.profileId,
            allowReclaimDeparted = true,
            reassignedJoinOrder = blankInvite.joinOrder
        )
        val updated = withConflict.copy(
            members = withConflict.members
                .map { if (it.memberId == joined.memberId) joined else it }
                .filterNot { it.memberId == blankInvite.memberId }
        )

        assertEquals(blankInvite.joinOrder, joined.joinOrder)
        assertNull(joined.leftAt)
        assertTrue(ManifestValidator.validate(updated).isValid)
    }
}
