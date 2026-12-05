package com.taostudio.tapaccounting.capture.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.taostudio.tapaccounting.Prefs
import com.taostudio.tapaccounting.R
import com.taostudio.tapaccounting.capture.CaptureApp
import com.taostudio.tapaccounting.capture.contract.LocalBillType
import com.taostudio.tapaccounting.capture.data.CapturePrefs
import com.taostudio.tapaccounting.capture.history.AutoAccountingRuleImporter
import com.taostudio.tapaccounting.capture.notify.CaptureBubbleManager
import com.taostudio.tapaccounting.capture.notify.CaptureNotifier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// ════════════════════════════════════════════════════════
//  Tab 3: 设置与调试页
// ════════════════════════════════════════════════════════

internal data class ModeChoice(
    val key: String,
    val row: LinearLayout,
    val title: TextView,
    val desc: TextView,
)

internal fun RuleMappingViews.buildRuleModeCard(): View {
    val card = CaptureUi.card(activity).apply {
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = dp(12) }
        addView(TextView(activity).apply {
            text = "分类与规则"
            textSize = 16f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(CaptureUi.textPrimary(activity))
        })
        addView(TextView(activity).apply {
            text = "分别控制入账前的分类确认与规则自动学习"
            textSize = 12.5f
            setTextColor(CaptureUi.textSecondary(activity))
            setLineSpacing(0f, 1.2f)
            setPadding(0, dp(4), 0, dp(10))
        })
    }

    fun paint(choices: List<ModeChoice>, selectedKey: String) {
        choices.forEach { choice ->
            val selected = choice.key == selectedKey
            choice.row.background = CaptureUi.rippleBg(
                fillColor = if (selected) CaptureUi.brandSoft(activity) else CaptureUi.bgSubtle(activity),
                radiusPx = dp(12),
                strokeWidthPx = dp(1),
                strokeColor = if (selected) CaptureUi.brand(activity) else CaptureUi.border(activity),
            )
            choice.title.setTextColor(if (selected) CaptureUi.brand(activity) else CaptureUi.textPrimary(activity))
        }
    }

    fun makeChoice(
        key: String,
        title: String,
        desc: String,
        onClick: () -> Unit,
    ): ModeChoice {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(13), dp(10), dp(13), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(8) }
            isClickable = true
            setOnClickListener { onClick() }
        }
        val titleView = TextView(activity).apply {
            text = title
            textSize = 13.5f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(CaptureUi.textPrimary(activity))
        }
        val descView = TextView(activity).apply {
            text = desc
            textSize = 11.5f
            setTextColor(CaptureUi.textSecondary(activity))
            setPadding(0, dp(2), 0, 0)
        }
        row.addView(titleView)
        row.addView(descView)
        return ModeChoice(key, row, titleView, descView)
    }

    fun sectionLabel(text: String): TextView = TextView(activity).apply {
        this.text = text
        textSize = 12.5f
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(CaptureUi.textMuted(activity))
        setPadding(0, dp(6), 0, dp(6))
    }

    var aiMode = CapturePrefs.getAiCategoryMode(activity)
    val aiSection = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    aiSection.addView(sectionLabel("AI 分类后"))
    val aiChoices = mutableListOf<ModeChoice>()
    fun addAi(key: String, title: String, desc: String) {
        val choice = makeChoice(key, title, desc) {
            aiMode = key
            CapturePrefs.setAiCategoryMode(activity, key)
            paint(aiChoices, aiMode)
        }
        aiChoices += choice
        aiSection.addView(choice.row)
    }
    addAi(CapturePrefs.AI_CATEGORY_CONFIRM, "先确认", "只控制分类：AI 分类后先显示建议，点确认才入账")
    addAi(CapturePrefs.AI_CATEGORY_DIRECT, "直接入账再提示", "只控制分类：AI 分类后直接记账，结果卡可改")
    card.addView(aiSection)
    paint(aiChoices, aiMode)

    var learnMode = CapturePrefs.getRuleLearnMode(activity)
    val learnSection = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    learnSection.addView(sectionLabel("规则学习方式"))
    val learnChoices = mutableListOf<ModeChoice>()
    fun addLearn(key: String, title: String, desc: String) {
        val choice = makeChoice(key, title, desc) {
            learnMode = key
            CapturePrefs.setRuleLearnMode(activity, key)
            paint(learnChoices, learnMode)
        }
        learnChoices += choice
        learnSection.addView(choice.row)
    }
    addLearn(CapturePrefs.RULE_LEARN_AUTO, "直接学", "保存成功后静默写入规则，并提示已记住（受上面“先确认”影响：确认分类后仍会直接学）")
    addLearn(CapturePrefs.RULE_LEARN_ASK, "问一次", "入账后出结果卡问一次，同意才学习；和上面的分类确认独立")
    addLearn(CapturePrefs.RULE_LEARN_OFF, "不学", "不自动新建规则；已有规则修正提示仍然保留")
    card.addView(learnSection)
    paint(learnChoices, learnMode)

    return card
}

internal fun RuleMappingViews.renderSettingsTab(
    onSimulateExpense: () -> Unit,
    onSimulateWcdb: () -> Unit,
    onTestRuleSamples: (() -> Unit)? = null,
    onCustomSimulateExpense: ((billType: Int) -> Unit)? = null,
): View {
    val scroll = ScrollView(activity).apply {
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        )
    }
    val container = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        // 底部留足系统导航栏/手势条的呼吸位，避免最后一张卡被裁切。
        setPadding(dp(14), dp(14), dp(14), dp(52))
    }
    scroll.addView(container)

    val hasOverlayPerm = CaptureBubbleManager.canDrawOverlays(activity)
    var bubbleEnabled = CapturePrefs.isBubbleEnabled(activity)
    var notifEnabled = CapturePrefs.isNotificationEnabled(activity)

    val promptCard = CaptureUi.card(activity).apply {
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = dp(12) }

        addView(TextView(activity).apply {
            text = "提醒方式"
            textSize = 16f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(CaptureUi.textPrimary(activity))
        })
        addView(TextView(activity).apply {
            text = "捕获到新账单后的提醒形式，可多选"
            textSize = 12.5f
            setTextColor(CaptureUi.textSecondary(activity))
            setLineSpacing(0f, 1.2f)
            setPadding(0, dp(4), 0, dp(12))
        })

        data class OptionItem(
            val key: String,
            val title: String,
            val desc: String,
        )
        val optionItems = listOf(
            OptionItem(
                "BUBBLE",
                "底部小气泡",
                "付款后在屏幕下方浮出，点开可补备注",
            ),
            OptionItem(
                "NOTIFICATION",
                "下拉通知栏待记",
                "通知栏展示分组待记卡片，支持每笔快捷补备注与跳过",
            ),
            OptionItem(
                "SILENT",
                "完全静默",
                "付款时不打扰，攒到待记里统一处理",
            ),
        )

        class OptionViewHolder(
            val card: LinearLayout,
            val iconView: ImageView,
            val titleView: TextView,
            val descView: TextView,
        )

        val viewHolders = mutableMapOf<String, OptionViewHolder>()

        fun updateViewsState() {
            val silent = !bubbleEnabled && !notifEnabled
            optionItems.forEach { item ->
                val isChecked = when (item.key) {
                    "BUBBLE" -> bubbleEnabled
                    "NOTIFICATION" -> notifEnabled
                    "SILENT" -> silent
                    else -> false
                }
                val holder = viewHolders[item.key] ?: return@forEach
                holder.card.background = CaptureUi.rippleBg(
                    fillColor = if (isChecked) CaptureUi.brandSoft(activity) else CaptureUi.bgSubtle(activity),
                    radiusPx = dp(12),
                    strokeWidthPx = dp(1),
                    strokeColor = if (isChecked) CaptureUi.brand(activity) else CaptureUi.border(activity),
                )
                holder.iconView.setImageDrawable(
                    CaptureUi.tintedDrawable(
                        activity,
                        if (isChecked) R.drawable.ic_book_selected_check else R.drawable.ic_book_unselected_box,
                        if (isChecked) CaptureUi.brand(activity) else CaptureUi.textMuted(activity),
                    )
                )
                holder.titleView.setTextColor(if (isChecked) CaptureUi.brand(activity) else CaptureUi.textPrimary(activity))
            }
        }

        optionItems.forEach { item ->
            val optionCard = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(13), dp(11), dp(13), dp(11))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(8) }
            }
            val checkIcon = ImageView(activity).apply {
                layoutParams = LinearLayout.LayoutParams(dp(18), dp(18)).apply {
                    marginEnd = dp(10)
                }
            }
            optionCard.addView(checkIcon)

            val textCol = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val titleTv = TextView(activity).apply {
                text = item.title
                textSize = 14f
                setTypeface(typeface, Typeface.BOLD)
            }
            val descTv = TextView(activity).apply {
                text = item.desc
                textSize = 11.5f
                setTextColor(CaptureUi.textSecondary(activity))
                setPadding(0, dp(2), 0, 0)
            }
            textCol.addView(titleTv)
            textCol.addView(descTv)
            optionCard.addView(textCol)

            viewHolders[item.key] = OptionViewHolder(optionCard, checkIcon, titleTv, descTv)

            optionCard.setOnClickListener {
                when (item.key) {
                    "BUBBLE" -> {
                        val newBubble = !bubbleEnabled
                        bubbleEnabled = newBubble
                        CapturePrefs.setBubbleEnabled(activity, newBubble)
                    }
                    "NOTIFICATION" -> {
                        val newNotif = !notifEnabled
                        notifEnabled = newNotif
                        CapturePrefs.setNotificationEnabled(activity, newNotif)
                    }
                    "SILENT" -> {
                        bubbleEnabled = false
                        notifEnabled = false
                        CapturePrefs.setSilent(activity)
                    }
                }
                updateViewsState()
                scope.launch { CaptureNotifier.refreshAll(activity) }
            }

            addView(optionCard)
        }

        updateViewsState()

        if (!hasOverlayPerm) {
            addView(
                CaptureUi.button(
                    activity = activity,
                    text = "授权悬浮窗权限（用于底部轻气泡）",
                    textColor = CaptureUi.warning(activity),
                    bgColor = CaptureUi.warningSoft(activity),
                    strokeColor = CaptureUi.warningBorder(activity),
                ) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        val intent = Intent(
                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:${activity.packageName}"),
                        )
                        runCatching { activity.startActivity(intent) }
                    }
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { topMargin = dp(4) }
                }
            )
        }
    }
    container.addView(promptCard)

    fun buildFeedbackRow(
        title: String,
        desc: String,
        checked: Boolean,
        onChecked: (Boolean) -> Unit,
    ): View {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            background = CaptureUi.rippleBg(activity, CaptureUi.bgSurface(activity))
            setPadding(0, dp(10), 0, dp(10))
        }
        val textCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        textCol.addView(TextView(activity).apply {
            text = title
            textSize = 14f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(CaptureUi.textPrimary(activity))
        })
        textCol.addView(TextView(activity).apply {
            text = desc
            textSize = 11.5f
            setTextColor(CaptureUi.textSecondary(activity))
            setLineSpacing(0f, 1.2f)
            setPadding(0, dp(2), dp(8), 0)
        })
        row.addView(textCol)
        val sw = Switch(activity).apply {
            isChecked = checked
            styleSwitch(this)
            setOnCheckedChangeListener { _, value -> onChecked(value) }
        }
        row.addView(sw)
        row.setOnClickListener { sw.toggle() }
        return row
    }

    val feedbackCard = CaptureUi.card(activity).apply {
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = dp(12) }

        addView(TextView(activity).apply {
            text = "提醒反馈"
            textSize = 15f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(CaptureUi.textPrimary(activity))
        })
        addView(TextView(activity).apply {
            text = "入账成功时轻震提示"
            textSize = 12f
            setTextColor(CaptureUi.textSecondary(activity))
            setLineSpacing(0f, 1.2f)
            setPadding(0, dp(4), 0, dp(6))
        })
        addView(
            buildFeedbackRow(
                title = "检测到账单时震动",
                desc = "捕获到新账单时震动",
                checked = CapturePrefs.isDetectVibrateEnabled(activity),
            ) { CapturePrefs.setDetectVibrateEnabled(activity, it) },
        )
        addView(
            buildFeedbackRow(
                title = "入账成功震动",
                desc = "气泡、通知栏、待记页入账成功后震动",
                checked = Prefs.isSaveVibrateEnabled(activity),
            ) { Prefs.setSaveVibrateEnabled(activity, it) },
        )
    }
    container.addView(feedbackCard)
    container.addView(buildRuleModeCard())

    val transferDedupCard = CaptureUi.card(activity).apply {
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = dp(12) }

        val headerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            background = CaptureUi.rippleBg(activity, CaptureUi.bgSurface(activity))
        }
        val headerText = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        headerText.addView(TextView(activity).apply {
            text = "转账到账自动判重"
            textSize = 15f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(CaptureUi.textPrimary(activity))
        })
        headerText.addView(TextView(activity).apply {
            text = "转账或提现后，收款方的入账通知自动归入「重复」，避免重复记账"
            textSize = 12f
            setTextColor(CaptureUi.textSecondary(activity))
            setLineSpacing(0f, 1.2f)
            setPadding(0, dp(2), dp(8), 0)
        })
        headerRow.addView(headerText)
        val swDedup = Switch(activity).apply {
            isChecked = CapturePrefs.isTransferIncomeDedupEnabled(activity)
            styleSwitch(this)
            setOnCheckedChangeListener { _, checked ->
                CapturePrefs.setTransferIncomeDedupEnabled(activity, checked)
            }
        }
        headerRow.addView(swDedup)
        headerRow.setOnClickListener { swDedup.toggle() }
        addView(headerRow)

        addView(TextView(activity).apply {
            text = "匹配时间范围"
            textSize = 12f
            setTextColor(CaptureUi.textMuted(activity))
            setPadding(0, dp(12), 0, 0)
        })

        val windowRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
        }
        val currentWindow = CapturePrefs.getTransferIncomeDedupWindowSeconds(activity)
        val presetOptions = listOf(
            60 to "1分钟",
            180 to "3分钟",
            300 to "5分钟",
            600 to "10分钟",
        )
        val presetSeconds = presetOptions.map { it.first }.toSet()
        val optionViews = mutableListOf<TextView>()
        lateinit var customTv: TextView

        fun styleCapsule(tv: TextView, isSel: Boolean) {
            tv.setTypeface(tv.typeface, if (isSel) Typeface.BOLD else Typeface.NORMAL)
            tv.setTextColor(if (isSel) CaptureUi.brand(activity) else CaptureUi.textSecondary(activity))
            tv.background = CaptureUi.rippleBg(
                fillColor = if (isSel) CaptureUi.brandSoft(activity) else CaptureUi.bgSubtle(activity),
                radiusPx = dp(999),
                strokeWidthPx = dp(1),
                strokeColor = if (isSel) CaptureUi.brand(activity) else CaptureUi.border(activity),
            )
        }

        fun updateWindowSelection(chosenSeconds: Int) {
            CapturePrefs.setTransferIncomeDedupWindowSeconds(activity, chosenSeconds)
            presetOptions.forEachIndexed { idx, (sec, _) ->
                val isSel = sec == chosenSeconds
                val tv = optionViews.getOrNull(idx) ?: return@forEachIndexed
                styleCapsule(tv, isSel)
            }
            val isCustom = chosenSeconds !in presetSeconds
            customTv.text = if (isCustom) "${chosenSeconds}秒" else "自定义"
            styleCapsule(customTv, isCustom)
        }

        presetOptions.forEachIndexed { index, (seconds, label) ->
            val selected = currentWindow == seconds
            val tv = TextView(activity).apply {
                text = label
                textSize = 12.5f
                gravity = Gravity.CENTER
                styleCapsule(this, selected)
                setPadding(dp(8), dp(7), dp(8), dp(7))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (index > 0) marginStart = dp(6)
                }
                setOnClickListener { updateWindowSelection(seconds) }
            }
            optionViews.add(tv)
            windowRow.addView(tv)
        }

        val isCustomInitial = currentWindow !in presetSeconds
        customTv = TextView(activity).apply {
            text = if (isCustomInitial) "${currentWindow}秒" else "自定义"
            textSize = 12.5f
            gravity = Gravity.CENTER
            styleCapsule(this, isCustomInitial)
            setPadding(dp(8), dp(7), dp(8), dp(7))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(6)
            }
            setOnClickListener {
                val input = EditText(activity).apply {
                    inputType = InputType.TYPE_CLASS_NUMBER
                    hint = "输入秒数 (10~3600)"
                    val cur = CapturePrefs.getTransferIncomeDedupWindowSeconds(activity)
                    if (cur !in presetSeconds) setText(cur.toString())
                }
                val container = FrameLayout(activity).apply {
                    setPadding(dp(20), dp(10), dp(20), dp(4))
                    addView(input)
                }
                AlertDialog.Builder(activity)
                    .setTitle("自定义匹配时间范围")
                    .setMessage("请输入转账与到账通知匹配的最大间隔（秒）：")
                    .setView(container)
                    .setPositiveButton("确定") { _, _ ->
                        val sec = input.text?.toString()?.toIntOrNull()
                        if (sec == null || sec < 10 || sec > 3600) {
                            toast("请输入 10~3600 之间的秒数")
                            return@setPositiveButton
                        }
                        updateWindowSelection(sec)
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }
        }
        windowRow.addView(customTv)
        addView(windowRow)
    }
    container.addView(transferDedupCard)

    val debugCard = CaptureUi.card(activity).apply {
        addView(TextView(activity).apply {
            text = "调试与验证工具箱"
            textSize = 15f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(CaptureUi.textPrimary(activity))
            setPadding(0, 0, 0, dp(10))
        })

        val btnRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        btnRow.addView(
            CaptureUi.button(
                activity = activity,
                text = "模拟支出",
                textColor = CaptureUi.success(activity),
                bgColor = CaptureUi.successSoft(activity),
                strokeColor = CaptureUi.successBorder(activity),
            ) { onSimulateExpense() }.apply {
                setOnLongClickListener {
                    if (onCustomSimulateExpense != null) {
                        onCustomSimulateExpense(LocalBillType.TYPE_EXPENSE)
                    } else {
                        showCustomSimulateDialog(initialBillType = LocalBillType.TYPE_EXPENSE)
                    }
                    true
                }
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) },
        )
        btnRow.addView(
            CaptureUi.button(
                activity = activity,
                text = "模拟收入",
                textColor = CaptureUi.brand(activity),
                bgColor = CaptureUi.brandSoft(activity),
                strokeColor = CaptureUi.brandBorder(activity),
            ) { onSimulateWcdb() }.apply {
                setOnLongClickListener {
                    if (onCustomSimulateExpense != null) {
                        onCustomSimulateExpense(LocalBillType.TYPE_INCOME)
                    } else {
                        showCustomSimulateDialog(initialBillType = LocalBillType.TYPE_INCOME)
                    }
                    true
                }
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        addView(btnRow)

        val clearLink = TextView(activity).apply {
            text = "清空待记历史"
            textSize = 12f
            setTextColor(CaptureUi.textMuted(activity))
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, 0)
            setOnClickListener {
                AlertDialog.Builder(activity)
                    .setTitle("清空历史")
                    .setMessage("确定清空全部待记历史吗？账单本身不受影响。")
                    .setPositiveButton("清空") { _, _ ->
                        scope.launch {
                            withContext(Dispatchers.IO) {
                                CaptureApp.from(activity).repository.clearHistory()
                            }
                            toast("已清空待记历史")
                            onDataChanged()
                        }
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }
        }
        addView(clearLink)
    }
    container.addView(debugCard)

    val migrationCard = CaptureUi.card(activity).apply {
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(12) }

        addView(TextView(activity).apply {
            text = "从其他记账 App 导入"
            textSize = 15f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(CaptureUi.textPrimary(activity))
            setPadding(0, 0, 0, dp(6))
        })
        addView(TextView(activity).apply {
            text = "可从本地「自动记账 (52045)」导入历史分类、资产映射与数据规则"
            textSize = 12f
            setTextColor(CaptureUi.textSecondary(activity))
            setLineSpacing(0f, 1.2f)
            setPadding(0, 0, 0, dp(10))
        })

        val mRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        mRow.addView(
            CaptureUi.button(
                activity = activity,
                text = "从自动记账导入分类/资产",
                textColor = CaptureUi.brand(activity),
                bgColor = CaptureUi.brandSoft(activity),
                strokeColor = CaptureUi.brandBorder(activity),
                textSizeSp = 12f,
            ) { triggerAutoAccountingImport() },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.2f).apply { marginEnd = dp(8) },
        )
        mRow.addView(
            CaptureUi.button(
                activity = activity,
                text = "同步本机数据规则",
                textColor = CaptureUi.textSecondary(activity),
                bgColor = CaptureUi.bgSubtle(activity),
                strokeColor = CaptureUi.border(activity),
                textSizeSp = 12f,
            ) { onSyncDataRules?.invoke() },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        addView(mRow)
    }
    container.addView(migrationCard)

    return scroll
}

internal fun RuleMappingViews.triggerAutoAccountingImport() {
    val progressDialog = AlertDialog.Builder(activity)
        .setTitle("正在从自动记账导入")
        .setMessage("正在连接本地 127.0.0.1:52045 拉取资产映射与分类规则...")
        .setCancelable(false)
        .create()
    progressDialog.show()

    scope.launch {
        val result = AutoAccountingRuleImporter.importFromLocalServer(activity)
        progressDialog.dismiss()
        if (result.isSuccess) {
            AlertDialog.Builder(activity)
                .setTitle("导入成功")
                .setMessage("成功同步导入：\n• 资产映射：${result.assetCount} 条\n• 分类规则：${result.categoryCount} 条")
                .setPositiveButton("好的", null)
                .show()
            onDataChanged()
        } else {
            AlertDialog.Builder(activity)
                .setTitle("连接自动记账服务失败")
                .setMessage("${result.error}\n\n排查建议：\n1. 确保同机已安装并运行「自动记账」\n2. 确保自动记账的本地核心服务已启动（端口 52045）\n3. 检查是否有权限或省电策略拦截了本机环回通信")
                .setPositiveButton("知道了", null)
                .show()
        }
    }
}

/**
 * 流式布局：关键词胶囊按可用宽度自动换行，保证长关键词整体可读不截断。
 */
internal class ChipsFlowLayout(
    context: Context,
    private val horizontalSpacing: Int = 0,
    private val verticalSpacing: Int = 0,
) : ViewGroup(context) {

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val widthMode = MeasureSpec.getMode(widthMeasureSpec)
        val widthSize = MeasureSpec.getSize(widthMeasureSpec)
        val maxWidth = if (widthMode == MeasureSpec.UNSPECIFIED) {
            Int.MAX_VALUE
        } else {
            (widthSize - paddingLeft - paddingRight).coerceAtLeast(0)
        }

        var currentLineWidth = 0
        var currentLineHeight = 0
        var totalHeight = 0
        var maxLineWidth = 0
        var hasVisibleChild = false

        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child.visibility == GONE) continue
            hasVisibleChild = true

            measureChild(child, widthMeasureSpec, heightMeasureSpec)
            val childW = child.measuredWidth
            val childH = child.measuredHeight

            if (currentLineWidth + childW > maxWidth && currentLineWidth > 0) {
                maxLineWidth = maxOf(maxLineWidth, currentLineWidth - horizontalSpacing)
                totalHeight += currentLineHeight + verticalSpacing
                currentLineWidth = childW + horizontalSpacing
                currentLineHeight = childH
            } else {
                currentLineWidth += childW + horizontalSpacing
                currentLineHeight = maxOf(currentLineHeight, childH)
            }
        }

        if (!hasVisibleChild) {
            setMeasuredDimension(
                resolveSize(0, widthMeasureSpec),
                resolveSize(0, heightMeasureSpec),
            )
            return
        }

        maxLineWidth = maxOf(maxLineWidth, if (currentLineWidth > 0) currentLineWidth - horizontalSpacing else 0)
        totalHeight += currentLineHeight

        val finalWidth = resolveSize(maxLineWidth + paddingLeft + paddingRight, widthMeasureSpec)
        val finalHeight = resolveSize(totalHeight + paddingTop + paddingBottom, heightMeasureSpec)
        setMeasuredDimension(finalWidth, finalHeight)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val maxRight = (r - l) - paddingRight
        var curX = paddingLeft
        var curY = paddingTop
        var currentLineHeight = 0

        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child.visibility == GONE) continue

            val childW = child.measuredWidth
            val childH = child.measuredHeight

            if (curX + childW > maxRight && curX > paddingLeft) {
                curX = paddingLeft
                curY += currentLineHeight + verticalSpacing
                currentLineHeight = childH
            } else {
                currentLineHeight = maxOf(currentLineHeight, childH)
            }

            child.layout(curX, curY, curX + childW, curY + childH)
            curX += childW + horizontalSpacing
        }
    }
}

