package com.taostudio.tapaccounting.capture.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptureTypeRulesTest {

    @Test
    fun `legacy repayment type 3 is transfer like`() {
        assertTrue(CaptureTypeRules.isTransferLike(billType = 3, subType = 0))
        assertTrue(CaptureTypeRules.isTransferLike(billType = 3, subType = null))
        assertTrue(CaptureTypeRules.isTransferLike(billType = 3, subType = 1))
    }

    @Test
    fun `repayment 2-1 is transfer and repayment`() {
        assertTrue(CaptureTypeRules.isTransferLike(billType = 2, subType = 1))
        assertTrue(CaptureTypeRules.isRepayment(billType = 2, subType = 1))
        // 历史 3 + repayment 子类型同样是还款
        assertTrue(CaptureTypeRules.isRepayment(billType = 3, subType = 1))
        // 3 但子类型为普通不按还款算（normalizeType 负责把 3 转成 2/1）
        assertFalse(CaptureTypeRules.isRepayment(billType = 3, subType = 0))
    }

    @Test
    fun `ordinary transfer is transfer like but not repayment`() {
        assertTrue(CaptureTypeRules.isTransferLike(billType = 2, subType = 0))
        assertTrue(CaptureTypeRules.isTransferLike(billType = 2, subType = null))
        assertFalse(CaptureTypeRules.isRepayment(billType = 2, subType = 0))
        assertFalse(CaptureTypeRules.isRepayment(billType = 2, subType = null))
    }

    @Test
    fun `expense and income are not transfer like`() {
        assertFalse(CaptureTypeRules.isTransferLike(billType = 0, subType = 0))
        assertFalse(CaptureTypeRules.isTransferLike(billType = 1, subType = 0))
        assertFalse(CaptureTypeRules.isTransferLike(billType = null, subType = null))
        assertFalse(CaptureTypeRules.isRepayment(billType = 0, subType = 1))
        assertFalse(CaptureTypeRules.isRepayment(billType = 1, subType = 1))
        assertFalse(CaptureTypeRules.isRepayment(billType = null, subType = 1))
        // subType==1 单独命中时仍按 transferLike 拦截，避免脏数据混入普通收支
        assertTrue(CaptureTypeRules.isTransferLike(billType = 0, subType = 1))
    }

    @Test
    fun `refund linked and unlinked are both refund like`() {
        // 已关联：subType=2（即使 needsRefundLink 已清）
        assertTrue(CaptureTypeRules.isRefundLike(subType = 2, needsRefundLink = false))
        // 未关联：needsRefundLink=true 仍是退款
        assertTrue(CaptureTypeRules.isRefundLike(subType = 0, needsRefundLink = true))
        assertTrue(CaptureTypeRules.isRefundLike(subType = null, needsRefundLink = true))
        assertTrue(CaptureTypeRules.isRefundLike(subType = 2, needsRefundLink = true))
        // 普通收支不是退款
        assertFalse(CaptureTypeRules.isRefundLike(subType = 0, needsRefundLink = false))
        assertFalse(CaptureTypeRules.isRefundLike(subType = null, needsRefundLink = false))
        assertFalse(CaptureTypeRules.isRefundLike(subType = 1, needsRefundLink = false))
    }

    @Test
    fun `needsCategory covers six combinations`() {
        // 1) 普通转账：不需分类
        assertFalse(CaptureTypeRules.needsCategory(2, 0, false, null, null))
        // 2) 还款 2/1：不需分类
        assertFalse(CaptureTypeRules.needsCategory(2, 1, false, null, null))
        // 3) 历史 3：按转账，不需分类
        assertFalse(CaptureTypeRules.needsCategory(3, 0, false, null, null))
        // 4) 已关联退款（subType=2 + 有来源账单）：不需分类，继承原账单分类
        assertFalse(CaptureTypeRules.needsCategory(1, 2, false, null, 123L))
        // 5) 已关联退款（needsRefundLink + 有来源账单）：不需分类
        assertFalse(CaptureTypeRules.needsCategory(1, 0, true, null, 456L))
        // 6) 普通支出无分类：需要
        assertTrue(CaptureTypeRules.needsCategory(0, 0, false, null, null))
        assertTrue(CaptureTypeRules.needsCategory(0, 0, false, "  ", null))
        // 已填分类则不再需要（同组合 6 的补集，锁定“非空即满足”）
        assertFalse(CaptureTypeRules.needsCategory(0, 0, false, "餐饮", null))
        assertFalse(CaptureTypeRules.needsCategory(1, 0, false, "工资", null))
        // 未关联退款仍走非空检查：无来源账单时缺分类即需要
        assertTrue(CaptureTypeRules.needsCategory(1, 2, false, null, null))
        assertTrue(CaptureTypeRules.needsCategory(1, 2, false, null, 0L))
        // null 主类型无分类：需要
        assertTrue(CaptureTypeRules.needsCategory(null, null, false, null, null))
    }

    @Test
    fun `normalizeType maps legacy and normal types`() {
        assertEquals(Pair(2, 1), CaptureTypeRules.normalizeType(billType = 3, subType = 0))
        assertEquals(Pair(2, 0), CaptureTypeRules.normalizeType(billType = 2, subType = 0))
        assertEquals(Pair(2, 0), CaptureTypeRules.normalizeType(billType = 2, subType = null))
        assertEquals(Pair(0, 0), CaptureTypeRules.normalizeType(billType = 0, subType = 0))
        assertEquals(Pair(0, 0), CaptureTypeRules.normalizeType(billType = 0, subType = null))
        assertEquals(Pair(1, 0), CaptureTypeRules.normalizeType(billType = 1, subType = 0))
        assertNull(CaptureTypeRules.normalizeType(billType = null, subType = null))
        assertNull(CaptureTypeRules.normalizeType(billType = null, subType = 0))
        // 非法值返回 null，由调用方处理，不要透传脏值
        assertNull(CaptureTypeRules.normalizeType(billType = 99, subType = 0))
        // 保留已有 subType：还款与退款语义不被压平
        assertEquals(Pair(2, 1), CaptureTypeRules.normalizeType(billType = 2, subType = 1))
        assertEquals(Pair(1, 2), CaptureTypeRules.normalizeType(billType = 1, subType = 2))
    }

    @Test
    fun `transfer to credit card asset becomes repayment`() {
        assertEquals(
            1,
            CaptureTypeRules.correctedSubTypeForCreditCardTarget(
                billType = 2,
                subType = 0,
                toAssetName = "花呗",
                creditCardNames = listOf("花呗", "美团月付"),
            ),
        )
        // 卡号后缀不影响匹配
        assertEquals(
            1,
            CaptureTypeRules.correctedSubTypeForCreditCardTarget(
                billType = 2,
                subType = 0,
                toAssetName = "花呗(3529)",
                creditCardNames = listOf("花呗"),
            ),
        )
        // 规则没给 subType 时同样按还款
        assertEquals(
            1,
            CaptureTypeRules.correctedSubTypeForCreditCardTarget(
                billType = 2,
                subType = null,
                toAssetName = "花呗",
                creditCardNames = listOf("花呗"),
            ),
        )
    }

    @Test
    fun `normal transfer and non credit target keep subType`() {
        assertEquals(
            0,
            CaptureTypeRules.correctedSubTypeForCreditCardTarget(
                billType = 2,
                subType = 0,
                toAssetName = "张三",
                creditCardNames = listOf("花呗"),
            ),
        )
        assertEquals(
            0,
            CaptureTypeRules.correctedSubTypeForCreditCardTarget(
                billType = 2,
                subType = 0,
                toAssetName = "支付宝",
                creditCardNames = listOf("花呗"),
            ),
        )
        // 非转账不改
        assertEquals(
            0,
            CaptureTypeRules.correctedSubTypeForCreditCardTarget(
                billType = 0,
                subType = 0,
                toAssetName = "花呗",
                creditCardNames = listOf("花呗"),
            ),
        )
        // 已是还款不改
        assertEquals(
            1,
            CaptureTypeRules.correctedSubTypeForCreditCardTarget(
                billType = 2,
                subType = 1,
                toAssetName = "花呗",
                creditCardNames = listOf("花呗"),
            ),
        )
    }

    @Test
    fun `canReclassifyByNote only allows ordinary expense and income`() {
        // 转账：不允许
        assertFalse(CaptureTypeRules.canReclassifyByNote(billType = 2, subType = 0, needsRefundLink = false))
        // 还款（规范 2/1 与历史 3）：不允许
        assertFalse(CaptureTypeRules.canReclassifyByNote(billType = 2, subType = 1, needsRefundLink = false))
        assertFalse(CaptureTypeRules.canReclassifyByNote(billType = 3, subType = 1, needsRefundLink = false))
        assertFalse(CaptureTypeRules.canReclassifyByNote(billType = 3, subType = 0, needsRefundLink = false))
        // 退款（subType=2 或待关联）：不允许
        assertFalse(CaptureTypeRules.canReclassifyByNote(billType = 1, subType = 2, needsRefundLink = false))
        assertFalse(CaptureTypeRules.canReclassifyByNote(billType = 1, subType = 0, needsRefundLink = true))
        assertFalse(CaptureTypeRules.canReclassifyByNote(billType = 1, subType = null, needsRefundLink = true))
        // 普通收入/普通支出：允许
        assertTrue(CaptureTypeRules.canReclassifyByNote(billType = 1, subType = 0, needsRefundLink = false))
        assertTrue(CaptureTypeRules.canReclassifyByNote(billType = 0, subType = 0, needsRefundLink = false))
        assertTrue(CaptureTypeRules.canReclassifyByNote(billType = 1, subType = null, needsRefundLink = false))
        // 未识别主类型 null：待记页按支出处理，仍允许备注规则改分类
        assertTrue(CaptureTypeRules.canReclassifyByNote(billType = null, subType = null, needsRefundLink = false))
        assertTrue(CaptureTypeRules.canReclassifyByNote(billType = null, subType = 0, needsRefundLink = false))
        // null 主类型但退款形态：仍不允许
        assertFalse(CaptureTypeRules.canReclassifyByNote(billType = null, subType = 2, needsRefundLink = false))
    }
}
