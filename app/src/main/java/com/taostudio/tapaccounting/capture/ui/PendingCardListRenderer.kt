package com.taostudio.tapaccounting.capture.ui

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.taostudio.tapaccounting.ImagePickerActivity
import com.taostudio.tapaccounting.ui.common.BillUndoController
import com.taostudio.tapaccounting.capture.CaptureApp
import com.taostudio.tapaccounting.capture.CaptureInboxEvents
import com.taostudio.tapaccounting.capture.bridge.CaptureBridgeClient
import com.taostudio.tapaccounting.capture.bridge.CaptureNoteClassifier
import com.taostudio.tapaccounting.capture.bridge.CaptureReconciler
import com.taostudio.tapaccounting.capture.bridge.RuleLearningManager
import com.taostudio.tapaccounting.capture.contract.AccountingContext
import com.taostudio.tapaccounting.capture.contract.CaptureContract
import com.taostudio.tapaccounting.capture.contract.CapturePayload
import com.taostudio.tapaccounting.capture.contract.CaptureSource
import com.taostudio.tapaccounting.capture.contract.CaptureSources
import com.taostudio.tapaccounting.capture.contract.CaptureStatus
import com.taostudio.tapaccounting.capture.contract.ImportBill
import com.taostudio.tapaccounting.capture.contract.ImportItemStatus
import com.taostudio.tapaccounting.capture.contract.LocalBillType
import com.taostudio.tapaccounting.capture.data.AssetMappingRule
import com.taostudio.tapaccounting.capture.data.CaptureMerchant
import com.taostudio.tapaccounting.capture.data.CapturePrefs
import com.taostudio.tapaccounting.capture.data.CaptureRepository
import com.taostudio.tapaccounting.capture.data.CaptureTypeRules
import com.taostudio.tapaccounting.capture.data.CategorySource
import com.taostudio.tapaccounting.capture.data.PaymentCapture
import com.taostudio.tapaccounting.capture.data.PendingTransferPairer
import com.taostudio.tapaccounting.capture.data.RuleBundleCodec
import com.taostudio.tapaccounting.data.local.AppDatabase
import com.taostudio.tapaccounting.data.local.entity.AccountingRule
import com.taostudio.tapaccounting.data.local.entity.Bill
import com.taostudio.tapaccounting.Prefs
import com.taostudio.tapaccounting.R
import com.taostudio.tapaccounting.Utils
import com.taostudio.tapaccounting.ui.dialog.OverlayDialogs
import com.taostudio.tapaccounting.capture.data.RuleBundleStore
import com.taostudio.tapaccounting.capture.notify.CaptureBubbleManager
import com.taostudio.tapaccounting.capture.notify.CaptureNotifier
import com.taostudio.tapaccounting.capture.parse.AutoAccountingRuleEngine
import com.taostudio.tapaccounting.capture.parse.CaptureRuleMatcher
import com.taostudio.tapaccounting.logic.SplitAmounts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * 待记列表渲染模块（自 [PendingListActivity] 原样抽出）：
 * - 待记卡/汇总卡/空态/已跳过区的构建与局部刷新；
 * - 备注 TextWatcher + `noteSaveJobs` 600ms 防抖、失焦本地规则重匹配、单卡替换；
 * - 卡片级动作：账户/分类/账本选择回调、退款关联、转普通收入、跳过、悬浮窗编辑。
 *
 * 注意：备注防抖与 `refreshSinglePendingCard` 的局部刷新时序必须与拆分前完全一致。
 */

/**
 * 纯 Kotlin 草稿组装辅助：始终以最新快照条目为单一事实源，
 * 避免卡片闭包变量把手动选分类/AI 归类/改账户/改账本/不计统计覆盖成旧值。
 */
internal fun resolveLatestPendingDraft(
    item: PaymentCapture,
    draftNote: String,
    fallbackAsset: String?,
    fallbackBook: String?,
    fallbackCategory: String?,
    fallbackExcludeStats: Boolean,
    splitRequested: Boolean,
    latestItem: PaymentCapture? = null,
): PaymentCapture {
    val base = latestItem ?: item
    val trimmedNote = draftNote.trim()
    val resolvedNote = trimmedNote.takeIf { it.isNotEmpty() } ?: base.note
    val resolvedAsset = if (latestItem != null) latestItem.assetName else fallbackAsset
    val resolvedBook = base.bookName?.takeIf { it.isNotBlank() }
        ?: fallbackBook?.takeIf { it.isNotBlank() }
    val resolvedCategory = if (latestItem != null) latestItem.categoryName else fallbackCategory
    val resolvedExcludeStats = if (latestItem != null) latestItem.excludeFromStats else fallbackExcludeStats
    return base.copy(
        note = resolvedNote,
        assetName = resolvedAsset,
        bookName = resolvedBook,
        categoryName = resolvedCategory,
        excludeFromStats = resolvedExcludeStats,
        splitRequested = splitRequested,
    )
}

internal fun PendingListActivity.resolveLatestPendingItem(item: PaymentCapture): PaymentCapture =
    latestSnapshot?.pendingItems?.firstOrNull { it.id == item.id } ?: item

internal fun PendingListActivity.applyPendingSnapshotUpdate(
    itemId: String,
    transform: (PaymentCapture) -> PaymentCapture,
) {
    val snapshot = latestSnapshot ?: return
    latestSnapshot = snapshot.copy(
        pendingItems = snapshot.pendingItems.map { existing ->
            if (existing.id == itemId) transform(existing) else existing
        },
    )
}

internal fun PendingListActivity.buildInboxTab(snapshot: Snapshot): View {
    pendingCardViews.clear()
    pendingCategoryChips.clear()
    pendingCategorySources.clear()
    pendingAssetChips.clear()
    pendingBookChips.clear()
    pendingMergeTransferChips.clear()
    ignoredItemRowViews.clear()
    val scroll = ScrollView(this).apply {
        layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        )
    }
    val container = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(14), dp(14), dp(14), dp(32))
    }
    inboxContainer = container
    scroll.addView(container)

    val items = snapshot.pendingItems
    if (items.isEmpty()) {
        val empty = buildEmptyStateCard()
        emptyStateCardView = empty
        summaryHeroCardView = null
        container.addView(empty)
    } else {
        emptyStateCardView = null
        val hero = buildSummaryHeroCard(items)
        summaryHeroCardView = hero
        container.addView(hero)
        items.forEach { item ->
            val card = buildCaptureCard(item, snapshot.accountingContext, items)
            pendingCardViews[item.id] = card
            container.addView(card)
        }
    }
    if (snapshot.ignoredItems.isNotEmpty()) {
        val ignored = buildIgnoredSection(snapshot.ignoredItems)
        ignoredCardView = ignored as? ViewGroup
        container.addView(ignored)
    } else {
        ignoredCardView = null
        ignoredTitleView = null
    }
    if (!hasAnimatedInboxOnce) {
        hasAnimatedInboxOnce = true
        CaptureUi.animateListChildren(container, maxAnimated = 6)
    }
    return scroll
}

internal fun PendingListActivity.stylePendingCategoryChip(tv: TextView, cat: String?, source: String?) {
    val ok = !cat.isNullOrBlank()
    val prefix = when (source) {
        CategorySource.AI -> "AI · "
        CategorySource.RULE -> "规则 · "
        CategorySource.MANUAL -> "手动 · "
        else -> ""
    }
    tv.text = if (ok) "分类 · $prefix$cat" else "待选分类"
    tv.setTextColor(if (ok) CaptureUi.success(uiCtx) else CaptureUi.brand(uiCtx))
    tv.background = CaptureUi.rippleBg(
        fillColor = if (ok) CaptureUi.successSoft(uiCtx) else CaptureUi.brandSoft(uiCtx),
        radiusPx = dp(8),
        strokeWidthPx = dp(1),
        strokeColor = if (ok) CaptureUi.successBorder(uiCtx) else CaptureUi.brandBorder(uiCtx),
    )
    CaptureUi.applyTrailingIcon(
        tv,
        this,
        R.drawable.ic_chevron_down,
        if (ok) CaptureUi.success(uiCtx) else CaptureUi.brand(uiCtx),
        10,
    )
}

/** 只更新单张卡片的分类胶囊，不重建整页。 */
internal fun PendingListActivity.updatePendingCategory(itemId: String, categoryName: String?, source: String?) {
    applyPendingSnapshotUpdate(itemId) { item ->
        item.copy(categoryName = categoryName, categorySource = source)
    }
    pendingCategorySources[itemId] = source
    pendingCategoryChips[itemId]?.let { chip ->
        stylePendingCategoryChip(chip, categoryName, source)
    }
    updateSummaryStatsOnly()
}

internal fun PendingListActivity.applyPendingCategoryUpdates(updates: Map<String, Pair<String?, String?>>) {
    if (updates.isEmpty()) return
    val snapshot = latestSnapshot ?: return
    val newPending = snapshot.pendingItems.map { item ->
        val update = updates[item.id]
        if (update != null) {
            item.copy(categoryName = update.first, categorySource = update.second)
        } else {
            item
        }
    }
    latestSnapshot = snapshot.copy(pendingItems = newPending)
    updates.forEach { (id, update) ->
        pendingCategorySources[id] = update.second
        pendingCategoryChips[id]?.let { chip ->
            stylePendingCategoryChip(chip, update.first, update.second)
        }
    }
    updateSummaryStatsOnly()
}

internal fun PendingListActivity.updatePendingAsset(
    itemId: String,
    assetName: String?,
    rawChannel: String?,
    isRefund: Boolean = false,
) {
    val chip = pendingAssetChips[itemId] ?: return
    val hasAsset = !assetName.isNullOrBlank()
    val neutralWhenBlank = isRefund && rawChannel.isNullOrBlank()
    val okStyle = hasAsset || neutralWhenBlank
    chip.text = when {
        hasAsset -> "账户 · $assetName"
        !rawChannel.isNullOrBlank() -> "绑定账户 · $rawChannel"
        isRefund -> "退回 · 原账户"
        else -> "选择账户"
    }
    chip.setTextColor(if (okStyle) CaptureUi.textSecondary(uiCtx) else CaptureUi.warning(uiCtx))
    chip.background = CaptureUi.rippleBg(
        fillColor = if (okStyle) CaptureUi.bgSubtle(uiCtx) else CaptureUi.warningSoft(uiCtx),
        radiusPx = dp(8),
        strokeWidthPx = dp(1),
        strokeColor = if (okStyle) CaptureUi.border(uiCtx) else CaptureUi.warningBorder(uiCtx),
    )
    CaptureUi.applyTrailingIcon(
        chip,
        this,
        R.drawable.ic_chevron_down,
        if (okStyle) CaptureUi.textSecondary(uiCtx) else CaptureUi.warning(uiCtx),
        10,
    )
}

/**
 * 卡片里改完资产后同步内存快照：汇总「一键入账」读的是 latestSnapshot，
 * 不同步会继续用旧资产名去入账。
 */
internal fun PendingListActivity.applyPendingAssetUpdate(itemId: String, assetName: String?) {
    applyPendingSnapshotUpdate(itemId) { item ->
        item.copy(assetName = assetName)
    }
    refreshMergeTransferChips()
    updateSummaryStatsOnly()
}

internal fun PendingListActivity.updatePendingBook(itemId: String, book: String) {
    applyPendingSnapshotUpdate(itemId) { item ->
        item.copy(bookName = book)
    }
    pendingBookChips[itemId]?.text = "账本 · $book"
}

internal fun PendingListActivity.updateInboxTabCount(pending: List<PaymentCapture> = latestSnapshot?.pendingItems.orEmpty()) {
    tabViews[0].text = if (pending.isNotEmpty()) "待记 ${pending.size}" else "待记"
}

internal fun PendingListActivity.refreshSummaryHeroCard() {
    val snapshot = latestSnapshot ?: return
    val container = inboxContainer ?: return
    if (currentTab != 0) return
    val items = snapshot.pendingItems
    if (items.isEmpty()) {
        val old = summaryHeroCardView
        if (old != null) {
            (old.parent as? ViewGroup)?.removeView(old)
            summaryHeroCardView = null
        }
        if (emptyStateCardView == null) {
            val empty = buildEmptyStateCard()
            emptyStateCardView = empty
            container.addView(empty, 0)
        }
        return
    }
    emptyStateCardView?.let { empty ->
        (empty.parent as? ViewGroup)?.removeView(empty)
        emptyStateCardView = null
    }
    val existingHero = summaryHeroCardView
    if (existingHero != null && existingHero.parent == container) {
        updateSummaryStatsOnly()
        return
    }
    val newHero = buildSummaryHeroCard(items)
    summaryHeroCardView = newHero
    container.addView(newHero, 0)
}

/** 入账成功后只移除对应卡片，更新统计和空状态，不触发整页重读。 */
internal suspend fun PendingListActivity.removePendingCards(ids: Set<String>) {
    if (ids.isEmpty()) return
    val snapshot = latestSnapshot ?: return
    val container = inboxContainer ?: return
    val scroll = (bodyFrame.getChildAt(0) as? ScrollView)?.scrollY ?: 0
    var removedAbove = 0
    ids.forEach { id ->
        val card = pendingCardViews.remove(id) ?: return@forEach
        if (card.top < scroll) removedAbove += card.height
        (card.parent as? ViewGroup)?.removeView(card)
        pendingCategoryChips.remove(id)
        pendingCategorySources.remove(id)
        pendingAssetChips.remove(id)
        pendingBookChips.remove(id)
        pendingMergeTransferChips.remove(id)
    }
    val newPending = snapshot.pendingItems.filterNot { it.id in ids }
    latestSnapshot = snapshot.copy(pendingItems = newPending)
    refreshMergeTransferChips()
    updateInboxTabCount(newPending)
    refreshSummaryHeroCard()
    if (removedAbove > 0) {
        (bodyFrame.getChildAt(0) as? ScrollView)?.scrollTo(0, (scroll - removedAbove).coerceAtLeast(0))
    }
    CaptureNotifier.refreshAll(this)
}

internal fun PendingListActivity.ignoredTitleText(count: Int): String =
    if (count >= 50) "已跳过 ($count · 仅最近 50 条)" else "已跳过 ($count)"

internal fun PendingListActivity.buildIgnoredRow(item: PaymentCapture): View {
    val row = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(0, dp(9), 0, 0)
    }
    ignoredItemRowViews[item.id] = row
    val amountPrefix = when {
        item.billType == LocalBillType.TYPE_INCOME ||
            CaptureTypeRules.isRefundLike(item.subType, item.needsRefundLink) -> "+"
        CaptureTypeRules.isTransferLike(item.billType, item.subType) -> ""
        else -> "-"
    }
    row.addView(TextView(this).apply {
        text = buildString {
            append(amountPrefix).append(formatAmount(item.amountCents))
            item.merchant?.takeIf { it.isNotBlank() }?.let { append(" · ").append(it.take(12)) }
            append(" · ").append(rowTimeFormat.format(Date(item.paidAt)))
        }
        textSize = 12.5f
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        setTextColor(CaptureUi.textMuted(uiCtx))
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = dp(8)
        }
    })
    row.addView(
        CaptureUi.button(
            activity = this,
            text = "恢复",
            textColor = CaptureUi.brand(uiCtx),
            bgColor = CaptureUi.brandSoft(uiCtx),
            strokeColor = CaptureUi.brandBorder(uiCtx),
            radiusDp = 9,
            paddingH = 12,
            paddingV = 6,
            textSizeSp = 12f,
        ) { restoreIgnored(item) },
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT),
    )
    return row
}

/** 待记列表底部的“已不计”折叠区，只做恢复，不改变列表主体结构。 */
internal fun PendingListActivity.buildIgnoredSection(items: List<PaymentCapture>): View {
    val self = this
    ignoredItemRowViews.clear()
    val card = CaptureUi.card(
        activity = this,
        paddingH = 14,
        paddingV = 12,
        radiusDp = 14,
    ).apply {
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = dp(10) }
    }

    val header = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setOnClickListener {
            toggleIgnoredSection()
        }
    }
    val titleTv = TextView(this).apply {
        text = ignoredTitleText(items.size)
        textSize = 13.5f
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(CaptureUi.textSecondary(uiCtx))
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
    }
    ignoredTitleView = titleTv
    header.addView(titleTv)
    header.addView(TextView(this).apply {
        text = if (ignoredExpanded) "收起" else "展开"
        textSize = 12f
        setTextColor(CaptureUi.brand(uiCtx))
        setPadding(dp(8), dp(4), 0, dp(4))
        CaptureUi.applyTrailingIcon(
            this,
            self,
            if (ignoredExpanded) R.drawable.ic_chevron_up else R.drawable.ic_chevron_down,
            CaptureUi.brand(uiCtx),
            10,
        )
    })
    card.addView(header)
    if (!ignoredExpanded) return card

    items.forEach { item ->
        card.addView(buildIgnoredRow(item))
    }
    return card
}

internal fun PendingListActivity.toggleIgnoredSection() {
    ignoredExpanded = !ignoredExpanded
    rebuildIgnoredSection(animate = ignoredExpanded)
}

internal fun PendingListActivity.rebuildIgnoredSection(animate: Boolean = false) {
    val snapshot = latestSnapshot ?: return
    val container = inboxContainer ?: return
    val old = ignoredCardView
    val index = old?.let { container.indexOfChild(it) }?.takeIf { it >= 0 } ?: container.childCount
    if (old != null) container.removeView(old)
    if (snapshot.ignoredItems.isEmpty()) {
        ignoredCardView = null
        ignoredTitleView = null
        return
    }
    val newSection = buildIgnoredSection(snapshot.ignoredItems)
    ignoredCardView = newSection as? ViewGroup
    container.addView(newSection, index.coerceAtMost(container.childCount))
    if (animate) {
        CaptureUi.animateFadeSlideIn(newSection, durationMs = 160L)
    }
}

internal fun PendingListActivity.restoreIgnored(item: PaymentCapture) {
    val self = this
    if (!statusUpdateInFlightIds.add(item.id)) return
    scope.launch {
        try {
            withContext(Dispatchers.IO) {
                CaptureApp.from(self).repository
                    .updateStatus(item.id, CaptureStatus.PENDING, notify = false)
            }
            CaptureInboxEvents.notifyChanged(reloadInbox = false)

            // 局部更新 UI：不发 reloadInbox 信号、不删建统计卡，彻底避免闪烁与高度两次跳变。
            val snapshot = latestSnapshot
            val restoredItem = item.copy(status = CaptureStatus.PENDING)
            val newPending = if (snapshot != null) snapshot.pendingItems + restoredItem else listOf(restoredItem)
            val newIgnored = snapshot?.ignoredItems?.filterNot { it.id == item.id } ?: emptyList()
            if (snapshot != null) {
                latestSnapshot = snapshot.copy(
                    pendingItems = newPending,
                    ignoredItems = newIgnored,
                )
            }

            updateInboxTabCount(newPending)

            val scrollView = bodyFrame.getChildAt(0) as? ScrollView
            val currentScrollY = scrollView?.scrollY ?: 0
            val ignoredCard = ignoredCardView
            val ignoredBeforeTop = ignoredCard?.top

            // 同步移除已不计行（并在空时移除已不计卡片），避免 180ms 后异步移除再次跳动布局。
            val rowView = ignoredItemRowViews.remove(item.id)
            if (newIgnored.isEmpty()) {
                ignoredCard?.let { ic ->
                    (ic.parent as? ViewGroup)?.removeView(ic)
                }
                ignoredCardView = null
                ignoredTitleView = null
            } else {
                rowView?.let { (it.parent as? ViewGroup)?.removeView(it) }
                ignoredTitleView?.text = ignoredTitleText(newIgnored.size)
            }

            val container = inboxContainer
            if (container != null && currentTab == 0) {
                refreshSummaryHeroCard()
                val newCard = buildCaptureCard(restoredItem, latestSnapshot?.accountingContext, newPending)
                pendingCardViews[restoredItem.id] = newCard
                val insertIdx = ignoredCardView?.takeIf { it.parent == container }?.let {
                    container.indexOfChild(it)
                } ?: container.childCount
                container.addView(newCard, insertIdx)
                refreshMergeTransferChips()

                if (currentScrollY > 0 && ignoredBeforeTop != null && ignoredCardView != null) {
                    val anchoredCard = ignoredCardView
                    container.post {
                        val newTop = anchoredCard?.top ?: return@post
                        val delta = newTop - ignoredBeforeTop
                        if (delta > 0) scrollView?.scrollBy(0, delta)
                    }
                }
            }

            toast("已恢复到待记")
            CaptureNotifier.refreshAllAsync(self)
        } catch (t: Throwable) {
            if (t is CancellationException) return@launch
            toast("恢复失败：${t.message ?: t.javaClass.simpleName}")
        } finally {
            statusUpdateInFlightIds.remove(item.id)
        }
    }
}

internal fun PendingListActivity.buildEmptyStateCard(): View {
    val emptyCard = CaptureUi.card(
        activity = this,
        paddingH = 24,
        paddingV = 36,
        radiusDp = 16,
    ).apply {
        gravity = Gravity.CENTER
    }
    val badge = FrameLayout(this).apply {
        background = CaptureUi.roundedBg(
            CaptureUi.successSoft(uiCtx),
            dp(999),
            dp(1),
            CaptureUi.successBorder(uiCtx),
        )
    }
    emptyCard.addView(
        badge,
        LinearLayout.LayoutParams(dp(52), dp(52)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            bottomMargin = dp(12)
        },
    )
    badge.addView(
        CaptureUi.icon(this, R.drawable.ic_check, 24, CaptureUi.success(uiCtx)),
        FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER),
    )
    emptyCard.addView(TextView(this).apply {
        text = "暂无待记账单"
        textSize = 16.5f
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(CaptureUi.textPrimary(uiCtx))
    })
    emptyCard.addView(TextView(this).apply {
        text = "捕获到的新收支会显示在这里"
        textSize = 13f
        gravity = Gravity.CENTER
        setTextColor(CaptureUi.textSecondary(uiCtx))
        setLineSpacing(0f, 1.25f)
        setPadding(dp(8), dp(6), dp(8), dp(18))
    })
    emptyCard.addView(
        CaptureUi.button(
            activity = this,
            text = "试记一笔",
            textColor = CaptureUi.brand(uiCtx),
            bgColor = CaptureUi.brandSoft(uiCtx),
            strokeColor = CaptureUi.brandBorder(uiCtx),
            paddingH = 18,
            paddingV = 10,
        ) { simulateCapture() }.apply {
            setOnLongClickListener {
                showCustomSimulateDialog()
                true
            }
        }
    )
    return emptyCard
}

internal fun PendingListActivity.buildCaptureCard(
    item: PaymentCapture,
    ctx: AccountingContext?,
    allPendingItems: List<PaymentCapture> = latestSnapshot?.pendingItems.orEmpty(),
): View {
    val self = this
    val card = CaptureUi.card(
        activity = this,
        paddingH = 15,
        paddingV = 13,
        radiusDp = 15,
    ).apply {
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = dp(10) }
    }

    // 第一行：来源徽章 + 商户名 + 时间 + 金额
    val topRow = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    topRow.addView(TextView(this).apply {
        textSize = 11f
        setTypeface(typeface, Typeface.BOLD)
        setPadding(dp(7), dp(2), dp(7), dp(2))
        CaptureUi.styleSourceBadge(this, uiCtx, item.source)
    })

    val titleCol = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = dp(8)
            marginEnd = dp(8)
        }
    }
    titleCol.addView(TextView(this).apply {
        text = CaptureMerchant.preferred(item)?.takeIf { it.isNotBlank() } ?: "未知商户"
        textSize = 14.5f
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(CaptureUi.textPrimary(uiCtx))
    })
    titleCol.addView(TextView(this).apply {
        text = buildString {
            append(rowTimeFormat.format(Date(item.paidAt)))
            item.paymentMethodRaw?.takeIf { it.isNotBlank() }?.let { raw ->
                append(" · ").append(raw)
            }
        }
        textSize = 11.5f
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        setTextColor(CaptureUi.textMuted(uiCtx))
    })
    topRow.addView(titleCol)

    val isRefund = CaptureTypeRules.isRefundLike(item.subType, item.needsRefundLink)
    val isIncome = item.billType == LocalBillType.TYPE_INCOME
    val isTransfer = CaptureTypeRules.isTransferLike(item.billType, item.subType)
    // 拆分状态提前声明：复选框在备注下，工作区紧随其后，靠闭包共享。
    // P0-7：内存为空时从落盘恢复，保证进程重建后按 captureId 恢复预览（见 SplitDraftStore）。
    val splitSubItems = splitDraftStore.drafts(item.id)
    val splitRequested = (item.splitRequested || splitSubItems.isNotEmpty()) &&
        !isTransfer && !isRefund
    var splitCheckBox: CheckBox? = null
    when {
        isRefund -> topRow.addView(TextView(this).apply {
            text = "退款"
            textSize = 10.5f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(CaptureUi.success(uiCtx))
            setPadding(dp(6), dp(2), dp(6), dp(2))
            background = CaptureUi.roundedBg(CaptureUi.successSoft(uiCtx), dp(6), dp(1), CaptureUi.successBorder(uiCtx))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = dp(6) }
        })
        isIncome -> topRow.addView(TextView(this).apply {
            text = "收入"
            textSize = 10.5f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(CaptureUi.success(uiCtx))
            setPadding(dp(6), dp(2), dp(6), dp(2))
            background = CaptureUi.roundedBg(CaptureUi.successSoft(uiCtx), dp(6), dp(1), CaptureUi.successBorder(uiCtx))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = dp(6) }
        })
        isTransfer -> topRow.addView(TextView(this).apply {
            text = if (CaptureTypeRules.isRepayment(item.billType, item.subType)) "还款" else "转账"
            textSize = 10.5f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(CaptureUi.brand(uiCtx))
            setPadding(dp(6), dp(2), dp(6), dp(2))
            background = CaptureUi.roundedBg(CaptureUi.brandSoft(uiCtx), dp(6), dp(1), CaptureUi.brandBorder(uiCtx))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = dp(6) }
        })
    }

    if (item.status == CaptureStatus.POSSIBLE_DUPLICATE) {
        topRow.addView(TextView(this).apply {
            text = "可能已记"
            textSize = 10.5f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(CaptureUi.warning(uiCtx))
            setPadding(dp(6), dp(2), dp(6), dp(2))
            background = CaptureUi.roundedBg(CaptureUi.warningSoft(uiCtx), dp(6), dp(1), CaptureUi.warningBorder(uiCtx))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = dp(6) }
        })
    }

    if (item.excludeFromStats) {
        topRow.addView(TextView(this).apply {
            text = "已排除统计"
            textSize = 10.5f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(CaptureUi.warning(uiCtx))
            setPadding(dp(6), dp(2), dp(6), dp(2))
            background = CaptureUi.roundedBg(CaptureUi.warningSoft(uiCtx), dp(6), dp(1), CaptureUi.warningBorder(uiCtx))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = dp(6) }
        })
    }

    val isMerged = item.channel?.contains("+") == true
    if (isMerged) {
        topRow.addView(TextView(this).apply {
            text = "多渠道合并"
            textSize = 10.5f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(CaptureUi.brand(uiCtx))
            setPadding(dp(6), dp(2), dp(6), dp(2))
            background = CaptureUi.roundedBg(CaptureUi.brandSoft(uiCtx), dp(6), dp(1), CaptureUi.brandBorder(uiCtx))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = dp(6) }
            setOnClickListener {
                showMergedDetailsDialog(item)
            }
        })
    }

    val amountPrefix = when {
        isIncome || isRefund -> "+"
        isTransfer -> ""
        else -> "-"
    }
    topRow.addView(TextView(this).apply {
        text = "$amountPrefix${formatAmount(item.amountCents)}"
        textSize = 17.5f
        setTypeface(typeface, Typeface.BOLD)
        fontFeatureSettings = "tnum"
        setTextColor(if (isIncome || isRefund) CaptureUi.success(uiCtx) else CaptureUi.textPrimary(uiCtx))
    })
    card.addView(topRow)

    // 胶囊区：流式自动换行（账户 / 分类或转入 / 账本 / 不计统计 / 关联账单 / 合为转账或拆开）
    val chipsFlow = ChipsFlowLayout(this, horizontalSpacing = dp(7), verticalSpacing = dp(7)).apply {
        setPadding(0, dp(10), 0, if (isRefund) dp(6) else dp(10))
    }
    fun chipWrapParams() = ViewGroup.LayoutParams(
        ViewGroup.LayoutParams.WRAP_CONTENT,
        ViewGroup.LayoutParams.WRAP_CONTENT,
    )

    val mappedAsset = item.assetName
    // 卡片是渲染快照：资产 chip 改选后要立刻反映到「直接入账 / 悬浮窗细改」的草稿里。
    var currentAsset = item.assetName
    val rawChannel = item.paymentMethodRaw
    val hasAsset = !mappedAsset.isNullOrBlank()
    val neutralRefundAsset = isRefund && rawChannel.isNullOrBlank()
    val okAssetStyle = hasAsset || neutralRefundAsset
    val assetText = when {
        hasAsset -> "账户 · $mappedAsset"
        !rawChannel.isNullOrBlank() -> "绑定账户 · $rawChannel"
        isRefund -> "退回 · 原账户"
        else -> "选择账户"
    }
    val assetChip = CaptureUi.chip(
        activity = this,
        text = assetText,
        textColor = if (okAssetStyle) CaptureUi.textSecondary(uiCtx) else CaptureUi.warning(uiCtx),
        bgColor = if (okAssetStyle) CaptureUi.bgSubtle(uiCtx) else CaptureUi.warningSoft(uiCtx),
        strokeColor = if (okAssetStyle) CaptureUi.border(uiCtx) else CaptureUi.warningBorder(uiCtx),
        trailingIconRes = R.drawable.ic_chevron_down,
        trailingIconTint = if (okAssetStyle) CaptureUi.textSecondary(uiCtx) else CaptureUi.warning(uiCtx),
    ) {
        showAssetPicker(resolveLatestPendingItem(item), ctx) { picked ->
            currentAsset = picked.takeIf { it.isNotBlank() }
        }
    }.apply {
        maxWidth = dp(190)
    }
    pendingAssetChips[item.id] = assetChip
    chipsFlow.addView(assetChip, chipWrapParams())

    var currentCategory = item.categoryName
    var currentCategorySource = item.categorySource
    fun styleCategoryChip(tv: TextView, cat: String?, source: String? = currentCategorySource) {
        // 退款分类跟随原账单，备注/AI 不覆盖。
        if (isRefund) return
        stylePendingCategoryChip(tv, cat, source)
    }
    val categoryOnClick: (() -> Unit)? = if (isRefund) {
        null
    } else {
        fun() { showCategoryPicker(resolveLatestPendingItem(item), ctx) }
    }
    val categoryChip = CaptureUi.chip(
        activity = this,
        text = "",
        textColor = CaptureUi.success(uiCtx),
        bgColor = CaptureUi.successSoft(uiCtx),
        trailingIconRes = if (isRefund) null else R.drawable.ic_chevron_down,
        trailingIconTint = CaptureUi.success(uiCtx),
        onClick = categoryOnClick,
    )
    // 退款卡分类显示原账单分类（无箭头、不可点，避免和关联入口抢语义）。
    fun applyRefundCategory(cat: String?) {
        val ok = !cat.isNullOrBlank()
        categoryChip.text = if (ok) "分类 · $cat" else "待关联原账单"
        categoryChip.setTextColor(if (ok) CaptureUi.success(uiCtx) else CaptureUi.textMuted(uiCtx))
        categoryChip.background = CaptureUi.roundedBg(
            fillColor = if (ok) CaptureUi.successSoft(uiCtx) else CaptureUi.bgSubtle(uiCtx),
            radiusPx = dp(8),
            strokeWidthPx = dp(1),
            strokeColor = if (ok) CaptureUi.successBorder(uiCtx) else CaptureUi.border(uiCtx),
        )
        categoryChip.setCompoundDrawables(null, null, null, null)
    }
    if (isRefund) {
        if ((item.refundSourceBillId ?: 0L) > 0L) {
            categoryChip.text = "分类 · 读取中…"
            categoryChip.setTextColor(CaptureUi.textMuted(uiCtx))
            categoryChip.background = CaptureUi.roundedBg(CaptureUi.bgSubtle(uiCtx), dp(8), dp(1), CaptureUi.border(uiCtx))
            categoryChip.setCompoundDrawables(null, null, null, null)
        } else {
            categoryChip.visibility = View.GONE
        }
    } else {
        styleCategoryChip(categoryChip, currentCategory, currentCategorySource)
        if (isTransfer) {
            categoryChip.visibility = View.GONE
        } else {
            categoryChip.visibility = if (splitRequested) View.GONE else View.VISIBLE
        }
        pendingCategoryChips[item.id] = categoryChip
        pendingCategorySources[item.id] = currentCategorySource
    }
    chipsFlow.addView(categoryChip, chipWrapParams())
    if (isTransfer) {
        val hasToAsset = !item.toAssetName.isNullOrBlank()
        val toChip = CaptureUi.chip(
            activity = this,
            text = if (hasToAsset) "到 · ${item.toAssetName}" else "选择转入账户",
            textColor = if (hasToAsset) CaptureUi.textSecondary(uiCtx) else CaptureUi.warning(uiCtx),
            bgColor = if (hasToAsset) CaptureUi.bgSubtle(uiCtx) else CaptureUi.warningSoft(uiCtx),
            strokeColor = if (hasToAsset) CaptureUi.border(uiCtx) else CaptureUi.warningBorder(uiCtx),
            trailingIconRes = R.drawable.ic_chevron_down,
            trailingIconTint = if (hasToAsset) CaptureUi.textSecondary(uiCtx) else CaptureUi.warning(uiCtx),
            onClick = { showToAssetPicker(resolveLatestPendingItem(item)) },
        ).apply {
            maxWidth = dp(180)
        }
        chipsFlow.addView(toChip, chipWrapParams())
    }

    var currentBook = resolveCaptureBook(item, ctx)
    fun styleBookChip(tv: TextView, book: String) {
        tv.text = "账本 · $book"
        tv.setTextColor(CaptureUi.textSecondary(uiCtx))
        tv.background = CaptureUi.rippleBg(
            fillColor = CaptureUi.bgSubtle(uiCtx),
            radiusPx = dp(8),
            strokeWidthPx = dp(1),
            strokeColor = CaptureUi.border(uiCtx),
        )
        CaptureUi.applyTrailingIcon(
            tv,
            self,
            R.drawable.ic_chevron_down,
            CaptureUi.textSecondary(uiCtx),
            10,
        )
    }
    lateinit var bookChip: TextView
    bookChip = CaptureUi.chip(
        activity = this,
        text = "",
        textColor = CaptureUi.textSecondary(uiCtx),
        bgColor = CaptureUi.bgSubtle(uiCtx),
    ) {
        showBookPicker(resolveLatestPendingItem(item), ctx) { selectedBook ->
            currentBook = selectedBook
            styleBookChip(bookChip, selectedBook)
        }
    }
    styleBookChip(bookChip, currentBook)
    pendingBookChips[item.id] = bookChip
    chipsFlow.addView(bookChip, chipWrapParams())

    var currentExcludeStats = item.excludeFromStats
    fun styleExcludeStatsChip(tv: TextView, excluded: Boolean) {
        if (excluded) {
            tv.text = "已排除统计"
            tv.setTextColor(CaptureUi.warning(uiCtx))
            tv.background = CaptureUi.rippleBg(
                fillColor = CaptureUi.warningSoft(uiCtx),
                radiusPx = dp(8),
                strokeWidthPx = dp(1),
                strokeColor = CaptureUi.warningBorder(uiCtx),
            )
        } else {
            tv.text = "不计入统计"
            tv.setTextColor(CaptureUi.textMuted(uiCtx))
            tv.background = CaptureUi.rippleBg(
                fillColor = CaptureUi.bgSubtle(uiCtx),
                radiusPx = dp(8),
                strokeWidthPx = dp(1),
                strokeColor = CaptureUi.border(uiCtx),
            )
        }
    }
    lateinit var excludeStatsChip: TextView
    excludeStatsChip = CaptureUi.chip(
        activity = this,
        text = "不计入统计",
        textColor = CaptureUi.textMuted(uiCtx),
        bgColor = CaptureUi.bgSubtle(uiCtx),
        strokeColor = CaptureUi.border(uiCtx),
    ) {
        val nextExcluded = !resolveLatestPendingItem(item).excludeFromStats
        currentExcludeStats = nextExcluded
        applyPendingSnapshotUpdate(item.id) { it.copy(excludeFromStats = nextExcluded) }
        styleExcludeStatsChip(excludeStatsChip, nextExcluded)
        scope.launch {
            withContext(Dispatchers.IO) {
                CaptureApp.from(self).repository
                    .updateExcludeFromStats(item.id, nextExcluded)
            }
        }
        if (nextExcluded) {
            toast("已设为「不计入统计」")
        } else {
            toast("已恢复为计入统计")
        }
    }
    styleExcludeStatsChip(excludeStatsChip, currentExcludeStats)
    chipsFlow.addView(excludeStatsChip, chipWrapParams())

    // 普通收入关联入口（可选）
    if (isIncome && !isRefund && !isTransfer) {
        val linkChip = CaptureUi.chip(
            activity = this,
            text = if ((item.refundSourceBillId ?: 0L) > 0L) "已关联" else "关联账单",
            textColor = CaptureUi.warning(uiCtx),
            bgColor = CaptureUi.warningSoft(uiCtx),
            strokeColor = CaptureUi.warningBorder(uiCtx),
            trailingIconRes = R.drawable.ic_chevron_down,
            trailingIconTint = CaptureUi.warning(uiCtx),
            onClick = { showRefundSourcePicker(resolveLatestPendingItem(item)) },
        )
        chipsFlow.addView(linkChip, chipWrapParams())
    }

    // 普通支出/收入且存在同金额反向未合并待记记录时，提供「合为转账」入口
    val isPlainForTransferMerge = !isRefund && !isTransfer &&
        (PendingTransferPairer.isPlainExpense(item) || PendingTransferPairer.isPlainIncome(item))
    if (isPlainForTransferMerge) {
        val hasTransferCandidates = PendingTransferPairer
            .findTransferCandidates(item, allPendingItems)
            .isNotEmpty()
        val mergeTransferChip = CaptureUi.chip(
            activity = this,
            text = "合为转账",
            textColor = CaptureUi.brand(uiCtx),
            bgColor = CaptureUi.brandSoft(uiCtx),
            strokeColor = CaptureUi.brandBorder(uiCtx),
            onClick = { showMergeTransferDialog(resolveLatestPendingItem(item)) },
        ).apply {
            visibility = if (hasTransferCandidates) View.VISIBLE else View.GONE
        }
        pendingMergeTransferChips[item.id] = mergeTransferChip
        chipsFlow.addView(mergeTransferChip, chipWrapParams())
    }

    // 转账/还款卡片提供「拆开」入口（拆开已合并记录，或将单条转账拆成收支/改类型）
    if (isTransfer) {
        val splitTransferChip = CaptureUi.chip(
            activity = this,
            text = "拆开",
            textColor = CaptureUi.textMuted(uiCtx),
            bgColor = CaptureUi.bgSubtle(uiCtx),
            strokeColor = CaptureUi.border(uiCtx),
            onClick = { showSplitTransferDialog(resolveLatestPendingItem(item)) },
        )
        chipsFlow.addView(splitTransferChip, chipWrapParams())
    }

    card.addView(chipsFlow)

    // 退款关联：单行对齐展示关联入口、取消关联与「转为普通收入」。
    if (isRefund) {
        val linked = (item.refundSourceBillId ?: 0L) > 0L
        fun rowParams() = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { marginEnd = dp(8) }

        val refundRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(2), 0, dp(6))
        }
        val linkChip = CaptureUi.chip(
            activity = this,
            text = if (linked) "已关联：读取中…" else "关联退款",
            textColor = if (linked) CaptureUi.success(uiCtx) else CaptureUi.warning(uiCtx),
            bgColor = if (linked) CaptureUi.successSoft(uiCtx) else CaptureUi.warningSoft(uiCtx),
            strokeColor = if (linked) CaptureUi.successBorder(uiCtx) else CaptureUi.warningBorder(uiCtx),
            trailingIconRes = R.drawable.ic_chevron_down,
            trailingIconTint = if (linked) CaptureUi.success(uiCtx) else CaptureUi.warning(uiCtx),
            onClick = { showRefundSourcePicker(resolveLatestPendingItem(item)) },
        ).apply {
            maxWidth = dp(196)
        }
        refundRow.addView(linkChip, rowParams())

        if (linked) {
            refundRow.addView(
                CaptureUi.chip(
                    activity = this,
                    text = getString(R.string.refund_unlink),
                    textColor = CaptureUi.textSecondary(uiCtx),
                    bgColor = CaptureUi.bgSubtle(uiCtx),
                    strokeColor = CaptureUi.border(uiCtx),
                    onClick = {
                        scope.launch {
                            withContext(Dispatchers.IO) {
                                CaptureApp.from(self).repository
                                    .unlinkRefundSource(item.id)
                            }
                            toast("已取消关联")
                            load()
                        }
                    },
                ),
                rowParams(),
            )
        }

        refundRow.addView(
            View(this),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        val convertChip = CaptureUi.chip(
            activity = this,
            text = "改为一般收入",
            textColor = CaptureUi.textMuted(uiCtx),
            bgColor = CaptureUi.bgSubtle(uiCtx),
            strokeColor = CaptureUi.border(uiCtx),
            onClick = { convertRefundToNormalIncome(resolveLatestPendingItem(item)) },
        )
        refundRow.addView(
            convertChip,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        card.addView(refundRow)

        // 分类 chip 跟随原账单分类；关联后异步补上分类与金额。
        item.refundSourceBillId?.takeIf { it > 0L }?.let { sourceId ->
            scope.launch {
                val source = withContext(Dispatchers.IO) {
                    runCatching { AppDatabase.getDatabase(self).billDao().getBillById(sourceId) }
                        .getOrNull()
                }
                if (source == null) {
                    applyRefundCategory(null)
                    linkChip.text = "已关联：原账单"
                } else {
                    applyRefundCategory(source.categoryName)
                    linkChip.text = "已关联：${source.categoryName.ifBlank { "支出" }} " +
                        String.format(Locale.CHINA, "¥%.2f", source.amount)
                }
            }
        }
    }

    if (!item.ruleName.isNullOrBlank()) {
        card.addView(TextView(this).apply {
            text = "命中规则：${item.ruleName}"
            textSize = 10.5f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(CaptureUi.textMuted(uiCtx))
            setPadding(0, dp(0), 0, dp(5))
        })
    }

    // 第三行：无感自动保存备注框（打字 280ms 只落库并匹配本地规则；AI 只在失焦/完成时调一次）
    var aiRequestedFor: String? = null
    val noteInput = EditText(this).apply {
        setText(item.note.orEmpty())
        hint = "添加备注（自动归类）"
        textSize = 13f
        setTextColor(CaptureUi.textPrimary(uiCtx))
        setHintTextColor(CaptureUi.textMuted(uiCtx))
        isSingleLine = true
        imeOptions = EditorInfo.IME_ACTION_DONE
        setPadding(dp(11), dp(8), dp(11), dp(8))
        background = CaptureUi.roundedBg(CaptureUi.bgSubtle(uiCtx), dp(9), dp(1), CaptureUi.border(uiCtx))
    }
    noteInput.addTextChangedListener(object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
        override fun afterTextChanged(s: Editable?) {
            val newNote = s?.toString()?.trim().orEmpty()
            aiRequestedFor = null
            noteSaveJobs[item.id]?.cancel()
            noteSaveJobs[item.id] = scope.launch {
                // 600ms 防抖：只落库 + 跑本地规则；AI 仍在失焦/完成时触发，避免边打字边烧请求。
                delay(600L)
                val updated = withContext(Dispatchers.IO) {
                    CaptureApp.from(self)
                        .repository
                        .updateNoteAndReclassify(self, item.id, newNote)
                }
                if (updated != null) {
                    val prev = resolveLatestPendingItem(item)
                    applyPendingSnapshotUpdate(item.id) { current ->
                        current.copy(
                            note = updated.note,
                            categoryName = updated.categoryName,
                            categorySource = updated.categorySource,
                            categoryRuleId = updated.categoryRuleId,
                        )
                    }
                    if (updated.categoryName != prev.categoryName ||
                        updated.categorySource != prev.categorySource
                    ) {
                        currentCategory = updated.categoryName
                        currentCategorySource = updated.categorySource
                        pendingCategorySources[item.id] = currentCategorySource
                        styleCategoryChip(categoryChip, currentCategory, currentCategorySource)
                        updateSummaryStatsOnly()
                    }
                }
            }
        }
    })

    fun triggerAiClassify() {
        // 退款 / 转账不按备注归类：否则卡片会卡在「归类中…」或误提示替换「退款」。
        if (isRefund || isTransfer) return
        val note = noteInput.text?.toString()?.trim().orEmpty()
        if (note.isEmpty()) return
        val latestItem = resolveLatestPendingItem(item)
        val latestCat = latestItem.categoryName
        if (!latestCat.isNullOrBlank()) {
            scope.launch {
                val matched = withContext(Dispatchers.IO) {
                    CaptureRuleMatcher.resolveNoteCategory(self, note)
                }
                if (matched != null && matched != latestCat) {
                    CaptureUi.showConfirmDialog(
                        activity = self,
                        title = "发现匹配分类规则",
                        message = "备注「$note」命中分类规则「$matched」，是否替换当前分类「$latestCat」？",
                        positiveText = "替换为 $matched",
                        negativeText = "保留原分类",
                    ) {
                        scope.launch {
                            val fresh = resolveLatestPendingItem(item)
                            val updated = withContext(Dispatchers.IO) {
                                CaptureApp.from(self).repository.updateDraft(
                                    context = self,
                                    id = item.id,
                                    note = note,
                                    assetName = fresh.assetName,
                                    categoryName = matched,
                                    categorySource = CategorySource.RULE,
                                )
                            }
                            if (updated != null) {
                                currentCategory = matched
                                currentCategorySource = CategorySource.RULE
                                pendingCategorySources[item.id] = currentCategorySource
                                applyPendingSnapshotUpdate(item.id) { current ->
                                    current.copy(
                                        note = updated.note,
                                        categoryName = matched,
                                        categorySource = CategorySource.RULE,
                                    )
                                }
                                styleCategoryChip(categoryChip, currentCategory, currentCategorySource)
                                updateSummaryStatsOnly()
                            }
                        }
                    }
                }
            }
            return
        }
        if (aiRequestedFor == note) return
        aiRequestedFor = note
        // 归类期间给 chip 一个轻提示，避免用户以为没反应。
        categoryChip.text = "归类中…"
        categoryChip.setTextColor(CaptureUi.textMuted(uiCtx))
        categoryChip.background = CaptureUi.roundedBg(
            CaptureUi.bgSubtle(uiCtx), dp(8), dp(1), CaptureUi.border(uiCtx),
        )
        scope.launch {
            // 先等 600ms 防抖落库，确保 AI 看到的是这条备注，且本地规则已先跑过。
            noteSaveJobs[item.id]?.join()
            val updated = withContext(Dispatchers.IO) {
                val repository = CaptureApp.from(self).repository
                CaptureNoteClassifier.classifyAndApply(
                    context = self,
                    client = bridge,
                    repository = repository,
                    captureId = item.id,
                )
            }
            val latestAfter = resolveLatestPendingItem(item)
            if (updated != null &&
                (updated.categoryName != latestAfter.categoryName ||
                    updated.categorySource != latestAfter.categorySource)
            ) {
                currentCategory = updated.categoryName
                currentCategorySource = updated.categorySource
                pendingCategorySources[item.id] = currentCategorySource
                applyPendingSnapshotUpdate(item.id) { current ->
                    current.copy(
                        categoryName = updated.categoryName,
                        categorySource = updated.categorySource,
                    )
                }
                updateSummaryStatsOnly()
                styleCategoryChip(categoryChip, currentCategory, currentCategorySource)
            } else {
                // 无论有没有新分类，都立即刷新 chip，别停在「归类中…」。
                styleCategoryChip(categoryChip, latestAfter.categoryName, latestAfter.categorySource)
            }
        }
    }

    noteInput.setOnFocusChangeListener { _, hasFocus ->
        noteInput.background = CaptureUi.roundedBg(
            if (hasFocus) CaptureUi.bgSurface(uiCtx) else CaptureUi.bgSubtle(uiCtx),
            dp(9),
            dp(1),
            if (hasFocus) CaptureUi.borderFocus(uiCtx) else CaptureUi.border(uiCtx),
        )
        if (!hasFocus) triggerAiClassify()
    }
    noteInput.setOnEditorActionListener { _, actionId, _ ->
        if (actionId == EditorInfo.IME_ACTION_DONE) {
            triggerAiClassify()
            noteInput.clearFocus()
            true
        } else {
            false
        }
    }
    card.addView(noteInput)

    // 拆分入口回到备注下面：普通支出/收入才显示复选框，勾选后展开下方明细区。
    if (!isRefund && !isTransfer) {
        val cb = CheckBox(this).apply {
            text = "拆分为多笔"
            textSize = 12f
            setTextColor(CaptureUi.textSecondary(uiCtx))
            isChecked = splitRequested
            buttonTintList = ColorStateList.valueOf(CaptureUi.brand(uiCtx))
            setPadding(0, dp(4), 0, dp(4))
        }
        splitCheckBox = cb
        card.addView(cb)
    }

    // 备注框下的“拆分记账”工作区（入口是上面的复选框，状态由 PendingSplitWorkArea 持有）
    var primaryButton: TextView? = null
    var btnQuickRecord: View? = null

    val splitArea = PendingSplitWorkArea(
        host = this,
        item = item,
        ctx = ctx,
        noteInput = noteInput,
        categoryChip = categoryChip,
        splitCheckBox = splitCheckBox,
        isRefund = isRefund,
        isTransfer = isTransfer,
        quickRecordButton = { btnQuickRecord },
        primaryButton = { primaryButton },
        initialRequested = splitRequested,
        items = splitSubItems,
    )
    card.addView(splitArea.view)
    // 第四行：操作栏（直接入账 / 拆分入账 / 悬浮窗改 / 不计）
    val actionRow = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(0, dp(10), 0, 0)
    }
    val isInitialEmptySplit = splitArea.requested && splitArea.items.isEmpty()
    val btnPrimary = CaptureUi.button(
        activity = this,
        text = if (splitArea.requested) {
            val activeCount = splitArea.items.count { it.amountCents > 0L }
            if (splitArea.items.isEmpty()) "拆分入账 (0)" else "确认拆分入账 (${activeCount}笔)"
        } else {
            "直接入账"
        },
        textColor = if (isInitialEmptySplit) CaptureUi.textMuted(uiCtx) else CaptureUi.onBrand(uiCtx),
        bgColor = if (isInitialEmptySplit) CaptureUi.bgSubtle(uiCtx) else CaptureUi.brand(uiCtx),
        strokeColor = if (isInitialEmptySplit) CaptureUi.border(uiCtx) else Color.TRANSPARENT,
        radiusDp = 10,
        paddingV = 8,
        textSizeSp = 13f,
    ) {
        val draftNote = noteInput.text?.toString()?.trim().orEmpty()
        val latest = latestSnapshot?.pendingItems?.firstOrNull { it.id == item.id }
        val draft = resolveLatestPendingDraft(
            item = item,
            draftNote = draftNote,
            fallbackAsset = currentAsset,
            fallbackBook = currentBook,
            fallbackCategory = currentCategory,
            fallbackExcludeStats = currentExcludeStats,
            splitRequested = splitArea.requested,
            latestItem = latest,
        )
        if (splitArea.requested) {
            if (splitArea.items.isEmpty()) {
                toast("还没有明细，请先点上方「按备注拆单」或「+」添加")
                if (draftNote.isBlank()) {
                    noteInput.requestFocus()
                }
                return@button
            } else {
                val activeItems = splitArea.items.filter { it.amountCents > 0L }
                if (activeItems.isEmpty()) {
                    toast("没有金额大于 0 的明细，请先补填金额")
                    return@button
                }
                val total = draft.amountCents ?: 0L
                val currentSum = activeItems.sumOf { it.amountCents }
                val diff = total - currentSum
                if (diff < 0L) {
                    val excessYuan = String.format(Locale.CHINA, "%.2f", -diff / 100.0)
                    CaptureUi.showConfirmDialog(
                        activity = self,
                        title = "明细合计超出实付",
                        message = "明细合计超出实付 ¥$excessYuan（可能使用了优惠券）。可按比例分摊优惠后入账，或返回手动调整每条价格。",
                        positiveText = "按比例分摊并入账",
                        negativeText = "继续手动调价",
                    ) {
                        val adjusted = SplitAmounts.applyDiscountProportionallyIgnoringZero(
                            items = splitArea.items.map {
                                SplitAmounts.Item(
                                    name = it.name,
                                    amountCents = it.amountCents,
                                    inferred = it.inferred,
                                )
                            },
                            targetTotalCents = total,
                        )
                        if (adjusted == null) {
                            toast("当前明细无法按比例分摊，请手动调整每条价格")
                            return@showConfirmDialog
                        }
                        for (i in splitArea.items.indices) {
                            splitArea.items[i] = splitArea.items[i].copy(amountCents = adjusted[i].amountCents)
                        }
                        splitArea.render()
                        val toImport = splitArea.items.filter { it.amountCents > 0L }
                        scope.launch { performGroupImport(draft, toImport) }
                    }
                    return@button
                }
                if (diff > 0L) {
                    CaptureUi.showConfirmDialog(
                        activity = self,
                        title = "拆分金额未配平",
                        message = "明细合计还差 ¥${String.format(Locale.CHINA, "%.2f", diff / 100.0)}，是否自动补齐一条差额调整项后入账？",
                        positiveText = "补齐并入账",
                        negativeText = "继续修改",
                    ) {
                        splitArea.items.add(
                            CaptureBridgeClient.SplitItem(
                                name = "差额调整",
                                amountCents = diff,
                                categoryName = "其他",
                                inferred = true,
                            ),
                        )
                        splitArea.render()
                        val toImport = splitArea.items.filter { it.amountCents > 0L }
                        scope.launch { performGroupImport(draft, toImport) }
                    }
                    return@button
                }
                scope.launch { performGroupImport(draft, activeItems) }
            }
        } else {
            directImport(draft)
        }
    }
    primaryButton = btnPrimary
    btnPrimary.isEnabled = !isInitialEmptySplit

    btnQuickRecord = CaptureUi.button(
        activity = this,
        text = "详细编辑",
        textColor = CaptureUi.textSecondary(uiCtx),
        bgColor = CaptureUi.bgSubtle(uiCtx),
        strokeColor = CaptureUi.border(uiCtx),
        radiusDp = 10,
        paddingV = 8,
        textSizeSp = 13f,
    ) {
        val draftNote = noteInput.text?.toString()?.trim().orEmpty()
        val latest = latestSnapshot?.pendingItems?.firstOrNull { it.id == item.id }
        val draft = resolveLatestPendingDraft(
            item = item,
            draftNote = draftNote,
            fallbackAsset = currentAsset,
            fallbackBook = currentBook,
            fallbackCategory = currentCategory,
            fallbackExcludeStats = currentExcludeStats,
            splitRequested = splitArea.requested,
            latestItem = latest,
        )
        openQuickRecord(draft)
    }.apply {
        visibility = if (splitArea.requested) View.GONE else View.VISIBLE
    }

    // 备注下的复选框展开/收起工作区（勾选状态与 splitArea.requested 单一来源）。
    splitCheckBox?.setOnCheckedChangeListener { _, checked ->
        if (checked != splitArea.requested) splitArea.applyRequested(checked)
    }
    if (splitArea.requested) {
        splitArea.render()
    }
    actionRow.addView(
        btnPrimary,
        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.2f).apply { marginEnd = dp(8) },
    )
    actionRow.addView(
        btnQuickRecord,
        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) },
    )
    actionRow.addView(
        CaptureUi.button(
            activity = this,
            text = "跳过",
            textColor = CaptureUi.textMuted(uiCtx),
            bgColor = CaptureUi.bgSubtle(uiCtx),
            radiusDp = 10,
            paddingH = 12,
            paddingV = 8,
            textSizeSp = 12.5f,
            bold = false,
        ) { ignore(item) },
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT),
    )
    card.addView(actionRow)

    return card
}

internal fun PendingListActivity.showMergedDetailsDialog(item: PaymentCapture) {
    val self = this
    val app = CaptureApp.from(this)
    scope.launch {
        val children = withContext(Dispatchers.IO) {
            app.repository.listMergedChildren(item.id)
        }
        val root = LinearLayout(self).apply {
            orientation = LinearLayout.VERTICAL
        }
        var dialogRef: Dialog? = null

        val headerBox = LinearLayout(self).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(4), dp(18), dp(10))
        }
        headerBox.addView(CaptureUi.sheetHandle(self))
        headerBox.addView(
            CaptureUi.sheetHeader(
                activity = self,
                title = "多渠道合并详情",
                subtitle = "${item.channel ?: "多渠道"} · ${formatAmount(item.amountCents)}",
            ) { dialogRef?.dismiss() },
        )
        root.addView(headerBox)

        val container = LinearLayout(self).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(4), dp(18), dp(12))
        }

        val descTv = TextView(self).apply {
            text = "由多条渠道记录合并而成 · ${formatAmount(item.amountCents)}"
            textSize = 13f
            setTextColor(CaptureUi.textSecondary(uiCtx))
            setLineSpacing(0f, 1.25f)
        }
        container.addView(descTv)

        val divider = View(self).apply {
            setBackgroundColor(CaptureUi.divider(uiCtx))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply {
                topMargin = dp(10)
                bottomMargin = dp(10)
            }
        }
        container.addView(divider)

        val mainHeader = TextView(self).apply {
            text = "主账单记录"
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(CaptureUi.textPrimary(uiCtx))
        }
        container.addView(mainHeader)

        val mainDetail = TextView(self).apply {
            text = "来源: ${CaptureUi.friendlySourceLabel(item.source)} · 商户: ${item.merchant ?: "未知"} · 资产: ${item.assetName ?: item.paymentMethodRaw ?: "未分配"}\n时间: ${rowTimeFormat.format(Date(item.paidAt))}"
            textSize = 12.5f
            setTextColor(CaptureUi.textMuted(uiCtx))
            setLineSpacing(0f, 1.25f)
            setPadding(0, dp(4), 0, dp(12))
        }
        container.addView(mainDetail)

        if (children.isEmpty()) {
            val emptyTv = TextView(self).apply {
                text = "未查到子记录明细（可能由同渠道并发重发合并）"
                textSize = 12.5f
                setTextColor(CaptureUi.textMuted(uiCtx))
            }
            container.addView(emptyTv)
        } else {
            val subHeader = TextView(self).apply {
                text = "已合并的子记录 (${children.size} 笔)"
                textSize = 13f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(CaptureUi.textPrimary(uiCtx))
            }
            container.addView(subHeader)

            for (child in children) {
                val childRow = LinearLayout(self).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = CaptureUi.roundedBg(
                        CaptureUi.bgSubtle(uiCtx),
                        dp(10),
                        dp(1),
                        CaptureUi.border(uiCtx),
                    )
                    setPadding(dp(12), dp(9), dp(10), dp(9))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { topMargin = dp(6) }
                }

                val infoCol = LinearLayout(self).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = dp(8)
                    }
                }
                val childChan = child.channel?.takeIf { it.isNotBlank() }
                    ?: CaptureUi.friendlySourceLabel(child.source)
                infoCol.addView(TextView(self).apply {
                    text = "$childChan · ${child.merchant ?: "无商户"}"
                    textSize = 13f
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(CaptureUi.textPrimary(uiCtx))
                })
                infoCol.addView(TextView(self).apply {
                    text = rowTimeFormat.format(Date(child.paidAt))
                    textSize = 11.5f
                    setTextColor(CaptureUi.textMuted(uiCtx))
                })
                childRow.addView(infoCol)

                val unmergeBtn = CaptureUi.chip(
                    activity = self,
                    text = "解除合并",
                    textColor = CaptureUi.danger(uiCtx),
                    bgColor = CaptureUi.dangerSoft(uiCtx),
                    strokeColor = CaptureUi.dangerBorder(uiCtx),
                ) {
                    dialogRef?.dismiss()
                    scope.launch {
                        val ok = withContext(Dispatchers.IO) {
                            app.repository.unmerge(child.id)
                        }
                        if (ok) {
                            toast("已解除合并，该记录已恢复到待记")
                            load()
                        }
                    }
                }
                childRow.addView(unmergeBtn)

                container.addView(childRow)
            }
        }

        val scroll = ScrollView(self).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
            addView(container)
        }
        root.addView(scroll)

        val footer = LinearLayout(self).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(8), dp(18), dp(14))
        }
        footer.addView(
            CaptureUi.button(
                activity = self,
                text = "知道了",
                textColor = CaptureUi.onBrand(uiCtx),
                bgColor = CaptureUi.brand(uiCtx),
                radiusDp = 11,
                paddingV = 10,
                textSizeSp = 13.5f,
            ) { dialogRef?.dismiss() },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        root.addView(footer)

        dialogRef = CaptureUi.showBottomSheet(self, root, cancelable = true)
    }
}

internal fun PendingListActivity.findNoteInput(root: View?): EditText? {
    if (root == null) return null
    if (root is EditText) return root
    if (root is ViewGroup) {
        for (i in 0 until root.childCount) {
            val found = findNoteInput(root.getChildAt(i))
            if (found != null) return found
        }
    }
    return null
}

internal fun PendingListActivity.focusPendingNote(itemId: String) {
    val card = pendingCardViews[itemId] ?: return
    val scroll = bodyFrame.getChildAt(0) as? ScrollView
    if (scroll != null) {
        scroll.post {
            card.requestFocus()
            val input = findNoteInput(card) ?: return@post
            input.requestFocus()
            input.setSelection(input.text?.length ?: 0)
        }
    } else {
        val input = findNoteInput(card) ?: return
        input.requestFocus()
        input.setSelection(input.text?.length ?: 0)
    }
}

/** P1-5/P2-5 批量结果「去卡片检查」入口：滚动到指定待记卡片。 */
internal fun PendingListActivity.scrollToCard(itemId: String) {
    val card = pendingCardViews[itemId] ?: run {
        toast("该笔已不在待记列表")
        return
    }
    val scroll = bodyFrame.getChildAt(0) as? ScrollView
    if (scroll != null) {
        scroll.post { scroll.smoothScrollTo(0, card.top) }
    }
}

/** 转为普通收入：不再二次确认、不弹分类器，直接转换后聚焦备注走备注链路（P1-4/P2-3 同口径）。 */
internal fun PendingListActivity.refreshSinglePendingCard(updated: PaymentCapture) {
    val snapshot = latestSnapshot ?: run {
        load()
        return
    }
    val updatedPending = snapshot.pendingItems.map { if (it.id == updated.id) updated else it }
    latestSnapshot = snapshot.copy(pendingItems = updatedPending)
    val container = inboxContainer
    val oldCard = pendingCardViews[updated.id]
    if (container == null || oldCard == null || oldCard.parent !== container || currentTab != 0) {
        load()
        return
    }
    val index = container.indexOfChild(oldCard)
    val newCard = buildCaptureCard(updated, snapshot.accountingContext, updatedPending)
    pendingCardViews[updated.id] = newCard
    container.removeView(oldCard)
    container.addView(newCard, index.coerceAtMost(container.childCount))
    refreshMergeTransferChips()
    refreshSummaryHeroCard()
}

internal fun PendingListActivity.convertRefundToNormalIncome(item: PaymentCapture) {
    val self = this
    // 点一下直接转换：repository 已写 billType=收入、subType=普通、needsRefundLink=false、refundSourceBillId=null。
    scope.launch {
        val updated = withContext(Dispatchers.IO) {
            CaptureApp.from(self).repository
                .markAsNormalIncome(item.id)
        } ?: return@launch
        toast("已转普通收入，可以输入备注智能分类")
        refreshSinglePendingCard(updated)
        // 刷新后聚焦备注框，不打开分类选择器；之后打字走备注→规则→AI 链路，点直接入账才入账。
        focusPendingNote(updated.id)
        CaptureNotifier.refreshAll(self)
    }
}

internal fun PendingListActivity.ignore(item: PaymentCapture) {
    val self = this
    if (!statusUpdateInFlightIds.add(item.id)) return
    splitDraftStore.remove(item.id)
    scope.launch {
        try {
            withContext(Dispatchers.IO) {
                CaptureApp.from(self).repository
                    .updateStatus(item.id, CaptureStatus.IGNORED, notify = false)
            }
            CaptureInboxEvents.notifyChanged(reloadInbox = false)

            val snapshot = latestSnapshot ?: return@launch
            val ignoredItem = item.copy(status = CaptureStatus.IGNORED)
            val newPending = snapshot.pendingItems.filterNot { it.id == item.id }
            val newIgnored = (listOf(ignoredItem) + snapshot.ignoredItems.filterNot { it.id == item.id })
                .take(50)
            latestSnapshot = snapshot.copy(pendingItems = newPending, ignoredItems = newIgnored)

            val scrollView = bodyFrame.getChildAt(0) as? ScrollView
            val scroll = scrollView?.scrollY ?: 0
            var removedAbove = 0
            val removedCard = pendingCardViews.remove(item.id)?.also { card ->
                if (card.top < scroll) removedAbove = card.height
                CaptureUi.animateCardExit(card) {
                    (card.parent as? ViewGroup)?.removeView(card)
                }
            }
            pendingCategoryChips.remove(item.id)
            pendingCategorySources.remove(item.id)
            pendingAssetChips.remove(item.id)
            pendingBookChips.remove(item.id)
            pendingMergeTransferChips.remove(item.id)

            refreshMergeTransferChips()
            updateInboxTabCount(newPending)
            if (newPending.isEmpty() && removedCard != null) {
                removedCard.postDelayed({ refreshSummaryHeroCard() }, 155L)
            } else {
                refreshSummaryHeroCard()
            }

            val container = inboxContainer
            val existingIgnoredCard = ignoredCardView
            if (existingIgnoredCard != null && existingIgnoredCard.parent == container) {
                ignoredTitleView?.text = ignoredTitleText(newIgnored.size)
                if (ignoredExpanded) {
                    val newRow = buildIgnoredRow(ignoredItem)
                    existingIgnoredCard.addView(newRow, 1.coerceAtMost(existingIgnoredCard.childCount))
                    // 超过 50 条时移掉最老一行，保持与 listIgnored(50) 一致
                    while (existingIgnoredCard.childCount > 51) {
                        existingIgnoredCard.removeViewAt(existingIgnoredCard.childCount - 1)
                    }
                }
            } else if (container != null && currentTab == 0) {
                val section = buildIgnoredSection(newIgnored)
                ignoredCardView = section as? ViewGroup
                container.addView(section)
            }

            if (removedAbove > 0) {
                scrollView?.scrollTo(0, (scroll - removedAbove).coerceAtLeast(0))
            }
            CaptureNotifier.refreshAllAsync(self)
            toast("已跳过，可在待记列表底部恢复")
        } catch (t: Throwable) {
            if (t is CancellationException) return@launch
            toast("操作失败：${t.message ?: t.javaClass.simpleName}")
        } finally {
            statusUpdateInFlightIds.remove(item.id)
        }
    }
}

internal fun PendingListActivity.openQuickRecord(item: PaymentCapture) {
    val self = this
    val effectiveBook = resolveCaptureBook(item)
    val (prefillType, prefillSubType) = CaptureTypeRules.normalizeType(item.billType, item.subType)
        ?: (LocalBillType.TYPE_EXPENSE to LocalBillType.SUBTYPE_NORMAL)
    val prefill = JSONObject().apply {
        put("type", prefillType)
        put("subType", prefillSubType)
        put("amount", (item.amountCents ?: 0L) / 100.0)
        put("currency", item.currency)
        (item.assetName ?: item.paymentMethodRaw)?.let { put("asset_name", it) }
        item.toAssetName?.let { put("to_asset_name", it) }
        item.categoryName?.let { put("category_name", it) }
        put("time", prefillTimeFormat.format(Date(item.paidAt)))
        put("remarks", item.note?.takeIf { it.isNotBlank() }.orEmpty())
        put("book_name", effectiveBook)
        put("exclude_from_stats", item.excludeFromStats)
        val feeCents = com.taostudio.tapaccounting.capture.parse.AutoAccountingRuleEngine.extractFeeCents(item)
        if (feeCents > 0L) {
            put("fee", feeCents / 100.0)
        }
        if (item.subType == LocalBillType.SUBTYPE_REFUND || item.needsRefundLink) {
            put("refund_mode", true)
        }
        item.refundSourceBillId?.takeIf { it > 0L }?.let {
            put("refund_source_bill_id", it)
            put("relatedBillId", it)
        }
    }
    val requestId = UUID.randomUUID().toString()
    scope.launch {
        withContext(Dispatchers.IO) {
            CaptureApp.from(self).repository.updateDraft(
                context = self,
                id = item.id,
                note = item.note,
                assetName = item.assetName,
                categoryName = item.categoryName,
            )
        }
        val accepted = bridge.openQuickRecord(prefill, item.id, requestId)
        if (accepted) {
            toast("已打开记账悬浮窗")
        } else {
            toast("暂时无法打开记账面板，请检查悬浮窗权限")
        }
    }
}

