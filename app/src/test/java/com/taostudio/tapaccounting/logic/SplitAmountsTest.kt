package com.taostudio.tapaccounting.logic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SplitAmountsTest {

    @Test
    fun equalTotal_keepsItemsAndZeroDiff() {
        val outcome = SplitAmounts.validate(
            totalCents = 7000L,
            rawItems = listOf(
                SplitAmounts.RawItem("苹果", 3000L),
                SplitAmounts.RawItem("雪梨", 4000L),
            ),
        )

        assertTrue(outcome is SplitAmounts.Outcome.Ok)
        val ok = outcome as SplitAmounts.Outcome.Ok
        assertEquals(7000L, ok.sumCents)
        assertEquals(0L, ok.diffCents)
        assertEquals(listOf("苹果", "雪梨"), ok.items.map { it.name })
        assertEquals(listOf(3000L, 4000L), ok.items.map { it.amountCents })
        assertTrue(ok.items.none { it.inferred })
    }

    @Test
    fun lessThanTotal_reportsDifference() {
        val outcome = SplitAmounts.validate(
            totalCents = 7000L,
            rawItems = listOf(
                SplitAmounts.RawItem("苹果", 3000L),
                SplitAmounts.RawItem("雪梨", 3500L),
            ),
        )

        val ok = outcome as SplitAmounts.Outcome.Ok
        assertEquals(6500L, ok.sumCents)
        assertEquals(500L, ok.diffCents)
    }

    @Test
    fun oneMissingAmount_isInferredFromDifference() {
        val outcome = SplitAmounts.validate(
            totalCents = 7000L,
            rawItems = listOf(
                SplitAmounts.RawItem("苹果", 3000L),
                SplitAmounts.RawItem("雪梨", null),
            ),
        )

        val ok = outcome as SplitAmounts.Outcome.Ok
        assertEquals(0L, ok.diffCents)
        val inferred = ok.items.single { it.name == "雪梨" }
        assertEquals(4000L, inferred.amountCents)
        assertTrue(inferred.inferred)
        assertTrue(ok.items.single { it.name == "苹果" }.inferred.not())
    }

    @Test
    fun exceedsTotal_isRejected() {
        val outcome = SplitAmounts.validate(
            totalCents = 7000L,
            rawItems = listOf(
                SplitAmounts.RawItem("苹果", 5000L),
                SplitAmounts.RawItem("雪梨", 4000L),
            ),
        )

        val error = outcome as SplitAmounts.Outcome.Error
        assertEquals("split_total_exceeds", error.code)
    }

    @Test
    fun exceedsTotal_withAllowExceedsTotal_keepsItemsAndNegativeDiff() {
        val outcome = SplitAmounts.validate(
            totalCents = 7874L,
            rawItems = listOf(
                SplitAmounts.RawItem("商品A", 5000L),
                SplitAmounts.RawItem("商品B", 2974L),
            ),
            allowExceedsTotal = true,
        )

        assertTrue(outcome is SplitAmounts.Outcome.Ok)
        val ok = outcome as SplitAmounts.Outcome.Ok
        assertEquals(7974L, ok.sumCents)
        assertEquals(-100L, ok.diffCents)
        assertEquals(listOf("商品A", "商品B"), ok.items.map { it.name })
        assertEquals(listOf(5000L, 2974L), ok.items.map { it.amountCents })
        assertTrue(ok.items.none { it.inferred })
    }

    @Test
    fun exceedsTotal_withMissingAmountAndAllowExceedsTotal_stillRejected() {
        val outcome = SplitAmounts.validate(
            totalCents = 7874L,
            rawItems = listOf(
                SplitAmounts.RawItem("商品A", 7900L),
                SplitAmounts.RawItem("商品B", null),
            ),
            allowExceedsTotal = true,
        )

        val error = outcome as SplitAmounts.Outcome.Error
        assertEquals("split_amount_missing", error.code)
    }

    @Test
    fun previewMode_exceedsTotalWithZeroDeliveryFee_listsAllItemsWithoutError() {
        val outcome = SplitAmounts.validate(
            totalCents = 3726L,
            rawItems = listOf(
                SplitAmounts.RawItem("皱皮青椒", 299L),
                SplitAmounts.RawItem("大娃娃菜", 427L),
                SplitAmounts.RawItem("鲜切南瓜", 142L),
                SplitAmounts.RawItem("杭白菜", 298L),
                SplitAmounts.RawItem("紫色细长茄", 478L),
                SplitAmounts.RawItem("豇豆", 598L),
                SplitAmounts.RawItem("猪前排", 1450L),
                SplitAmounts.RawItem("包装费", 50L),
                SplitAmounts.RawItem("配送费", 0L),
            ),
            allowExceedsTotal = true,
            allowUnresolvedAmounts = true,
        )

        assertTrue(outcome is SplitAmounts.Outcome.Ok)
        val ok = outcome as SplitAmounts.Outcome.Ok
        assertEquals(9, ok.items.size)
        assertEquals(3742L, ok.sumCents)
        assertEquals(-16L, ok.diffCents)
        assertEquals(0L, ok.items.last().amountCents)
        assertTrue(ok.items.none { it.inferred })
    }

    @Test
    fun previewMode_exceedsTotalWithNullOrMultipleMissing_listsAllItemsAsZero() {
        val singleMissing = SplitAmounts.validate(
            totalCents = 3726L,
            rawItems = listOf(
                SplitAmounts.RawItem("商品合计", 3742L),
                SplitAmounts.RawItem("缺价项", null),
            ),
            allowExceedsTotal = true,
            allowUnresolvedAmounts = true,
        ) as SplitAmounts.Outcome.Ok
        assertEquals(listOf(3742L, 0L), singleMissing.items.map { it.amountCents })
        assertEquals(-16L, singleMissing.diffCents)

        val multiMissing = SplitAmounts.validate(
            totalCents = 3726L,
            rawItems = listOf(
                SplitAmounts.RawItem("商品A", 1000L),
                SplitAmounts.RawItem("商品B", null),
                SplitAmounts.RawItem("商品C", null),
            ),
            allowExceedsTotal = true,
            allowUnresolvedAmounts = true,
        ) as SplitAmounts.Outcome.Ok
        assertEquals(listOf(1000L, 0L, 0L), multiMissing.items.map { it.amountCents })
        assertEquals(2726L, multiMissing.diffCents)
    }

    @Test
    fun previewMode_explicitZeroItemIsNotInferredWhenShort() {
        val outcome = SplitAmounts.validate(
            totalCents = 3726L,
            rawItems = listOf(
                SplitAmounts.RawItem("商品A", 3692L),
                SplitAmounts.RawItem("配送费", 0L),
            ),
            allowExceedsTotal = true,
            allowUnresolvedAmounts = true,
        ) as SplitAmounts.Outcome.Ok

        assertEquals(listOf(3692L, 0L), outcome.items.map { it.amountCents })
        assertEquals(34L, outcome.diffCents)
        assertTrue(outcome.items.none { it.inferred })
    }

    @Test
    fun previewMode_singleNullItemStillInferredWhenShort() {
        val outcome = SplitAmounts.validate(
            totalCents = 7000L,
            rawItems = listOf(
                SplitAmounts.RawItem("苹果", 3000L),
                SplitAmounts.RawItem("雪梨", null),
                SplitAmounts.RawItem("配送费", 0L),
            ),
            allowExceedsTotal = true,
            allowUnresolvedAmounts = true,
        ) as SplitAmounts.Outcome.Ok

        assertEquals(listOf(3000L, 4000L, 0L), outcome.items.map { it.amountCents })
        assertEquals(0L, outcome.diffCents)
        assertTrue(outcome.items[1].inferred)
        assertTrue(outcome.items[2].inferred.not())
    }

    @Test
    fun emptyItems_isRejected() {
        val outcome = SplitAmounts.validate(totalCents = 7000L, rawItems = emptyList())

        val error = outcome as SplitAmounts.Outcome.Error
        assertEquals("split_empty", error.code)
    }

    @Test
    fun multipleMissingAmounts_areRejected() {
        val outcome = SplitAmounts.validate(
            totalCents = 7000L,
            rawItems = listOf(
                SplitAmounts.RawItem("苹果", null),
                SplitAmounts.RawItem("雪梨", null),
            ),
        )

        val error = outcome as SplitAmounts.Outcome.Error
        assertEquals("split_amount_missing", error.code)
    }

    @Test
    fun differenceAdjustment_fillsGap() {
        val base = listOf(
            SplitAmounts.Item("苹果", 3000L),
            SplitAmounts.Item("雪梨", 3500L),
        )
        val adjusted = SplitAmounts.withDifferenceAdjustment(
            items = base,
            diffCents = 500L,
            categoryName = "其他",
        )

        assertEquals(3, adjusted.size)
        assertEquals("补差额调整", adjusted.last().name)
        assertEquals(500L, adjusted.last().amountCents)
        assertEquals(7000L, adjusted.sumOf { it.amountCents })
    }

    @Test
    fun yuanStyleAmounts_areNormalizedToCents() {
        val normalized = SplitAmounts.normalizeYuanAmounts(
            totalCents = 7000L,
            items = listOf(
                SplitAmounts.RawItem("苹果", 30L),
                SplitAmounts.RawItem("雪梨", 40L),
            ),
        )

        assertEquals(listOf(3000L, 4000L), normalized.map { it.amountCents })
    }

    @Test
    fun centStyleAmounts_areNotMultiplied() {
        val normalized = SplitAmounts.normalizeYuanAmounts(
            totalCents = 70L,
            items = listOf(
                SplitAmounts.RawItem("苹果", 30L),
                SplitAmounts.RawItem("雪梨", 40L),
            ),
        )

        assertEquals(listOf(30L, 40L), normalized.map { it.amountCents })
    }

    @Test
    fun applyDiscountProportionally_couponScenario_balancesExactly() {
        val original = listOf(
            SplitAmounts.Item("商品A", 5000L),
            SplitAmounts.Item("商品B", 2974L),
        )
        val adjusted = SplitAmounts.applyDiscountProportionally(
            items = original,
            targetTotalCents = 7874L,
        )!!

        assertEquals(7874L, adjusted.sumOf { it.amountCents })
        adjusted.forEachIndexed { index, item ->
            assertTrue(item.amountCents >= 1L)
            assertTrue(item.amountCents <= original[index].amountCents)
            assertTrue(item.amountCents < original[index].amountCents)
        }
    }

    @Test
    fun applyDiscountProportionally_indivisibleThreeWay_usesHamiltonApportionment() {
        val original = listOf(
            SplitAmounts.Item("项1", 1000L),
            SplitAmounts.Item("项2", 1000L),
            SplitAmounts.Item("项3", 1000L),
        )
        val adjusted = SplitAmounts.applyDiscountProportionally(
            items = original,
            targetTotalCents = 2900L,
        )!!

        assertEquals(2900L, adjusted.sumOf { it.amountCents })
        assertEquals(listOf(967L, 967L, 966L), adjusted.map { it.amountCents })
    }

    @Test
    fun applyDiscountProportionally_tinyItemFloorOneCent_balancesExactly() {
        val original = listOf(
            SplitAmounts.Item("大件", 10000L),
            SplitAmounts.Item("赠品", 1L),
        )
        val adjusted = SplitAmounts.applyDiscountProportionally(
            items = original,
            targetTotalCents = 5000L,
        )!!

        assertEquals(5000L, adjusted.sumOf { it.amountCents })
        assertEquals(1L, adjusted[1].amountCents)
        assertEquals(4999L, adjusted[0].amountCents)

        val twoTiny = listOf(
            SplitAmounts.Item("大件", 10000L),
            SplitAmounts.Item("赠品1", 1L),
            SplitAmounts.Item("赠品2", 1L),
        )
        val adjustedTwoTiny = SplitAmounts.applyDiscountProportionally(
            items = twoTiny,
            targetTotalCents = 5000L,
        )!!
        assertEquals(5000L, adjustedTwoTiny.sumOf { it.amountCents })
        assertEquals(4998L, adjustedTwoTiny[0].amountCents)
        assertEquals(1L, adjustedTwoTiny[1].amountCents)
        assertEquals(1L, adjustedTwoTiny[2].amountCents)
    }

    @Test
    fun applyDiscountProportionally_invalidInputs_returnNull() {
        assertNull(
            SplitAmounts.applyDiscountProportionally(
                items = emptyList(),
                targetTotalCents = 1000L,
            ),
        )
        assertNull(
            SplitAmounts.applyDiscountProportionally(
                items = listOf(SplitAmounts.Item("A", 1000L), SplitAmounts.Item("B", 1000L)),
                targetTotalCents = 2000L,
            ),
        )
        assertNull(
            SplitAmounts.applyDiscountProportionally(
                items = listOf(SplitAmounts.Item("A", 1000L), SplitAmounts.Item("B", 1000L)),
                targetTotalCents = 2500L,
            ),
        )
        assertNull(
            SplitAmounts.applyDiscountProportionally(
                items = listOf(SplitAmounts.Item("A", 1000L), SplitAmounts.Item("B", 0L)),
                targetTotalCents = 500L,
            ),
        )
        assertNull(
            SplitAmounts.applyDiscountProportionally(
                items = listOf(SplitAmounts.Item("A", 1000L), SplitAmounts.Item("B", -100L)),
                targetTotalCents = 500L,
            ),
        )
        assertNull(
            SplitAmounts.applyDiscountProportionally(
                items = listOf(
                    SplitAmounts.Item("A", 100L),
                    SplitAmounts.Item("B", 100L),
                    SplitAmounts.Item("C", 100L),
                ),
                targetTotalCents = 2L,
            ),
        )
        assertNull(
            SplitAmounts.applyDiscountProportionally(
                items = listOf(SplitAmounts.Item("A", 100L)),
                targetTotalCents = 0L,
            ),
        )
    }

    @Test
    fun applyDiscountProportionallyIgnoringZero_keepsZeroItemsAndBalancesPositiveItems() {
        val original = listOf(
            SplitAmounts.Item("猪前排", 1450L),
            SplitAmounts.Item("蔬菜汇总", 2242L),
            SplitAmounts.Item("包装费", 50L),
            SplitAmounts.Item("配送费", 0L),
        )
        val adjusted = SplitAmounts.applyDiscountProportionallyIgnoringZero(
            items = original,
            targetTotalCents = 3726L,
        )!!

        assertEquals(0L, adjusted[3].amountCents)
        assertEquals(3726L, adjusted.sumOf { it.amountCents })
        assertTrue(adjusted.take(3).all { it.amountCents > 0L })
    }
}
