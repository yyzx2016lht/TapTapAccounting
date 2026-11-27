package com.taostudio.tapaccounting.data.repository

import com.taostudio.tapaccounting.data.local.entity.Bill
import com.taostudio.tapaccounting.data.local.entity.Budget
import com.taostudio.tapaccounting.data.local.entity.Category
import com.taostudio.tapaccounting.data.local.entity.RecurringFrequency
import com.taostudio.tapaccounting.data.local.entity.RecurringPattern
import com.taostudio.tapaccounting.data.local.entity.RecurringStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CategoryOverwriteRestoreTest {

    @Test
    fun `orderCategoriesForRebuild places parents before children even when incoming is reversed`() {
        val childExpense = Category(id = 12, name = "早餐", type = Bill.TYPE_EXPENSE, parentId = 10, sortOrder = 2)
        val rootExpense = Category(id = 10, name = "餐饮", type = Bill.TYPE_EXPENSE, parentId = null, sortOrder = 1)
        val childIncome = Category(id = 22, name = "年终奖", type = Bill.TYPE_INCOME, parentId = 20, sortOrder = 1)
        val rootIncome = Category(id = 20, name = "工资", type = Bill.TYPE_INCOME, parentId = null, sortOrder = 0)

        val ordered = BackupRepository.orderCategoriesForRebuild(
            listOf(childExpense, childIncome, rootExpense, rootIncome)
        )

        assertEquals(listOf(10L, 20L, 12L, 22L), ordered.map { it.id })
    }

    @Test
    fun `orderCategoriesForRebuild handles parent cycle without infinite loop`() {
        val a = Category(id = 1, name = "A", type = Bill.TYPE_EXPENSE, parentId = 2)
        val b = Category(id = 2, name = "B", type = Bill.TYPE_EXPENSE, parentId = 1)

        val ordered = BackupRepository.orderCategoriesForRebuild(listOf(a, b))

        assertEquals(2, ordered.size)
    }

    @Test
    fun `rebuilding categories with id remap preserves hierarchy sortOrder iconId and duplicate leaf names`() {
        val incoming = listOf(
            Category(id = 101, name = "药品", type = Bill.TYPE_EXPENSE, parentId = 100, iconId = "pet_drug", sortOrder = 3),
            Category(id = 201, name = "药品", type = Bill.TYPE_EXPENSE, parentId = 200, iconId = "med_drug", sortOrder = 4),
            Category(id = 100, name = "宠物", type = Bill.TYPE_EXPENSE, parentId = null, iconId = "pet", sortOrder = 1),
            Category(id = 200, name = "医疗", type = Bill.TYPE_EXPENSE, parentId = null, iconId = "medical", sortOrder = 2)
        )

        var nextId = 1000L
        val categoryIdMap = mutableMapOf<Long, Long>()
        val rebuilt = BackupRepository.orderCategoriesForRebuild(incoming).map { category ->
            val parentId = category.parentId?.let { categoryIdMap[it] }
            val newId = ++nextId
            categoryIdMap[category.id] = newId
            category.copy(id = newId, parentId = parentId)
        }

        val pet = rebuilt.single { it.name == "宠物" }
        val medical = rebuilt.single { it.name == "医疗" }
        val petDrug = rebuilt.single { it.iconId == "pet_drug" }
        val medicalDrug = rebuilt.single { it.iconId == "med_drug" }

        assertNull(pet.parentId)
        assertNull(medical.parentId)
        assertEquals(pet.id, petDrug.parentId)
        assertEquals(medical.id, medicalDrug.parentId)
        assertEquals(1, pet.sortOrder)
        assertEquals(3, petDrug.sortOrder)
        assertEquals(4, medicalDrug.sortOrder)
    }

    @Test
    fun `relinkBudgetAfterCategoryRebuild updates categoryId and categoryKey by display path`() {
        val newCategories = listOf(
            Category(id = 10, name = "宠物", type = Bill.TYPE_EXPENSE),
            Category(id = 11, name = "药品", type = Bill.TYPE_EXPENSE, parentId = 10),
            Category(id = 20, name = "医疗", type = Bill.TYPE_EXPENSE),
            Category(id = 21, name = "药品", type = Bill.TYPE_EXPENSE, parentId = 20)
        )
        val staleBudget = budget(categoryId = 999L, categoryKey = 999L, categoryName = "宠物 - 药品")

        val updated = BackupRepository.relinkBudgetAfterCategoryRebuild(staleBudget, newCategories)

        assertEquals(11L, updated?.categoryId)
        assertEquals(11L, updated?.categoryKey)
    }

    @Test
    fun `relinkBudgetAfterCategoryRebuild skips total budget matching slot ambiguous and blank names`() {
        val newCategories = listOf(
            Category(id = 10, name = "宠物", type = Bill.TYPE_EXPENSE),
            Category(id = 11, name = "药品", type = Bill.TYPE_EXPENSE, parentId = 10),
            Category(id = 20, name = "医疗", type = Bill.TYPE_EXPENSE),
            Category(id = 21, name = "药品", type = Bill.TYPE_EXPENSE, parentId = 20)
        )

        assertNull(
            BackupRepository.relinkBudgetAfterCategoryRebuild(
                budget(categoryId = null, categoryKey = Budget.TOTAL_CATEGORY_KEY, categoryName = null),
                newCategories
            )
        )
        assertNull(
            BackupRepository.relinkBudgetAfterCategoryRebuild(
                budget(categoryId = 11L, categoryKey = 11L, categoryName = "宠物 - 药品"),
                newCategories
            )
        )
        assertNull(
            BackupRepository.relinkBudgetAfterCategoryRebuild(
                budget(categoryId = 999L, categoryKey = 999L, categoryName = "药品"),
                newCategories
            )
        )
        assertNull(
            BackupRepository.relinkBudgetAfterCategoryRebuild(
                budget(categoryId = 999L, categoryKey = 999L, categoryName = "  "),
                newCategories
            )
        )
    }

    @Test
    fun `relinkPatternAfterCategoryRebuild resolves by billType and path`() {
        val newCategories = listOf(
            Category(id = 10, name = "宠物", type = Bill.TYPE_EXPENSE),
            Category(id = 11, name = "药品", type = Bill.TYPE_EXPENSE, parentId = 10),
            Category(id = 30, name = "红包", type = Bill.TYPE_EXPENSE),
            Category(id = 31, name = "红包", type = Bill.TYPE_INCOME)
        )
        val expensePattern = pattern(billType = Bill.TYPE_EXPENSE, categoryId = 999L, categoryName = "宠物 - 药品")
        val incomePattern = pattern(billType = Bill.TYPE_INCOME, categoryId = 30L, categoryName = "红包")
        val alreadyLinked = pattern(billType = Bill.TYPE_EXPENSE, categoryId = 11L, categoryName = "宠物 - 药品")

        assertEquals(
            11L,
            BackupRepository.relinkPatternAfterCategoryRebuild(expensePattern, newCategories)?.categoryId
        )
        assertEquals(
            31L,
            BackupRepository.relinkPatternAfterCategoryRebuild(incomePattern, newCategories)?.categoryId
        )
        assertNull(BackupRepository.relinkPatternAfterCategoryRebuild(alreadyLinked, newCategories))
        assertNull(
            BackupRepository.relinkPatternAfterCategoryRebuild(
                pattern(billType = Bill.TYPE_EXPENSE, categoryId = 999L, categoryName = null),
                newCategories
            )
        )
    }

    private fun budget(categoryId: Long?, categoryKey: Long, categoryName: String?) = Budget(
        bookId = 1L,
        bookName = "日常账本",
        categoryId = categoryId,
        categoryKey = categoryKey,
        categoryName = categoryName,
        yearMonth = "2026-11",
        amount = 500.0,
        createdAt = 1L,
        updatedAt = 1L
    )

    private fun pattern(billType: Int, categoryId: Long?, categoryName: String?) = RecurringPattern(
        merchantKey = "merchant",
        categoryId = categoryId,
        categoryName = categoryName,
        accountName = "现金",
        bookName = "日常账本",
        billType = billType,
        amountApprox = 50.0,
        amountTolerance = 5.0,
        frequency = RecurringFrequency.MONTHLY,
        dayOfMonthHint = 15,
        lastSeenAt = 100L,
        nextExpectedAt = 200L,
        status = RecurringStatus.CONFIRMED,
        createdAt = 1L,
        updatedAt = 1L
    )
}
