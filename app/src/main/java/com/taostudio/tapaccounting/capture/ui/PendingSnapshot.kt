package com.taostudio.tapaccounting.capture.ui

import com.taostudio.tapaccounting.capture.contract.AccountingContext
import com.taostudio.tapaccounting.capture.data.AssetMappingRule
import com.taostudio.tapaccounting.capture.data.PaymentCapture
import com.taostudio.tapaccounting.capture.data.RuleBundleCodec
import com.taostudio.tapaccounting.data.local.entity.AccountingRule

/** 待记页一次读取的只读快照（自 PendingListActivity 原样抽出，字段与默认值不变）。 */
internal data class Snapshot(
    val pendingItems: List<PaymentCapture>,
    val ignoredItems: List<PaymentCapture> = emptyList(),
    val historyItems: List<PaymentCapture> = emptyList(),
    val historyCount: Int = 0,
    val eventCount: Int = 0,
    val assetRules: List<AssetMappingRule>,
    val accountingRules: List<AccountingRule>,
    val ruleBundle: RuleBundleCodec.Bundle,
    val accountingContext: AccountingContext?,
    val archivedAssets: List<String> = emptyList(),
    val bridgeAvailable: Boolean,
    val aiEnabled: Boolean,
)