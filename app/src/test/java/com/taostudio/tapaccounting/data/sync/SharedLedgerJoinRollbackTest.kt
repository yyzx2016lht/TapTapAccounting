package com.taostudio.tapaccounting.data.sync

import com.taostudio.tapaccounting.data.sync.protocol.ManifestMember
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** join 失败回滚只按 memberId 精准恢复，不能冲掉并发加入的第三名成员。 */
class SharedLedgerJoinRollbackTest {

    @Test
    fun `回滚只恢复目标席位并补回释放的邀请席位`() {
        val invitedSeat = ManifestMember(
            memberId = "invite-seat",
            displayName = "",
            joinOrder = 3,
            invitedAt = 1_700_000_000_000L
        )
        val previousTargetSeat = ManifestMember(
            memberId = "invite-seat",
            displayName = "旧名字",
            joinOrder = 3,
            invitedAt = 1_700_000_000_001L
        )
        val joinedSeat = previousTargetSeat.copy(displayName = "小陶", joinedAt = 1_700_000_000_002L)
        val concurrentMember = ManifestMember(
            memberId = "concurrent",
            displayName = "并发加入的人",
            joinOrder = 4,
            joinedAt = 1_700_000_000_003L
        )

        val currentAfterFailedJoin = listOf(
            ManifestMember("creator", "创建者", 1),
            joinedSeat,
            concurrentMember
        )

        val restored = mergeJoinRollbackMembers(
            current = currentAfterFailedJoin,
            previousTargetSeat = previousTargetSeat,
            releasedInvitedSeat = invitedSeat
        )

        // 并发成员必须原样保留。
        assertTrue(restored.any { it == concurrentMember })
        // 目标席位恢复为 join 之前的状态。
        assertEquals(previousTargetSeat, restored.single { it.memberId == "invite-seat" })
        assertEquals(3, restored.size)
    }

    @Test
    fun `释放的邀请席位与目标席位不同时回滚会补回并按 joinOrder 排序`() {
        val releasedInvitedSeat = ManifestMember(
            memberId = "temp-invite",
            displayName = "",
            joinOrder = 2,
            invitedAt = 1_700_000_000_000L
        )
        val previousTargetSeat = ManifestMember(
            memberId = "history-seat",
            displayName = "历史成员",
            joinOrder = 3,
            joinedAt = 1_600_000_000_000L
        )
        val current = listOf(
            ManifestMember("creator", "创建者", 1),
            previousTargetSeat.copy(displayName = "被改过的名字"),
            ManifestMember("concurrent", "并发加入的人", 4)
        )

        val restored = mergeJoinRollbackMembers(current, previousTargetSeat, releasedInvitedSeat)

        assertEquals(listOf(1, 2, 3, 4), restored.map { it.joinOrder })
        assertEquals("历史成员", restored.single { it.memberId == "history-seat" }.displayName)
        assertTrue(restored.any { it.memberId == "temp-invite" })
        assertTrue(restored.any { it.memberId == "concurrent" })
    }
}
