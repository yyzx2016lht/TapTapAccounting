package com.taostudio.tapaccounting.capture.ui

import com.taostudio.tapaccounting.capture.data.RuleBundleCodec
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 分类计数胶囊依赖 [DataRuleViews.RuleCategory.matches] 的纯匹配逻辑；
 * 拆分文件后在此锁定行为，避免后续重构改动分类归属。
 */
class DataRuleCategoryMatchTest {

    private fun rule(
        app: String,
        system: Boolean = true,
    ): RuleBundleCodec.Rule = RuleBundleCodec.Rule(
        app = app,
        type = RuleBundleCodec.TYPE_DATA,
        name = "test_rule",
        enabled = true,
        js = "function parse() { return null }",
        systemRuleName = "rule_test",
        source = if (system) RuleBundleCodec.SOURCE_BUILTIN else RuleBundleCodec.SOURCE_USER,
        creator = if (system) RuleBundleCodec.CREATOR_SYSTEM else RuleBundleCodec.CREATOR_USER,
    )

    @Test
    fun allAndUserCategoriesFollowUserFlag() {
        val systemRule = rule("com.tencent.mm")
        val userRule = rule("com.tencent.mm", system = false)

        assertTrue(DataRuleViews.RuleCategory.ALL.matches(systemRule))
        assertTrue(DataRuleViews.RuleCategory.ALL.matches(userRule))
        assertTrue(DataRuleViews.RuleCategory.USER.matches(userRule))
        assertFalse(DataRuleViews.RuleCategory.USER.matches(systemRule))
    }

    @Test
    fun appCategoriesMatchKnownPackagesCaseInsensitively() {
        assertTrue(DataRuleViews.RuleCategory.WECHAT.matches(rule("com.tencent.mm")))
        assertTrue(DataRuleViews.RuleCategory.WECHAT.matches(rule("COM.TENCENT.MM")))
        assertTrue(DataRuleViews.RuleCategory.ALIPAY.matches(rule("com.eg.android.alipaygphone")))
        assertTrue(DataRuleViews.RuleCategory.SMS.matches(rule("com.android.phone")))
        assertTrue(DataRuleViews.RuleCategory.UNIONPAY.matches(rule("cn.gov.pbc.dcep")))
        assertTrue(DataRuleViews.RuleCategory.UNIONPAY.matches(rule("com.unionpay.tsmclient")))
        assertTrue(DataRuleViews.RuleCategory.BANK.matches(rule("com.cmbchina.ccd.pluto")))
        assertTrue(DataRuleViews.RuleCategory.BANK.matches(rule("com.icbc")))
        assertTrue(DataRuleViews.RuleCategory.COMMERCE.matches(rule("com.sankuai.meituan")))
        assertTrue(DataRuleViews.RuleCategory.COMMERCE.matches(rule("com.jingdong.app.mall")))
    }

    @Test
    fun otherCategoryIsTheResidualBucketOnlyForSystemRules() {
        val unknownSystem = rule("com.example.unknown")
        val unknownUser = rule("com.example.unknown", system = false)

        assertTrue(DataRuleViews.RuleCategory.OTHER.matches(unknownSystem))
        assertFalse(DataRuleViews.RuleCategory.OTHER.matches(unknownUser))
        assertFalse(DataRuleViews.RuleCategory.WECHAT.matches(unknownSystem))
        assertFalse(DataRuleViews.RuleCategory.BANK.matches(unknownSystem))
    }
}
