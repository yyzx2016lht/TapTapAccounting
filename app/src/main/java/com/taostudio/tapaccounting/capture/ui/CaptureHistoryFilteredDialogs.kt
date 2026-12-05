package com.taostudio.tapaccounting.capture.ui

import android.app.Dialog
import android.graphics.Typeface
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.taostudio.tapaccounting.R
import com.taostudio.tapaccounting.capture.CaptureApp
import com.taostudio.tapaccounting.capture.data.CaptureEvent
import com.taostudio.tapaccounting.capture.data.FilteredCaptureRecord
import com.taostudio.tapaccounting.capture.data.FilteredCaptureStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private const val PASTE_SOURCE_SMS = 0
private const val PASTE_SOURCE_NOTICE = 1
private const val PASTE_SOURCE_WECHAT = 2
private const val PASTE_SOURCE_ALIPAY = 3
private const val FILTERED_DAY_MILLIS = 24L * 60L * 60L * 1000L
private const val MAX_FILTERED_RAW_CHARS = 6000

internal fun CaptureHistoryActivity.renderFilteredTabContent() {
    val ctx = this
    val records = filteredRecordsSnapshot
    val allowlist = allowlistSnapshot

    val banner = CaptureUi.card(
        activity = ctx,
        paddingH = 13,
        paddingV = 11,
        radiusDp = 14,
        fillColor = CaptureUi.bgSurface(ctx),
        strokeColor = CaptureUi.border(ctx),
    ).apply {
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = dpPx(10) }
    }
    banner.addView(TextView(ctx).apply {
        text = "保留最近 100 条被筛掉的报文，可点开一键 AI 写规则或加入放行白名单"
        textSize = 11.5f
        setTextColor(CaptureUi.textSecondary(ctx))
        setLineSpacing(0f, 1.25f)
    })

    val bannerActions = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(0, dpPx(8), 0, 0)
    }
    val allowlistLabel = if (allowlist.isNotEmpty()) "白名单管理 (${allowlist.size})" else "白名单管理"
    bannerActions.addView(
        CaptureUi.chip(
            activity = ctx,
            text = allowlistLabel,
            textColor = CaptureUi.brand(ctx),
            bgColor = CaptureUi.brandSoft(ctx),
            strokeColor = CaptureUi.brandBorder(ctx),
        ) { showAllowlistManagerDialog() }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = dpPx(8) }
        },
    )
    if (records.isNotEmpty()) {
        bannerActions.addView(
            CaptureUi.chip(
                activity = ctx,
                text = "清空",
                textColor = CaptureUi.danger(ctx),
                bgColor = CaptureUi.dangerSoft(ctx),
                strokeColor = CaptureUi.dangerBorder(ctx),
            ) {
                CaptureUi.showConfirmDialog(
                    activity = ctx,
                    title = "清空已筛除报文",
                    message = "确定清空当前暂存的 ${records.size} 条已筛除报文？不会影响放行白名单与已入库历史。",
                    positiveText = "清空",
                    positiveDanger = true,
                    negativeText = "取消",
                ) {
                    uiScope.launch {
                        withContext(Dispatchers.IO) { FilteredCaptureStore.clear(ctx) }
                        Toast.makeText(ctx, "已清空已筛除列表", Toast.LENGTH_SHORT).show()
                        reloadHistory()
                    }
                }
            },
        )
    }
    banner.addView(bannerActions)
    listContainer.addView(banner)

    if (records.isEmpty()) {
        listContainer.addView(
            buildEmptyStateCard(
                title = "暂无已筛除的报文",
                desc = "未命中规则且未识别到金额的短信/通知会暂存到这里（最多保留最近 100 条）。\n也可以直接点击「粘贴样本」让 AI 生成规则。",
                actionText = "粘贴样本",
                action = { showPasteSampleDialog() },
            ),
        )
        return
    }

    val todayKey = dayKey(System.currentTimeMillis())
    val yesterdayKey = dayKey(System.currentTimeMillis() - FILTERED_DAY_MILLIS)
    records.groupBy { dayKey(it.receivedAt) }
        .forEach { (key, dayRecords) ->
            val label = when (key) {
                todayKey -> "今天 · ${key.substring(5)}"
                yesterdayKey -> "昨天 · ${key.substring(5)}"
                else -> dayLabel(dayRecords.first().receivedAt)
            }
            listContainer.addView(addDayHeader(label, dayRecords.size))
            dayRecords.forEach { record ->
                listContainer.addView(renderFilteredRecordCard(record))
            }
        }
}

private fun CaptureHistoryActivity.renderFilteredRecordCard(record: FilteredCaptureRecord): View {
    val ctx = this
    val card = CaptureUi.card(
        activity = ctx,
        paddingH = 13,
        paddingV = 11,
        radiusDp = 14,
    ).apply {
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = dpPx(8) }
        background = CaptureUi.rippleBg(
            fillColor = CaptureUi.bgSurface(ctx),
            radiusPx = dpPx(14),
            strokeWidthPx = dpPx(1),
            strokeColor = CaptureUi.border(ctx),
        )
        setOnClickListener { showFilteredDetailDialog(record) }
    }

    val topRow = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    topRow.addView(TextView(ctx).apply {
        textSize = 10.5f
        setTypeface(typeface, Typeface.BOLD)
        setPadding(dpPx(7), dpPx(2), dpPx(7), dpPx(2))
        CaptureUi.styleSourceBadge(this, ctx, record.source)
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { marginEnd = dpPx(8) }
    })

    val headerLabel = CaptureDisplayFormatter.extractEventTitle(record.source, record.merchant, record.rawJson)
    topRow.addView(TextView(ctx).apply {
        text = headerLabel
        textSize = 14f
        setTypeface(typeface, Typeface.BOLD)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        setTextColor(CaptureUi.textPrimary(ctx))
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
    })
    card.addView(topRow)

    val summaryText = CaptureDisplayFormatter.extractEventSnippet(record.rawJson)
    if (summaryText.isNotBlank()) {
        card.addView(TextView(ctx).apply {
            text = summaryText
            textSize = 12f
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(CaptureUi.textSecondary(ctx))
            setLineSpacing(0f, 1.25f)
            setPadding(0, dpPx(6), 0, 0)
        })
    }

    val metaRow = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(0, dpPx(7), 0, 0)
    }
    metaRow.addView(TextView(ctx).apply {
        text = "${formatTime(record.receivedAt)} · ${record.rawType}"
        textSize = 11f
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        setTextColor(CaptureUi.textMuted(ctx))
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = dpPx(6)
        }
    })
    metaRow.addView(TextView(ctx).apply {
        text = record.reason
        textSize = 10.5f
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(CaptureUi.warning(ctx))
        setPadding(dpPx(6), dpPx(2), dpPx(6), dpPx(2))
        background = CaptureUi.roundedBg(
            CaptureUi.warningSoft(ctx),
            dpPx(6),
            dpPx(1),
            CaptureUi.warningBorder(ctx),
        )
    })
    card.addView(metaRow)
    return card
}

internal fun CaptureHistoryActivity.showFilteredDetailDialog(record: FilteredCaptureRecord) {
    val ctx = this
    var dialog: Dialog? = null

    val root = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
    }
    val headerBox = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dpPx(18), dpPx(4), dpPx(18), dpPx(10))
    }
    headerBox.addView(CaptureUi.sheetHandle(ctx))
    headerBox.addView(
        CaptureUi.sheetHeader(
            activity = ctx,
            title = CaptureDisplayFormatter.extractEventTitle(record.source, record.merchant, record.rawJson),
            subtitle = "${CaptureUi.friendlySourceLabel(record.source)} · ${formatTime(record.receivedAt)} · ${record.reason}",
        ) { dialog?.dismiss() },
    )
    root.addView(headerBox)

    val readable = CaptureDisplayFormatter.extractEventSnippet(record.rawJson)
    val raw = record.rawJson
    val shownRaw = if (raw.length <= MAX_FILTERED_RAW_CHARS) {
        raw
    } else {
        raw.take(MAX_FILTERED_RAW_CHARS) + "\n…（已截断，复制会得到完整原文）"
    }
    val scroll = ScrollView(ctx).apply {
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            0,
            1f,
        )
    }
    val scrollInner = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dpPx(18), dpPx(2), dpPx(18), dpPx(12))
    }
    scrollInner.addView(TextView(ctx).apply {
        text = readable.ifBlank { raw.trim() }
        textSize = 13.5f
        setTextColor(CaptureUi.textPrimary(ctx))
        setTextIsSelectable(true)
        setLineSpacing(0f, 1.35f)
        setPadding(dpPx(12), dpPx(11), dpPx(12), dpPx(11))
        background = CaptureUi.roundedBg(CaptureUi.bgSubtle(ctx), dpPx(12), dpPx(1), CaptureUi.border(ctx))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = dpPx(10) }
    })

    var rawExpanded = false
    val rawToggle = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dpPx(12), dpPx(9), dpPx(10), dpPx(9))
        background = CaptureUi.rippleBg(
            CaptureUi.bgSubtle(ctx),
            dpPx(10),
            dpPx(1),
            CaptureUi.border(ctx),
        )
    }
    rawToggle.addView(TextView(ctx).apply {
        text = "查看原始 JSON"
        textSize = 12.5f
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(CaptureUi.textSecondary(ctx))
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
    })
    rawToggle.addView(
        CaptureUi.chip(
            activity = ctx,
            text = "复制",
            textColor = CaptureUi.brand(ctx),
            bgColor = CaptureUi.brandSoft(ctx),
            strokeColor = CaptureUi.brandBorder(ctx),
        ) { copyRawText(raw) }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = dpPx(8) }
        },
    )
    val rawChevron = CaptureUi.icon(
        context = ctx,
        res = R.drawable.ic_chevron_down,
        sizeDp = 16,
        tint = CaptureUi.textSecondary(ctx),
    )
    rawToggle.addView(rawChevron)
    scrollInner.addView(rawToggle)

    val rawView = TextView(ctx).apply {
        text = shownRaw
        textSize = 11f
        typeface = Typeface.MONOSPACE
        setTextColor(CaptureUi.textSecondary(ctx))
        setTextIsSelectable(true)
        setLineSpacing(0f, 1.25f)
        setPadding(dpPx(12), dpPx(10), dpPx(12), dpPx(10))
        background = CaptureUi.roundedBg(CaptureUi.bgSubtle(ctx), dpPx(10), dpPx(1), CaptureUi.border(ctx))
        visibility = View.GONE
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dpPx(8) }
    }
    scrollInner.addView(rawView)
    rawToggle.setOnClickListener {
        rawExpanded = !rawExpanded
        rawView.visibility = if (rawExpanded) View.VISIBLE else View.GONE
        rawChevron.setImageDrawable(
            CaptureUi.tintedDrawable(
                ctx,
                if (rawExpanded) R.drawable.ic_chevron_up else R.drawable.ic_chevron_down,
                CaptureUi.textSecondary(ctx),
            ),
        )
        if (rawExpanded) CaptureUi.animateFadeSlideIn(rawView, durationMs = 150L)
    }

    scroll.addView(scrollInner)
    root.addView(scroll)

    root.addView(View(ctx).apply {
        setBackgroundColor(CaptureUi.divider(ctx))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dpPx(1))
    })
    val actions = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dpPx(18), dpPx(10), dpPx(18), dpPx(14))
    }
    val primaryRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
    primaryRow.addView(
        CaptureUi.button(
            activity = ctx,
            text = "AI 写规则",
            textColor = CaptureUi.onBrand(ctx),
            bgColor = CaptureUi.brand(ctx),
            radiusDp = 11,
            paddingV = 10,
            textSizeSp = 13.5f,
        ) {
            uiScope.launch {
                val saved = promoteFilteredRecord(record)
                dialog?.dismiss()
                reloadHistory()
                generateRuleWithAiForEvent(saved)
            }
        },
        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.2f).apply {
            marginEnd = dpPx(8)
        },
    )
    primaryRow.addView(
        CaptureUi.button(
            activity = ctx,
            text = "手写规则",
            textColor = CaptureUi.textPrimary(ctx),
            bgColor = CaptureUi.bgSubtle(ctx),
            strokeColor = CaptureUi.border(ctx),
            radiusDp = 11,
            paddingV = 10,
            textSizeSp = 13.5f,
        ) {
            uiScope.launch {
                val saved = promoteFilteredRecord(record)
                dialog?.dismiss()
                reloadHistory()
                writeRuleManuallyForEvent(saved)
            }
        },
        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
    )
    actions.addView(primaryRow)

    val secondaryRow = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(0, dpPx(8), 0, 0)
    }
    secondaryRow.addView(
        CaptureUi.button(
            activity = ctx,
            text = "以后放行此类",
            textColor = CaptureUi.brand(ctx),
            bgColor = CaptureUi.brandSoft(ctx),
            strokeColor = CaptureUi.brandBorder(ctx),
            radiusDp = 11,
            paddingV = 9,
            textSizeSp = 12.5f,
        ) {
            showAllowlistAddPickerDialog(
                source = record.source,
                merchant = record.merchant,
                rawJson = record.rawJson,
            ) { keyword ->
                uiScope.launch {
                    val saved = promoteFilteredRecord(record)
                    dialog?.dismiss()
                    reloadHistory()
                    CaptureUi.showConfirmDialog(
                        activity = ctx,
                        title = "已加入放行白名单",
                        message = "已将「$keyword」加入放行白名单，以后同类报文不再筛除；当前报文已转入历史，可直接用它写规则。",
                        positiveText = "知道了",
                        negativeText = null,
                        neutralText = "AI 写规则",
                        onNeutral = { generateRuleWithAiForEvent(saved) },
                    )
                }
            }
        },
        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.4f).apply {
            marginEnd = dpPx(8)
        },
    )
    secondaryRow.addView(
        CaptureUi.button(
            activity = ctx,
            text = "删除",
            textColor = CaptureUi.danger(ctx),
            bgColor = CaptureUi.dangerSoft(ctx),
            strokeColor = CaptureUi.dangerBorder(ctx),
            radiusDp = 11,
            paddingV = 9,
            textSizeSp = 12.5f,
        ) {
            uiScope.launch {
                withContext(Dispatchers.IO) { FilteredCaptureStore.remove(ctx, record.id) }
                dialog?.dismiss()
                Toast.makeText(ctx, "已删除", Toast.LENGTH_SHORT).show()
                reloadHistory()
            }
        },
        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.9f),
    )
    actions.addView(secondaryRow)
    root.addView(actions)

    dialog = CaptureUi.showBottomSheet(ctx, root, cancelable = true)
}

internal fun CaptureHistoryActivity.showPasteSampleDialog() {
    val ctx = this
    var selectedSource = PASTE_SOURCE_SMS

    val container = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dpPx(18), dpPx(10), dpPx(18), dpPx(8))
    }
    container.addView(TextView(ctx).apply {
        text = "粘贴银行短信或通知正文，自动封装为标准样本并写入历史，可直接交给 AI 生成规则。"
        textSize = 12f
        setTextColor(CaptureUi.textSecondary(ctx))
        setLineSpacing(0f, 1.25f)
        setPadding(0, 0, 0, dpPx(8))
    })

    container.addView(styledFieldLabel("消息来源"))
    val sourceChipScroll = HorizontalScrollView(ctx).apply {
        isHorizontalScrollBarEnabled = false
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = dpPx(4) }
    }
    val sourceRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
    sourceChipScroll.addView(sourceRow)
    container.addView(sourceChipScroll)

    val sourceOptions = listOf(
        PASTE_SOURCE_SMS to "短信 (com.android.phone)",
        PASTE_SOURCE_NOTICE to "系统通知",
        PASTE_SOURCE_WECHAT to "微信",
        PASTE_SOURCE_ALIPAY to "支付宝",
    )
    val sourceChips = LinkedHashMap<Int, TextView>()

    val pkgLabel = styledFieldLabel("应用包名（系统通知）")
    val pkgInput = styledEditText("例如 cmb.pb、com.unionpay", singleLine = true)
    val senderLabel = styledFieldLabel("发件人（可选，如 95555）")
    val senderInput = styledEditText("例如 95555", singleLine = true)
    val titleLabel = styledFieldLabel("通知标题（可选）")
    val titleInput = styledEditText("例如 招商银行 / 交易提醒", singleLine = true)

    container.addView(pkgLabel)
    container.addView(pkgInput)
    container.addView(senderLabel)
    container.addView(senderInput)
    container.addView(titleLabel)
    container.addView(titleInput)

    container.addView(styledFieldLabel("粘贴短信 / 通知正文"))
    val bodyInput = styledEditText(
        hint = "例如：【招商银行】您账户4852于11月30日10:16在GOOGLE*CHATGPT预授权冻结USD21.19（人民币141.02）",
        singleLine = false,
        minLines = 4,
        maxLines = 8,
    )
    container.addView(bodyInput)

    fun refreshSourceUi() {
        sourceChips.forEach { (id, chip) ->
            val selected = id == selectedSource
            chip.setTextColor(if (selected) CaptureUi.brand(ctx) else CaptureUi.textSecondary(ctx))
            chip.background = CaptureUi.rippleBg(
                fillColor = if (selected) CaptureUi.brandSoft(ctx) else CaptureUi.bgSubtle(ctx),
                radiusPx = dpPx(8),
                strokeWidthPx = dpPx(1),
                strokeColor = if (selected) CaptureUi.brandBorder(ctx) else CaptureUi.border(ctx),
            )
        }
        val isSms = selectedSource == PASTE_SOURCE_SMS
        val isNotice = selectedSource == PASTE_SOURCE_NOTICE
        pkgLabel.visibility = if (isNotice) View.VISIBLE else View.GONE
        pkgInput.visibility = if (isNotice) View.VISIBLE else View.GONE
        senderLabel.visibility = if (isSms) View.VISIBLE else View.GONE
        senderInput.visibility = if (isSms) View.VISIBLE else View.GONE
        titleLabel.visibility = if (isSms) View.GONE else View.VISIBLE
        titleInput.visibility = if (isSms) View.GONE else View.VISIBLE
    }

    sourceOptions.forEach { (id, label) ->
        val chip = CaptureUi.chip(
            activity = ctx,
            text = label,
            textColor = CaptureUi.textSecondary(ctx),
            bgColor = CaptureUi.bgSubtle(ctx),
            strokeColor = CaptureUi.border(ctx),
        ) {
            selectedSource = id
            refreshSourceUi()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = dpPx(6) }
        }
        sourceChips[id] = chip
        sourceRow.addView(chip)
    }
    refreshSourceUi()

    var pasteDialog: Dialog? = null

    fun buildSampleAndSave(onSaved: (CaptureEvent) -> Unit) {
        val body = bodyInput.text?.toString()?.trim().orEmpty()
        if (body.isBlank()) {
            Toast.makeText(ctx, "请粘贴短信或通知正文", Toast.LENGTH_SHORT).show()
            return
        }
        val source: String
        val rawType: String
        val sender = senderInput.text?.toString()?.trim().orEmpty()
        val title = titleInput.text?.toString()?.trim().orEmpty()
        when (selectedSource) {
            PASTE_SOURCE_SMS -> {
                source = "com.android.phone"
                rawType = "DATA"
            }
            PASTE_SOURCE_NOTICE -> {
                val pkg = pkgInput.text?.toString()?.trim()?.lowercase(Locale.US).orEmpty()
                if (pkg.isBlank() || !pkg.contains('.')) {
                    Toast.makeText(ctx, "请输入通知应用包名（如 cmb.pb）", Toast.LENGTH_SHORT).show()
                    return
                }
                source = pkg
                rawType = "NOTICE"
            }
            PASTE_SOURCE_WECHAT -> {
                source = com.taostudio.tapaccounting.capture.contract.CaptureSource.WECHAT
                rawType = "DATA"
            }
            else -> {
                source = com.taostudio.tapaccounting.capture.contract.CaptureSource.ALIPAY
                rawType = "DATA"
            }
        }
        val now = System.currentTimeMillis()
        val rawJson = if (body.startsWith("{") && runCatching { JSONObject(body) }.isSuccess) {
            body
        } else if (selectedSource == PASTE_SOURCE_SMS) {
            JSONObject()
                .put("sender", sender)
                .put("body", body)
                .put("t", now)
                .toString()
        } else {
            JSONObject()
                .put("title", title)
                .put("text", body)
                .put("t", now)
                .toString()
        }
        val merchant = when {
            selectedSource == PASTE_SOURCE_SMS && sender.isNotBlank() -> sender
            selectedSource != PASTE_SOURCE_SMS && title.isNotBlank() -> title
            else -> FilteredCaptureStore.extractHeaderLabel(source, null, rawJson)
        }

        uiScope.launch {
            val saved = withContext(Dispatchers.IO) {
                CaptureApp.from(ctx).eventRepository.insertAndGet(
                    source = source,
                    rawType = rawType,
                    rawJson = rawJson,
                    receivedAt = now,
                    matched = false,
                    merchant = merchant,
                )
            }
            pasteDialog?.dismiss()
            reloadHistory()
            onSaved(saved)
        }
    }

    val root = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
    }
    val headerBox = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dpPx(18), dpPx(4), dpPx(18), dpPx(10))
    }
    headerBox.addView(CaptureUi.sheetHandle(ctx))
    headerBox.addView(
        CaptureUi.sheetHeader(
            activity = ctx,
            title = "粘贴样本",
            subtitle = "自动封装为标准报文并写入历史，直接交给 AI 写规则",
        ) { pasteDialog?.dismiss() },
    )
    root.addView(headerBox)

    val scroll = ScrollView(ctx).apply {
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            0,
            1f,
        )
        addView(container)
    }
    root.addView(scroll)

    root.addView(View(ctx).apply {
        setBackgroundColor(CaptureUi.divider(ctx))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dpPx(1))
    })
    val footer = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(dpPx(18), dpPx(10), dpPx(18), dpPx(14))
    }
    footer.addView(
        CaptureUi.button(
            activity = ctx,
            text = "仅入库并放行",
            textColor = CaptureUi.brand(ctx),
            bgColor = CaptureUi.brandSoft(ctx),
            strokeColor = CaptureUi.brandBorder(ctx),
            radiusDp = 11,
            paddingV = 10,
            textSizeSp = 13f,
        ) {
            buildSampleAndSave { saved ->
                Toast.makeText(ctx, "样本已存入历史记录", Toast.LENGTH_SHORT).show()
                showAllowlistAddPickerDialog(
                    source = saved.source,
                    merchant = saved.merchant,
                    rawJson = saved.rawJson,
                ) { keyword ->
                    reloadHistory()
                    Toast.makeText(ctx, "已加入放行白名单：$keyword", Toast.LENGTH_SHORT).show()
                }
            }
        },
        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = dpPx(8)
        },
    )
    footer.addView(
        CaptureUi.button(
            activity = ctx,
            text = "AI 写规则",
            textColor = CaptureUi.onBrand(ctx),
            bgColor = CaptureUi.brand(ctx),
            radiusDp = 11,
            paddingV = 10,
            textSizeSp = 13.5f,
        ) {
            buildSampleAndSave { saved ->
                generateRuleWithAiForEvent(saved)
            }
        },
        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.25f),
    )
    root.addView(footer)

    pasteDialog = CaptureUi.showBottomSheet(ctx, root, cancelable = true)
}

internal fun CaptureHistoryActivity.showAllowlistAddPickerDialog(
    source: String,
    merchant: String?,
    rawJson: String,
    onAdded: (String) -> Unit,
) {
    val ctx = this
    var sheetDialog: Dialog? = null
    val candidates = FilteredCaptureStore.extractSuggestedKeywords(source, merchant, rawJson)
    val layout = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dpPx(18), dpPx(4), dpPx(18), dpPx(12))
    }
    layout.addView(TextView(ctx).apply {
        text = "命中任一放行词（匹配来源、商户或原文，忽略大小写）的报文将直接进入历史记录，不再被筛除。"
        textSize = 12f
        setTextColor(CaptureUi.textSecondary(ctx))
        setLineSpacing(0f, 1.25f)
    })

    val input = styledEditText("输入放行关键词（如 95555、【招商银行】）", singleLine = true).apply {
        setText(candidates.firstOrNull().orEmpty())
        setSelection(text?.length ?: 0)
    }

    if (candidates.isNotEmpty()) {
        layout.addView(styledFieldLabel("从当前报文提取的候选放行词"))
        val chipScroll = HorizontalScrollView(ctx).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dpPx(4) }
        }
        val chipRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        val chipMap = LinkedHashMap<String, TextView>()
        fun highlightSelected(selected: String) {
            chipMap.forEach { (kw, tv) ->
                val active = kw.equals(selected, ignoreCase = true)
                tv.setTextColor(if (active) CaptureUi.brand(ctx) else CaptureUi.textSecondary(ctx))
                tv.background = CaptureUi.rippleBg(
                    fillColor = if (active) CaptureUi.brandSoft(ctx) else CaptureUi.bgSubtle(ctx),
                    radiusPx = dpPx(8),
                    strokeWidthPx = dpPx(1),
                    strokeColor = if (active) CaptureUi.brandBorder(ctx) else CaptureUi.border(ctx),
                )
            }
        }
        candidates.forEach { kw ->
            val chip = CaptureUi.chip(
                activity = ctx,
                text = kw,
                textColor = CaptureUi.textSecondary(ctx),
                bgColor = CaptureUi.bgSubtle(ctx),
                strokeColor = CaptureUi.border(ctx),
            ) {
                input.setText(kw)
                input.setSelection(kw.length)
                highlightSelected(kw)
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { marginEnd = dpPx(6) }
            }
            chipMap[kw] = chip
            chipRow.addView(chip)
        }
        highlightSelected(candidates.first())
        chipScroll.addView(chipRow)
        layout.addView(chipScroll)
    }

    layout.addView(styledFieldLabel("放行关键词（可手动修改）"))
    layout.addView(input)

    val root = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
    val headerBox = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dpPx(18), dpPx(4), dpPx(18), dpPx(10))
    }
    headerBox.addView(CaptureUi.sheetHandle(ctx))
    headerBox.addView(
        CaptureUi.sheetHeader(
            activity = ctx,
            title = "添加放行白名单",
            subtitle = "匹配后跳过金额筛除，保留样本用于写规则",
        ) { sheetDialog?.dismiss() },
    )
    root.addView(headerBox)
    root.addView(
        ScrollView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            addView(layout)
        },
    )
    root.addView(View(ctx).apply {
        setBackgroundColor(CaptureUi.divider(ctx))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dpPx(1))
    })
    val footer = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(dpPx(18), dpPx(10), dpPx(18), dpPx(14))
    }
    footer.addView(
        CaptureUi.button(
            activity = ctx,
            text = "取消",
            textColor = CaptureUi.textSecondary(ctx),
            bgColor = CaptureUi.bgSubtle(ctx),
            strokeColor = CaptureUi.border(ctx),
            radiusDp = 11,
            paddingV = 10,
            textSizeSp = 13f,
            bold = false,
        ) { sheetDialog?.dismiss() },
        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dpPx(8) },
    )
    footer.addView(
        CaptureUi.button(
            activity = ctx,
            text = "加入白名单",
            textColor = CaptureUi.onBrand(ctx),
            bgColor = CaptureUi.brand(ctx),
            radiusDp = 11,
            paddingV = 10,
            textSizeSp = 13.5f,
        ) {
            val kw = input.text?.toString()?.trim().orEmpty()
            if (kw.isBlank()) {
                Toast.makeText(ctx, "请输入放行关键词", Toast.LENGTH_SHORT).show()
                return@button
            }
            uiScope.launch {
                withContext(Dispatchers.IO) {
                    FilteredCaptureStore.addAllowlistKeyword(ctx, kw)
                }
                sheetDialog?.dismiss()
                onAdded(kw)
            }
        },
        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.4f),
    )
    root.addView(footer)

    sheetDialog = CaptureUi.showBottomSheet(ctx, root, cancelable = true)
}

internal fun CaptureHistoryActivity.showAllowlistManagerDialog() {
    val ctx = this
    var sheetDialog: Dialog? = null
    val dateFormat = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
    val layout = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dpPx(18), dpPx(4), dpPx(18), dpPx(12))
    }
    layout.addView(TextView(ctx).apply {
        text = "命中以下任意关键词的报文（匹配来源包名、商户或原文，忽略大小写）会跳过金额筛除，直接进入历史记录。"
        textSize = 12f
        setTextColor(CaptureUi.textSecondary(ctx))
        setLineSpacing(0f, 1.25f)
        setPadding(0, 0, 0, dpPx(10))
    })

    val addRow = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = dpPx(10) }
    }
    val addInput = styledEditText("输入关键词，如 95555、【招商银行】、cmb.pb", singleLine = true).apply {
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = dpPx(8)
        }
    }
    addRow.addView(addInput)

    val listHost = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }

    fun refreshRules() {
        uiScope.launch {
            val rules = withContext(Dispatchers.IO) { FilteredCaptureStore.listAllowlist(ctx) }
            listHost.removeAllViews()
            if (rules.isEmpty()) {
                listHost.addView(TextView(ctx).apply {
                    text = "暂无放行关键词。添加后，同类无「元」/预授权/冷门报文不会再被筛除。"
                    textSize = 12.5f
                    setTextColor(CaptureUi.textMuted(ctx))
                    setPadding(dpPx(4), dpPx(12), dpPx(4), dpPx(12))
                })
                return@launch
            }
            rules.forEach { rule ->
                val row = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dpPx(12), dpPx(9), dpPx(10), dpPx(9))
                    background = CaptureUi.roundedBg(
                        CaptureUi.bgSubtle(ctx),
                        dpPx(10),
                        dpPx(1),
                        CaptureUi.border(ctx),
                    )
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { bottomMargin = dpPx(6) }
                }
                val textCol = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = dpPx(8)
                    }
                }
                textCol.addView(TextView(ctx).apply {
                    text = rule.keyword
                    textSize = 13.5f
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(CaptureUi.textPrimary(ctx))
                })
                if (rule.createdAt > 0L) {
                    textCol.addView(TextView(ctx).apply {
                        text = "添加于 ${dateFormat.format(Date(rule.createdAt))}"
                        textSize = 11f
                        setTextColor(CaptureUi.textMuted(ctx))
                    })
                }
                row.addView(textCol)
                row.addView(
                    CaptureUi.chip(
                        activity = ctx,
                        text = "删除",
                        textColor = CaptureUi.danger(ctx),
                        bgColor = CaptureUi.dangerSoft(ctx),
                        strokeColor = CaptureUi.dangerBorder(ctx),
                    ) {
                        uiScope.launch {
                            withContext(Dispatchers.IO) {
                                FilteredCaptureStore.removeAllowlistKeyword(ctx, rule.keyword)
                            }
                            Toast.makeText(ctx, "已移除「${rule.keyword}」", Toast.LENGTH_SHORT).show()
                            refreshRules()
                            reloadHistory()
                        }
                    },
                )
                listHost.addView(row)
            }
        }
    }

    addRow.addView(
        CaptureUi.button(
            activity = ctx,
            text = "添加",
            textColor = CaptureUi.onBrand(ctx),
            bgColor = CaptureUi.brand(ctx),
            radiusDp = 10,
            paddingH = 14,
            paddingV = 9,
            textSizeSp = 12.5f,
        ) {
            val kw = addInput.text?.toString()?.trim().orEmpty()
            if (kw.isBlank()) {
                Toast.makeText(ctx, "请输入放行关键词", Toast.LENGTH_SHORT).show()
                return@button
            }
            uiScope.launch {
                val added = withContext(Dispatchers.IO) {
                    FilteredCaptureStore.addAllowlistKeyword(ctx, kw)
                }
                if (added) {
                    addInput.setText("")
                    Toast.makeText(ctx, "已添加放行词「$kw」", Toast.LENGTH_SHORT).show()
                    refreshRules()
                    reloadHistory()
                } else {
                    Toast.makeText(ctx, "该关键词已存在", Toast.LENGTH_SHORT).show()
                }
            }
        },
    )
    layout.addView(addRow)
    layout.addView(listHost)
    refreshRules()

    val root = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
    val headerBox = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dpPx(18), dpPx(4), dpPx(18), dpPx(10))
    }
    headerBox.addView(CaptureUi.sheetHandle(ctx))
    headerBox.addView(
        CaptureUi.sheetHeader(
            activity = ctx,
            title = "放行白名单管理",
            subtitle = "保护预授权、外币或冷门通知不被筛除",
        ) { sheetDialog?.dismiss() },
    )
    root.addView(headerBox)
    root.addView(
        ScrollView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            addView(layout)
        },
    )
    root.addView(View(ctx).apply {
        setBackgroundColor(CaptureUi.divider(ctx))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dpPx(1))
    })
    val footer = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(dpPx(18), dpPx(10), dpPx(18), dpPx(14))
    }
    footer.addView(
        CaptureUi.button(
            activity = ctx,
            text = "完成",
            textColor = CaptureUi.onBrand(ctx),
            bgColor = CaptureUi.brand(ctx),
            radiusDp = 11,
            paddingV = 10,
            textSizeSp = 13.5f,
        ) { sheetDialog?.dismiss() },
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
    )
    root.addView(footer)

    sheetDialog = CaptureUi.showBottomSheet(ctx, root, cancelable = true)
}

private suspend fun CaptureHistoryActivity.promoteFilteredRecord(
    record: FilteredCaptureRecord,
): CaptureEvent = withContext(Dispatchers.IO) {
    val saved = CaptureApp.from(this@promoteFilteredRecord).eventRepository.insertAndGet(
        source = record.source,
        rawType = record.rawType,
        rawJson = record.rawJson,
        receivedAt = record.receivedAt,
        matched = false,
        merchant = record.merchant ?: FilteredCaptureStore.extractHeaderLabel(
            record.source,
            record.merchant,
            record.rawJson,
        ),
    )
    FilteredCaptureStore.remove(this@promoteFilteredRecord, record.id)
    saved
}

private fun CaptureHistoryActivity.styledFieldLabel(text: String): TextView = TextView(this).apply {
    this.text = text
    textSize = 11.5f
    setTextColor(CaptureUi.textSecondary(this@styledFieldLabel))
    setPadding(0, dpPx(8), 0, dpPx(4))
}

private fun CaptureHistoryActivity.styledEditText(
    hint: String,
    singleLine: Boolean,
    minLines: Int = 1,
    maxLines: Int = 1,
): EditText = EditText(this).apply {
    this.hint = hint
    textSize = 13f
    isSingleLine = singleLine
    if (singleLine) {
        inputType = InputType.TYPE_CLASS_TEXT
    } else {
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        this.minLines = minLines
        this.maxLines = maxLines
        gravity = Gravity.TOP
    }
    setTextColor(CaptureUi.textPrimary(this@styledEditText))
    setHintTextColor(CaptureUi.textMuted(this@styledEditText))
    setPadding(dpPx(12), dpPx(9), dpPx(12), dpPx(9))
    background = CaptureUi.roundedBg(
        CaptureUi.bgSubtle(this@styledEditText),
        dpPx(9),
        dpPx(1),
        CaptureUi.border(this@styledEditText),
    )
    layoutParams = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT,
    )
}
