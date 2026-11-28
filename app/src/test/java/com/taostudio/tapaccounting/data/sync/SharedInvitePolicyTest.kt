package com.taostudio.tapaccounting.data.sync

import com.taostudio.tapaccounting.data.sync.protocol.ManifestMember
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

class SharedInvitePolicyTest {
    @Test
    fun `creator invitation reserves the next member slot without assigning a name`() {
        val creator = ManifestMember(
            memberId = "123e4567-e89b-42d3-a456-426614174001",
            displayName = "小陶",
            joinOrder = 1
        )

        val invited = SharedInvitePolicy.newMember(
            existingMembers = listOf(creator),
            memberId = "123e4567-e89b-42d3-a456-426614174002",
            invitedAt = 100L
        )

        assertEquals(2, invited.joinOrder)
        assertEquals("", invited.displayName)
        assertEquals(100L, invited.invitedAt)
        assertEquals(null, invited.joinedAt)
    }

    @Test
    fun `only the creator can invite another member`() {
        assertTrue(SharedInvitePolicy.canCreateInvite(localJoinOrder = 1))
        assertFalse(SharedInvitePolicy.canCreateInvite(localJoinOrder = 2))
        assertFalse(SharedInvitePolicy.canCreateInvite(localJoinOrder = 5))
    }

    @Test
    fun `shared book cannot reserve more than five member slots`() {
        val members = (1..5).map { order ->
            ManifestMember(
                memberId = "123e4567-e89b-42d3-a456-42661417400$order",
                displayName = "成员$order",
                joinOrder = order
            )
        }

        assertThrows(IllegalStateException::class.java) {
            SharedInvitePolicy.newMember(
                existingMembers = members,
                memberId = "123e4567-e89b-42d3-a456-426614174099"
            )
        }
    }

    @Test
    fun `joining member chooses their own display name`() {
        val legacyInviteMember = ManifestMember(
            memberId = "123e4567-e89b-42d3-a456-426614174002",
            displayName = "邀请方以前填写的名字",
            joinOrder = 2
        )

        val joined = SharedInvitePolicy.joinWithName(legacyInviteMember, "  小林  ")

        assertEquals("小林", joined.displayName)
    }

    @Test
    fun `new invitation can only be claimed once`() {
        val pending = ManifestMember(
            memberId = "123e4567-e89b-42d3-a456-426614174002",
            displayName = "",
            joinOrder = 2,
            invitedAt = 100L
        )

        val joined = SharedInvitePolicy.joinWithName(pending, "小林", joinedAt = 200L)

        assertEquals(200L, joined.joinedAt)
        assertThrows(IllegalArgumentException::class.java) {
            SharedInvitePolicy.joinWithName(joined, "另一个设备", joinedAt = 300L)
        }
    }

    @Test
    fun `only a pending new invitation can be cancelled`() {
        val pending = ManifestMember(
            memberId = "123e4567-e89b-42d3-a456-426614174002",
            displayName = "",
            joinOrder = 2,
            invitedAt = 100L
        )
        val joined = pending.copy(displayName = "小林", joinedAt = 200L)
        val legacy = pending.copy(invitedAt = null)

        assertTrue(SharedInvitePolicy.canCancelInvite(pending))
        assertFalse(SharedInvitePolicy.canCancelInvite(joined))
        assertFalse(SharedInvitePolicy.canCancelInvite(legacy))
    }

    @Test
    fun `exited member frees the order for reuse`() {
        val creator = ManifestMember("123e4567-e89b-42d3-a456-426614174001", "小陶", 1)
        val exited = ManifestMember("123e4567-e89b-42d3-a456-426614174002", "小林", 2, leftAt = 100L)
        val invited = SharedInvitePolicy.newMember(listOf(creator, exited), "123e4567-e89b-42d3-a456-426614174003")
        assertEquals(2, invited.joinOrder)
    }

    @Test
    fun `exited seat cannot join and cannot cancel`() {
        val exited = ManifestMember("123e4567-e89b-42d3-a456-426614174002", "小林", 2, invitedAt = 100L, leftAt = 200L)
        assertThrows(IllegalArgumentException::class.java) { SharedInvitePolicy.joinWithName(exited, "小林") }
        assertFalse(SharedInvitePolicy.canCancelInvite(exited))
    }

    @Test
    fun `only creator can remove active non-creator`() {
        val target = ManifestMember("123e4567-e89b-42d3-a456-426614174002", "小林", 2, joinedAt = 100L)
        assertTrue(SharedInvitePolicy.canRemoveMember(1, target))
        assertFalse(SharedInvitePolicy.canRemoveMember(2, target))
        assertFalse(SharedInvitePolicy.canRemoveMember(1, ManifestMember("123e4567-e89b-42d3-a456-426614174001", "小陶", 1)))
        assertFalse(SharedInvitePolicy.canRemoveMember(1, target.copy(leftAt = 100L)))
    }

    @Test
    fun `reserved seat with a name and invitation is still a pending invite`() {
        val reserved = ManifestMember(
            memberId = "123e4567-e89b-42d3-a456-426614174002",
            displayName = "老婆",
            joinOrder = 2,
            invitedAt = 100L,
            profileId = "123e4567-e89b-42d3-a456-426614174099"
        )

        assertTrue(SharedInvitePolicy.isPendingInvite(reserved))
        assertFalse(SharedInvitePolicy.isPendingInvite(reserved.copy(joinedAt = 200L)))
        assertFalse(SharedInvitePolicy.isPendingInvite(reserved.copy(leftAt = 200L)))
        assertFalse(SharedInvitePolicy.isPendingInvite(reserved.copy(joinOrder = 1)))
    }

    @Test
    fun `legacy blank seat without invitedAt is still pending`() {
        val legacyBlank = ManifestMember(
            memberId = "123e4567-e89b-42d3-a456-426614174002",
            displayName = "",
            joinOrder = 2
        )
        assertTrue(SharedInvitePolicy.isPendingInvite(legacyBlank))
    }

    @Test
    fun `joinWithName stores the stable profileId`() {
        val pending = ManifestMember(
            memberId = "123e4567-e89b-42d3-a456-426614174002",
            displayName = "老婆",
            joinOrder = 2,
            invitedAt = 100L,
            profileId = "123e4567-e89b-42d3-a456-426614174088"
        )

        val joined = SharedInvitePolicy.joinWithName(
            pending,
            "小林",
            joinedAt = 200L,
            profileId = "  123e4567-e89b-42d3-a456-426614174099  "
        )
        assertEquals("123e4567-e89b-42d3-a456-426614174099", joined.profileId)
        assertEquals("小林", joined.displayName)
        assertEquals(200L, joined.joinedAt)

        val withoutNewProfile = SharedInvitePolicy.joinWithName(pending, "小林", joinedAt = 200L)
        assertEquals("123e4567-e89b-42d3-a456-426614174088", withoutNewProfile.profileId)
    }
}
