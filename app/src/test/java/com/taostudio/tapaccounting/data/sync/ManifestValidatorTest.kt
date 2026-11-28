package com.taostudio.tapaccounting.data.sync

import com.taostudio.tapaccounting.data.sync.protocol.Manifest
import com.taostudio.tapaccounting.data.sync.protocol.ManifestMember
import com.taostudio.tapaccounting.data.sync.protocol.ManifestValidator
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test

class ManifestValidatorTest {
    @Test
    fun `new shared book can start with only its creator`() {
        val manifest = Manifest(
            sharedBookId = "123e4567-e89b-42d3-a456-426614174000",
            name = "家庭",
            createdAt = 1L,
            members = listOf(
                ManifestMember(
                    memberId = "123e4567-e89b-42d3-a456-426614174001",
                    displayName = "小陶",
                    joinOrder = 1
                )
            )
        )

        assertTrue(ManifestValidator.validate(manifest).isValid)
    }

    @Test
    fun `existing two member manifest remains valid`() {
        val manifest = Manifest(
            sharedBookId = "123e4567-e89b-42d3-a456-426614174000",
            name = "家庭",
            createdAt = 1L,
            members = listOf(
                ManifestMember("123e4567-e89b-42d3-a456-426614174001", "小陶", 1),
                ManifestMember("123e4567-e89b-42d3-a456-426614174002", "小林", 2)
            )
        )

        assertTrue(ManifestValidator.validate(manifest).isValid)
    }

    @Test
    fun `manifest must retain exactly one creator slot`() {
        val noCreator = Manifest(
            sharedBookId = "123e4567-e89b-42d3-a456-426614174000",
            name = "家庭",
            createdAt = 1L,
            members = listOf(
                ManifestMember("123e4567-e89b-42d3-a456-426614174002", "小林", 2)
            )
        )

        assertFalse(ManifestValidator.validate(noCreator).isValid)
    }

    @Test
    fun `member cannot join before their invitation was created`() {
        val manifest = Manifest(
            sharedBookId = "123e4567-e89b-42d3-a456-426614174000",
            name = "家庭",
            createdAt = 1L,
            members = listOf(
                ManifestMember("123e4567-e89b-42d3-a456-426614174001", "小陶", 1),
                ManifestMember(
                    memberId = "123e4567-e89b-42d3-a456-426614174002",
                    displayName = "小林",
                    joinOrder = 2,
                    invitedAt = 200L,
                    joinedAt = 100L
                )
            )
        )

        assertFalse(ManifestValidator.validate(manifest).isValid)
    }

    @Test
    fun `manifest accepts at most five members`() {
        fun manifestWith(count: Int) = Manifest(
            sharedBookId = "123e4567-e89b-42d3-a456-426614174000",
            name = "家庭",
            createdAt = 1L,
            members = (1..count).map { order ->
                ManifestMember(
                    memberId = "123e4567-e89b-42d3-a456-42661417400$order",
                    displayName = "成员$order",
                    joinOrder = order
                )
            }
        )

        assertTrue(ManifestValidator.validate(manifestWith(5)).isValid)
        assertFalse(ManifestValidator.validate(manifestWith(6)).isValid)
    }

    @Test
    fun `exited member frees the slot and fails join`() {
        val manifest = Manifest(
            sharedBookId = "123e4567-e89b-42d3-a456-426614174000",
            name = "家庭",
            createdAt = 1L,
            members = listOf(
                ManifestMember("123e4567-e89b-42d3-a456-426614174001", "小陶", 1),
                ManifestMember("123e4567-e89b-42d3-a456-426614174002", "小林", 2, leftAt = 100L)
            )
        )
        assertTrue(ManifestValidator.validate(manifest).isValid)
    }

    @Test
    fun `archived history beyond cap is rejected`() {
        val members = (1..5).map { order ->
            ManifestMember(
                memberId = "123e4567-e89b-42d3-a456-42661417400$order",
                displayName = "成员$order",
                joinOrder = if (order <= 2) order else 2,
                leftAt = if (order > 2) 100L else null
            )
        } + (6..31).map { i ->
            ManifestMember(
                memberId = java.util.UUID.randomUUID().toString(),
                displayName = "归档$i",
                joinOrder = 2,
                leftAt = 100L
            )
        }
        val manifest = Manifest(
            sharedBookId = "123e4567-e89b-42d3-a456-426614174000",
            name = "家庭",
            createdAt = 1L,
            members = members
        )
        assertFalse(ManifestValidator.validate(manifest).isValid)
    }

    @Test
    fun `member profileId is optional but must be a non blank bounded id`() {
        fun manifestWith(profileId: String?) = Manifest(
            sharedBookId = "123e4567-e89b-42d3-a456-426614174000",
            name = "家庭",
            createdAt = 1L,
            members = listOf(
                ManifestMember(
                    memberId = "123e4567-e89b-42d3-a456-426614174001",
                    displayName = "小陶",
                    joinOrder = 1,
                    profileId = profileId
                )
            )
        )

        assertTrue(ManifestValidator.validate(manifestWith(null)).isValid)
        assertTrue(
            ManifestValidator.validate(
                manifestWith("123e4567-e89b-42d3-a456-426614174099")
            ).isValid
        )
        assertFalse(ManifestValidator.validate(manifestWith("")).isValid)
        assertFalse(ManifestValidator.validate(manifestWith("   ")).isValid)
        assertFalse(ManifestValidator.validate(manifestWith("p".repeat(65))).isValid)
    }
}
