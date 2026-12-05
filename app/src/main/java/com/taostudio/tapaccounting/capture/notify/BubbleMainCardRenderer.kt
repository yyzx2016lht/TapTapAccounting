package com.taostudio.tapaccounting.capture.notify

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.taostudio.tapaccounting.BookAccountManager
import com.taostudio.tapaccounting.Prefs
import com.taostudio.tapaccounting.R
import com.taostudio.tapaccounting.capture.CaptureApp
import com.taostudio.tapaccounting.capture.contract.CaptureSource
import com.taostudio.tapaccounting.capture.contract.CaptureSources
import com.taostudio.tapaccounting.capture.contract.LocalBillType
import com.taostudio.tapaccounting.capture.data.CaptureTypeRules
import com.taostudio.tapaccounting.capture.data.CategorySource
import com.taostudio.tapaccounting.capture.data.PaymentCapture
import com.taostudio.tapaccounting.capture.ui.ChipsFlowLayout
import com.taostudio.tapaccounting.capture.ui.TransferConfirmSheet
import com.taostudio.tapaccounting.data.local.AppDatabase
import com.taostudio.tapaccounting.ui.dialog.OverlayDialogs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private fun badgeColorOf(app: Context, source: String?): Int = when (source) {
    CaptureSource.WECHAT -> ContextCompat.getColor(app, R.color.wechat_brand)
    CaptureSource.ALIPAY -> ContextCompat.getColor(app, R.color.alipay_brand)
    else -> Color.parseColor(BubbleStyle.NEUTRAL_BADGE)
}

/** 气泡主卡片上除 [BubbleSession] 已持有之外的全部视图句柄。 */
internal class BubbleCardViews(
    val root: LinearLayout,
    val amountText: TextView,
    val subText: TextView,
    val countText: TextView,
    val sourceBadge: TextView,
    val statusText: TextView,
    val noteRow: LinearLayout,
    val noteInput: EditText,
    val summaryActions: LinearLayout,
    val inputActions: LinearLayout,
    val resultActions: LinearLayout,
    val classifyingActions: LinearLayout,
    val bookRow: ViewGroup,
    val grabber: FrameLayout,
    val btnClose: FrameLayout,
    val chipBook: TextView,
    val chipCategory: TextView,
    val chipSplit: TextView,
    val chipImage: TextView,
    val chipRefund: TextView,
    val btnDirect: TextView,
    val btnRefundList: TextView,
    val btnSmartIncome: TextView,
    val btnAdjust: TextView,
    val btnIgnore: TextView,
    val btnRefundAsIncome: TextView,
    val btnSaveOnly: TextView,
    val btnRecordInput: TextView,
    val btnRecordResult: TextView,
    val btnAdjustResult: TextView,
    val btnCollapseWhileBusy: TextView,
    val btnCancelClassify: TextView,
    val isRefund: Boolean,
)

/**
 * 主悬浮卡片的构建与单会话控制器。
 *
 * 由 `CaptureBubbleManager` 抽取：View 树、chip 栏、动态展开/贴底与按钮监听都在这里；
 * 窗口挂载状态由 [BubbleWindowManager] 唯一持有，peek 渲染见 `BubblePeekRenderer.kt`。
 */
internal object BubbleMainCardRenderer {

    fun build(
        runtime: BubbleRuntime,
        app: Context,
        wm: WindowManager,
        capture: PaymentCapture,
        pendingCount: Int,
    ): BubbleCardUi {
        val density = app.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density + 0.5f).toInt()

        // 任何一次触摸都取消「2 秒自动收起」，否则用户手指刚落到按钮上，卡片就自己缩了。
        val root = object : LinearLayout(app) {
            override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
                if (ev.actionMasked == MotionEvent.ACTION_DOWN) runtime.cancelAutoDismiss()
                return super.dispatchTouchEvent(ev)
            }
        }.apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(12))
            background = GradientDrawable().apply {
                setColor(Color.parseColor(BubbleStyle.CARD_BG))
                cornerRadius = dp(20).toFloat()
                setStroke(dp(1), Color.parseColor(BubbleStyle.CARD_STROKE))
            }
            elevation = dp(10).toFloat()
        }

        // 第 1 行：渠道徽标 + 大号金额 + 待记笔数胶囊 + 关闭
        val topRow = LinearLayout(app).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val isRefund = capture.subType == LocalBillType.SUBTYPE_REFUND || capture.needsRefundLink
        val isIncome = capture.billType == LocalBillType.TYPE_INCOME
        val typeSuffix = when {
            isRefund -> "·退款"
            isIncome -> "·收入"
            capture.billType == LocalBillType.TYPE_TRANSFER -> "·转账"
            else -> ""
        }
        val badge = TextView(app).apply {
            text = CaptureSources.displayName(capture.source) + typeSuffix
            textSize = 10.5f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor(BubbleStyle.CARD_TEXT_PRIMARY))
            setPadding(dp(7), dp(3), dp(7), dp(3))
            background = GradientDrawable().apply {
                setColor(badgeColorOf(app, capture.source))
                cornerRadius = dp(6).toFloat()
            }
        }
        topRow.addView(badge)

        // 金额：18sp 粗体、等宽数字，绝不再和后面的元素抢同一行基线。
        val tvAmount = TextView(app).apply {
            textSize = 18f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor(BubbleStyle.CARD_TEXT_PRIMARY))
            maxLines = 1
            isSingleLine = true
            ellipsize = android.text.TextUtils.TruncateAt.END
            fontFeatureSettings = "tnum"
            setPadding(dp(10), 0, dp(8), 0)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        topRow.addView(tvAmount)

        val tvCount = TextView(app).apply {
            text = "待记 ${pendingCount.coerceAtLeast(1)} 笔"
            textSize = 10.5f
            setTextColor(Color.parseColor(BubbleStyle.CARD_TEXT_SECONDARY))
            background = GradientDrawable().apply {
                setColor(Color.parseColor(BubbleStyle.COUNT_PILL_BG))
                cornerRadius = dp(999).toFloat()
            }
            setPadding(dp(8), dp(3), dp(8), dp(3))
        }
        topRow.addView(tvCount)

        val btnClose = FrameLayout(app).apply {
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(36)).apply { marginStart = dp(2) }
            isClickable = true
            contentDescription = "关闭待记气泡"
            addView(
                ImageView(app).apply {
                    setImageDrawable(
                        ContextCompat.getDrawable(app, R.drawable.ic_close)
                            ?.mutate()?.apply {
                                setTint(Color.parseColor(BubbleStyle.CARD_TEXT_SECONDARY))
                            },
                    )
                    scaleType = ImageView.ScaleType.FIT_CENTER
                },
                FrameLayout.LayoutParams(dp(14), dp(14), Gravity.CENTER),
            )
        }
        topRow.addView(btnClose)

        // 第 2 行：商户 · 支付方式（超长单行省略）
        val tvSub = TextView(app).apply {
            textSize = 12.5f
            setTextColor(Color.parseColor(BubbleStyle.CARD_TEXT_SECONDARY))
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(dp(1), dp(6), dp(1), 0)
        }

        // 顶部小把手：32dp 高触摸区，内部 36×4 视觉条，横屏竖屏都拉得动。
        val grabber = FrameLayout(app)
        grabber.addView(
            View(app).apply {
                background = GradientDrawable().apply {
                    setColor(Color.parseColor(BubbleStyle.GRABBER))
                    cornerRadius = dp(2).toFloat()
                }
            },
            FrameLayout.LayoutParams(dp(36), dp(4), Gravity.CENTER),
        )
        root.addView(
            grabber,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(32)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(2)
            },
        )
        root.addView(topRow)
        root.addView(tvSub)

        val tvStatus = TextView(app).apply {
            textSize = 13f
            setTextColor(Color.parseColor(BubbleStyle.CARD_TEXT_SECONDARY))
            setPadding(dp(2), dp(8), dp(2), 0)
            maxLines = 4
            visibility = View.GONE
        }
        root.addView(tvStatus)

        // 账本 chip：默认跟 App 当前选中；还款优先默认账本。点开可改，改完写回这条待记。
        val currentBook = BookAccountManager.resolveImportBook(
            app,
            capture.bookName,
            preferDefaultBook = CaptureTypeRules.isRepayment(capture.billType, capture.subType),
        )
        val bookRow = ChipsFlowLayout(app, horizontalSpacing = dp(8), verticalSpacing = dp(6)).apply {
            setPadding(0, dp(8), 0, 0)
        }
        val chipBook = TextView(app).apply {
            textSize = 12f
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER_VERTICAL
            maxLines = 1
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(12), dp(6), dp(12), dp(6))
        }
        val chipCategory = TextView(app).apply {
            textSize = 12f
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER_VERTICAL
            maxLines = 1
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(12), dp(6), dp(12), dp(6))
        }
        bookRow.addView(chipBook)
        bookRow.addView(chipCategory)
        root.addView(bookRow)

        val noteRow = LinearLayout(app).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(0, dp(10), 0, 0)
        }
        val etNote = EditText(app).apply {
            hint = "补一句备注，方便以后查找"
            setHintTextColor(Color.parseColor(BubbleStyle.INPUT_HINT))
            setTextColor(Color.parseColor(BubbleStyle.CARD_TEXT_PRIMARY))
            textSize = 14f
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = EditorInfo.IME_ACTION_DONE
            setPadding(dp(12), dp(9), dp(12), dp(9))
            background = GradientDrawable().apply {
                setColor(Color.parseColor(BubbleStyle.INPUT_BG))
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), Color.parseColor(BubbleStyle.INPUT_STROKE))
            }
        }
        etNote.setText(capture.note.orEmpty())
        etNote.setOnClickListener {
            val imm = app.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.showSoftInput(etNote, InputMethodManager.SHOW_IMPLICIT)
        }
        noteRow.addView(etNote)

        // 拆分/选图放在同一行：拆分为单选按钮式开关，图片只在拆分开启后出现，
        // 两者高度一致，窗口不会因为文案变化而抖。
        val splitRow = LinearLayout(app).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        val chipSplit = TextView(app).apply {
            textSize = 12f
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(6), dp(12), dp(6))
        }
        val chipImage = TextView(app).apply {
            text = "选图"
            textSize = 12f
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor(BubbleStyle.CHIP_TEXT))
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = GradientDrawable().apply {
                setColor(Color.parseColor(BubbleStyle.CHIP_BG))
                cornerRadius = dp(10).toFloat()
                setStroke(dp(1), Color.parseColor(BubbleStyle.CHIP_STROKE))
            }
            visibility = View.GONE
        }
        // 用矢量图标替代 📷 emoji；图标跟随文字色。
        applyChipIcon(app, chipImage, R.drawable.ic_image, BubbleStyle.CHIP_TEXT)
        splitRow.addView(chipSplit)
        // 仅退款显示「关联退款」；普通收入也有拆分和选图，和支出保持一致。
        val chipRefund = TextView(app).apply {
            text = "关联退款"
            textSize = 12f
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor(BubbleStyle.CHIP_WARN_TEXT))
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = GradientDrawable().apply {
                setColor(Color.parseColor(BubbleStyle.CHIP_WARN_BG))
                cornerRadius = dp(10).toFloat()
                setStroke(dp(1), Color.parseColor(BubbleStyle.CHIP_WARN_STROKE))
            }
            visibility = View.GONE
        }
        splitRow.addView(
            chipRefund,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        splitRow.addView(
            chipImage,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = dp(6) },
        )
        noteRow.addView(splitRow)
        root.addView(noteRow)

        fun actionRow(): LinearLayout = LinearLayout(app).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(0, dp(10), 0, 0)
        }

        fun actionButton(
            text: String,
            textColor: String,
            bgColor: String,
            strokeColor: String? = null,
        ): TextView = TextView(app).apply {
            this.text = text
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor(textColor))
            setPadding(dp(10), dp(11), dp(10), dp(11))
            minHeight = dp(40)
            background = GradientDrawable().apply {
                setColor(Color.parseColor(bgColor))
                cornerRadius = dp(12).toFloat()
                strokeColor?.let { setStroke(dp(1), Color.parseColor(it)) }
            }
        }

        val primaryBg = BubbleStyle.PRIMARY_BTN_BG
        val primaryText = BubbleStyle.PRIMARY_BTN_TEXT
        val secondaryBg = BubbleStyle.SECONDARY_BTN_BG
        val secondaryText = BubbleStyle.CARD_TEXT_PRIMARY
        val secondaryStroke = BubbleStyle.SECONDARY_BTN_STROKE
        val weakBg = BubbleStyle.WEAK_BTN_BG
        val weakText = BubbleStyle.WEAK_BTN_TEXT

        val summaryActions = actionRow()
        // 转账/还款不需要分类：气泡只给「直接计入 / 不计」，不引导补备注、智能归类或拆分。
        val summaryTransfer = BubbleRecordPolicy.isTransfer(capture)
        val summaryRefund = BubbleRecordPolicy.isRefund(capture)
        val btnDirect = actionButton("直接计入", primaryText, primaryBg)
        val btnRefundList = actionButton("退款清单", primaryText, primaryBg)
        val btnSmartIncome = actionButton("智能记账", primaryText, primaryBg)
        val btnAdjust = actionButton("详细修改", secondaryText, secondaryBg, secondaryStroke)
        val btnIgnore = actionButton("跳过", weakText, weakBg)
        val btnRefundAsIncome = actionButton("按普通收入记", secondaryText, secondaryBg, secondaryStroke)
        if (summaryTransfer) {
            summaryActions.addView(
                btnDirect,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.25f).apply { marginEnd = dp(6) },
            )
            summaryActions.addView(
                btnIgnore,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.7f),
            )
        } else if (summaryRefund) {
            // 退款：退款清单（悬浮窗退款模式）/ 智能记账（普通收入态，可再切退款）/ 不计
            summaryActions.addView(
                btnRefundList,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.15f).apply { marginEnd = dp(6) },
            )
            summaryActions.addView(
                btnSmartIncome,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.15f).apply { marginEnd = dp(6) },
            )
            summaryActions.addView(
                btnIgnore,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.7f),
            )
        } else {
            summaryActions.addView(
                btnSmartIncome,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.25f).apply { marginEnd = dp(6) },
            )
            summaryActions.addView(
                btnAdjust,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.8f).apply { marginEnd = dp(6) },
            )
            summaryActions.addView(
                btnIgnore,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.7f),
            )
        }
        root.addView(summaryActions)

        val inputActions = actionRow()
        val btnSaveOnly = actionButton("保存备注", secondaryText, secondaryBg, secondaryStroke)
        val btnRecordInput = actionButton("记这笔", primaryText, primaryBg)
        inputActions.addView(
            btnSaveOnly,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) },
        )
        inputActions.addView(
            btnRecordInput,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.2f),
        )
        root.addView(inputActions)

        val resultActions = actionRow()
        val btnRecordResult = actionButton("记这笔", primaryText, primaryBg)
        val btnAdjustResult = actionButton("修改", secondaryText, secondaryBg, secondaryStroke)
        resultActions.addView(
            btnRecordResult,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.2f).apply { marginEnd = dp(8) },
        )
        resultActions.addView(
            btnAdjustResult,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        root.addView(resultActions)

        // 归类中态：明确给出「收起到角落（AI 后台继续）」与「取消（保留备注）」两条退路。
        val classifyingActions = actionRow()
        val btnCollapseWhileBusy = actionButton("收起到角落", secondaryText, secondaryBg, secondaryStroke)
        val btnCancelClassify = actionButton("取消", weakText, weakBg)
        classifyingActions.addView(
            btnCollapseWhileBusy,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) },
        )
        classifyingActions.addView(
            btnCancelClassify,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.7f),
        )
        root.addView(classifyingActions)

        val views = BubbleCardViews(
            root = root,
            amountText = tvAmount,
            subText = tvSub,
            countText = tvCount,
            sourceBadge = badge,
            statusText = tvStatus,
            noteRow = noteRow,
            noteInput = etNote,
            summaryActions = summaryActions,
            inputActions = inputActions,
            resultActions = resultActions,
            classifyingActions = classifyingActions,
            bookRow = bookRow,
            grabber = grabber,
            btnClose = btnClose,
            chipBook = chipBook,
            chipCategory = chipCategory,
            chipSplit = chipSplit,
            chipImage = chipImage,
            chipRefund = chipRefund,
            btnDirect = btnDirect,
            btnRefundList = btnRefundList,
            btnSmartIncome = btnSmartIncome,
            btnAdjust = btnAdjust,
            btnIgnore = btnIgnore,
            btnRefundAsIncome = btnRefundAsIncome,
            btnSaveOnly = btnSaveOnly,
            btnRecordInput = btnRecordInput,
            btnRecordResult = btnRecordResult,
            btnAdjustResult = btnAdjustResult,
            btnCollapseWhileBusy = btnCollapseWhileBusy,
            btnCancelClassify = btnCancelClassify,
            isRefund = isRefund,
        )

        return BubbleCardUi(
            runtime = runtime,
            app = app,
            wm = wm,
            views = views,
            capture = capture,
            pendingCount = pendingCount,
            initialBook = currentBook,
            isRefund = isRefund,
        )
    }
}

internal class BubbleCardUi(
    internal val runtime: BubbleRuntime,
    internal val app: Context,
    private val wm: WindowManager,
    internal val views: BubbleCardViews,
    capture: PaymentCapture,
    pendingCount: Int,
    initialBook: String,
    internal val isRefund: Boolean,
) {
    internal val session = BubbleSession(
        app = app,
        root = views.root,
        amountText = views.amountText,
        subText = views.subText,
        countText = views.countText,
        sourceBadge = views.sourceBadge,
        statusText = views.statusText,
        noteRow = views.noteRow,
        noteInput = views.noteInput,
        splitEnabled = capture.splitRequested,
        summaryActions = views.summaryActions,
        inputActions = views.inputActions,
        resultActions = views.resultActions,
        classifyingActions = views.classifyingActions,
        bookRow = views.bookRow,
        inputRecordButton = views.btnRecordInput,
        resultRecordButton = views.btnRecordResult,
        resultAdjustButton = views.btnAdjustResult,
        capture = capture,
        pendingCount = pendingCount,
    )

    internal val root: LinearLayout get() = views.root
    internal var currentBook: String = initialBook
    internal var imageSplitHandler: ((List<Uri>) -> Unit)? = null

    init {
        styleBookChip(currentBook)
        styleCategoryChip()

        views.chipBook.setOnClickListener {
            val books = runCatching {
                BookAccountManager.getBookAccounts(app)
            }.getOrDefault(emptyList())
                .filter { it != BookAccountManager.ALL_BOOK }
            OverlayDialogs.showBookPickerDialog(
                ctx = app,
                books = (books + currentBook).distinct(),
                currentBook = currentBook,
            ) { chosen ->
                currentBook = BookAccountManager.resolveImportBook(app, chosen)
                session.capture = session.capture.copy(bookName = currentBook)
                styleBookChip(currentBook)
                session.draftUpdateJob = runtime.scope.launch {
                    withContext(Dispatchers.IO) {
                        runCatching {
                            CaptureApp.from(app).repository
                                .updateBookName(session.capture.id, currentBook)
                        }
                    }
                    CaptureNotifier.refreshAllAsync(app)
                }
                toast("账本已切换：$currentBook")
            }
        }

        views.chipCategory.setOnClickListener {
            if (session.busy) return@setOnClickListener
            val current = session.capture
            val pickerType = if (current.billType == LocalBillType.TYPE_INCOME) {
                Prefs.TYPE_INCOME
            } else {
                Prefs.TYPE_EXPENSE
            }
            OverlayDialogs.showGridCategoryPicker(
                ctx = app,
                currentSelectionText = current.categoryName.orEmpty(),
                type = pickerType,
                allowClear = true,
            ) { chosen ->
                val normalized = chosen.trim().takeIf { it.isNotEmpty() }
                val nextSource = if (normalized != null) CategorySource.MANUAL else null
                session.capture = session.capture.copy(
                    categoryName = normalized,
                    categorySource = nextSource,
                    categoryRuleId = null,
                )
                styleCategoryChip()
                if (session.state == BubbleState.RESULT) {
                    if (normalized != null) {
                        setStatus("归类：$normalized")
                    } else {
                        setStatus(
                            BubbleRecordPolicy.Block.MISSING_CATEGORY.message,
                            Color.parseColor(BubbleStyle.CARD_TEXT_WARN),
                        )
                    }
                    refreshResultConfirmButton()
                }
                session.draftUpdateJob = runtime.scope.launch {
                    withContext(Dispatchers.IO) {
                        runCatching {
                            CaptureApp.from(app).repository.updateDraft(
                                context = app,
                                id = session.capture.id,
                                note = session.capture.note,
                                assetName = session.capture.assetName,
                                categoryName = chosen,
                                categorySource = CategorySource.MANUAL,
                            )
                        }
                    }
                    CaptureNotifier.refreshAllAsync(app)
                }
                toast(if (normalized != null) "分类已切换：$normalized" else "已清除分类")
            }
        }

        wireSplitChips()
        refreshLinkSplitRow()

        session.onCaptureReplaced = { newCapture ->
            currentBook = BookAccountManager.resolveImportBook(
                app,
                newCapture.bookName,
                preferDefaultBook = CaptureTypeRules.isRepayment(newCapture.billType, newCapture.subType),
            )
            styleBookChip(currentBook)
            val newIsRefund = newCapture.subType == LocalBillType.SUBTYPE_REFUND || newCapture.needsRefundLink
            val newIsIncome = newCapture.billType == LocalBillType.TYPE_INCOME
            views.sourceBadge.text = CaptureSources.displayName(newCapture.source) + when {
                newIsRefund -> "·退款"
                newIsIncome -> "·收入"
                newCapture.billType == LocalBillType.TYPE_TRANSFER -> "·转账"
                else -> ""
            }
            (views.sourceBadge.background as? GradientDrawable)?.setColor(badgeColorOf(app, newCapture.source))
            session.splitEnabled = newCapture.splitRequested
            refreshLinkSplitRow()
            styleCategoryChip()
            if (session.state == BubbleState.RESULT) {
                refreshResultConfirmButton()
            }
        }

        wireGrabber()

        imageSplitHandler = { uris ->
            runBusy(state = BubbleState.CLASSIFYING, timeoutMs = IMAGE_SPLIT_OUTER_GUARD_MS) {
                previewImageSplitThenConfirm(session.capture, uris)
            }
        }

        wireButtons()

        session.noteInput.setOnEditorActionListener { _, actionId, event ->
            if (actionId == EditorInfo.IME_ACTION_DONE ||
                (event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
            ) {
                if (!session.busy) classifyBusyWithSplitTimeout()
                true
            } else {
                false
            }
        }

        session.renderSummary()
        applyState(BubbleState.SUMMARY)
    }

    internal fun dp(value: Int): Int =
        (value * app.resources.displayMetrics.density + 0.5f).toInt()

    internal fun isActive(): Boolean = runtime.session === session

    internal fun setStatus(text: String, color: Int = Color.parseColor(BubbleStyle.CARD_TEXT_PRIMARY)) {
        views.statusText.text = text
        views.statusText.setTextColor(color)
        views.statusText.visibility = View.VISIBLE
    }

    internal fun toast(message: String) {
        Toast.makeText(app, message, Toast.LENGTH_SHORT).show()
    }

    internal fun styleBookChip(book: String) {
        views.chipBook.text = "账本 · $book"
        views.chipBook.setTextColor(Color.parseColor(BubbleStyle.CHIP_TEXT))
        views.chipBook.background = GradientDrawable().apply {
            setColor(Color.parseColor(BubbleStyle.CHIP_BG))
            cornerRadius = dp(10).toFloat()
            setStroke(dp(1), Color.parseColor(BubbleStyle.CHIP_STROKE))
        }
    }

    internal fun styleCategoryChip() {
        val visible = BubbleRecordPolicy.shouldShowCategoryChip(session.capture, session.splitEnabled)
        views.chipCategory.visibility = if (visible) View.VISIBLE else View.GONE
        if (!visible) return

        val category = session.capture.categoryName?.trim()?.takeIf { it.isNotEmpty() }
        val hasCategory = category != null
        val textColor = if (hasCategory) BubbleStyle.CHIP_TEXT else BubbleStyle.CHIP_WARN_TEXT
        val bgColor = if (hasCategory) BubbleStyle.CHIP_BG else BubbleStyle.CHIP_WARN_BG
        val strokeColor = if (hasCategory) BubbleStyle.CHIP_STROKE else BubbleStyle.CHIP_WARN_STROKE
        views.chipCategory.text = if (hasCategory) "分类 · $category" else "待选分类"
        views.chipCategory.setTextColor(Color.parseColor(textColor))
        views.chipCategory.background = GradientDrawable().apply {
            setColor(Color.parseColor(bgColor))
            cornerRadius = dp(10).toFloat()
            setStroke(dp(1), Color.parseColor(strokeColor))
        }
        val icon = ContextCompat.getDrawable(app, R.drawable.ic_chevron_down)?.mutate()?.apply {
            setTint(Color.parseColor(textColor))
            val size = dp(10)
            setBounds(0, 0, size, size)
        }
        views.chipCategory.setCompoundDrawables(null, null, icon, null)
        views.chipCategory.compoundDrawablePadding = dp(4)
    }

    internal fun refreshResultConfirmButton() {
        val blockedByMissingCategory =
            BubbleRecordPolicy.isResultConfirmDisabledForMissingCategory(session.capture)
        session.resultRecordButton.isEnabled = !session.busy && !blockedByMissingCategory
        session.resultRecordButton.alpha = when {
            session.busy -> 0.6f
            blockedByMissingCategory -> 0.45f
            else -> 1f
        }
    }

    internal fun applyState(state: BubbleState) {
        val previous = session.state
        session.state = state
        session.noteRow.visibility = if (state == BubbleState.INPUT) View.VISIBLE else View.GONE
        session.inputActions.visibility = if (state == BubbleState.INPUT) View.VISIBLE else View.GONE
        session.summaryActions.visibility = if (state == BubbleState.SUMMARY) View.VISIBLE else View.GONE
        session.resultActions.visibility = if (state == BubbleState.RESULT) View.VISIBLE else View.GONE
        session.classifyingActions.visibility = if (state == BubbleState.CLASSIFYING) View.VISIBLE else View.GONE
        session.statusText.visibility = if (state == BubbleState.SUMMARY) View.GONE else View.VISIBLE
        // 只在最终确认页显示账本，不在汇总/输入/归类过程中常驻。
        views.bookRow.visibility = if (state == BubbleState.RESULT) View.VISIBLE else View.GONE
        session.inputRecordButton.isEnabled = !session.busy
        session.resultRecordButton.isEnabled = !session.busy
        session.resultAdjustButton.isEnabled = !session.busy

        if (state != BubbleState.INPUT && previous == BubbleState.INPUT) {
            runtime.hideInput(app, session.noteInput)
            // 退出输入态恢复正常贴底距离，软键盘收起后卡片回到底部。
            runtime.windows.currentParams?.let { params ->
                params.y = dp(68)
                runtime.windows.currentView?.let { view -> runCatching { wm.updateViewLayout(view, params) } }
            }
        }
        when (state) {
            BubbleState.SUMMARY -> {
                // 2 秒无操作自动缩成胶囊；用户也可以手动下滑或点窗口外提前收。
                runtime.scheduleAutoPeek(app, 2_000L)
            }

            BubbleState.INPUT -> {
                runtime.cancelAutoDismiss()
                val override = session.inputStatusOverride
                setStatus(
                    override ?: "补一句备注，自动归类",
                    when {
                        override == null -> Color.parseColor(BubbleStyle.CARD_TEXT_SECONDARY)
                        session.backgroundStatus == PeekBgStatus.ERROR -> ContextCompat.getColor(app, R.color.danger_color)
                        else -> Color.parseColor(BubbleStyle.CARD_TEXT_WARN)
                    },
                )
                if (previous != BubbleState.INPUT) runtime.enableWindowFocus(app)
                refreshLinkSplitRow()
            }

            BubbleState.CLASSIFYING -> {
                runtime.cancelAutoDismiss()
                setStatus("正在智能归类…\n可以收起到角落，AI 会继续在后台跑", Color.parseColor(BubbleStyle.CARD_TEXT_SECONDARY))
                session.backgroundStatus = PeekBgStatus.WORKING
                if (runtime.isPeeking) runtime.updatePeekBadge(session)
            }

            BubbleState.SPLIT -> {
                runtime.cancelAutoDismiss()
            }

            BubbleState.RESULT -> {
                runtime.cancelAutoDismiss()
                styleCategoryChip()
                refreshResultConfirmButton()
                session.backgroundStatus = PeekBgStatus.READY
                if (runtime.isPeeking) {
                    runtime.extendPeekDeadline()
                    runtime.updatePeekBadge(session)
                    runtime.pulsePeek(app)
                }
            }

            BubbleState.RECORDED -> {
                runtime.cancelAutoDismiss()
                runtime.scheduleAutoDismiss(app, 2_500L)
            }
        }
    }

    private fun wireGrabber() {
        // 收起手势：只认「拖够距离」或「向下甩」。
        // 原来的 40dp 死阈值太容易误触，手指抖一下卡片就没了。
        var grabberDownY = 0f
        var grabberBaseCenterY = 0
        var grabberActive = false
        var grabberArmed = false
        var grabberVelocity: VelocityTracker? = null
        val touchSlop = ViewConfiguration.get(app).scaledTouchSlop.toFloat()

        // 卡片高度不同，阈值跟着高度走：夹在 48~72dp 之间。
        fun collapseThreshold(): Float {
            val h = session.root.height.coerceAtLeast(dp(160))
            return (h * 0.26f).coerceIn(dp(48).toFloat(), dp(72).toFloat())
        }

        views.grabber.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    grabberDownY = event.rawY
                    val loc = IntArray(2)
                    session.root.getLocationOnScreen(loc)
                    grabberBaseCenterY = loc[1] - session.root.translationY.toInt() + session.root.height / 2
                    grabberActive = false
                    grabberArmed = false
                    // 手势级 tracker：用一次就回收，绝不跨「收起 → 重新拉起」复用。
                    grabberVelocity?.recycle()
                    grabberVelocity = VelocityTracker.obtain().also { it.addMovement(event) }
                    session.root.animate().cancel()
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    grabberVelocity?.addMovement(event)
                    val rawDy = event.rawY - grabberDownY
                    if (rawDy < 0f) {
                        // 把手只负责「收起」，往上拉只给 20% 阻尼，回弹时更有边界感。
                        session.root.translationY = rawDy * 0.2f
                        session.root.alpha = 1f
                        session.root.scaleX = 1f
                        session.root.scaleY = 1f
                        grabberArmed = false
                        return@setOnTouchListener true
                    }
                    if (!grabberActive && rawDy > touchSlop) {
                        grabberActive = true
                        session.root.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                    }
                    val threshold = collapseThreshold()
                    // 过了阈值再拉只剩 35% 位移，像拉皮筋：拉不动了，但还跟着手。
                    val overshoot = (rawDy - threshold).coerceAtLeast(0f)
                    val shown = rawDy - overshoot * 0.65f
                    session.root.translationY = shown
                    val squish = (shown / session.root.height.coerceAtLeast(dp(160)))
                        .coerceIn(0f, 1f)
                    session.root.alpha = 1f - squish * 0.45f
                    session.root.scaleX = 1f - squish * 0.04f
                    session.root.scaleY = 1f - squish * 0.04f
                    val armed = rawDy >= threshold
                    if (armed != grabberArmed) {
                        grabberArmed = armed
                        session.root.performHapticFeedback(
                            if (armed) HapticFeedbackConstants.LONG_PRESS
                            else HapticFeedbackConstants.CONTEXT_CLICK,
                        )
                    }
                    true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val tracker = grabberVelocity
                    grabberVelocity = null
                    tracker?.addMovement(event)
                    tracker?.computeCurrentVelocity(1000)
                    val vy = tracker?.yVelocity ?: 0f
                    tracker?.recycle()
                    val travel = event.rawY - grabberDownY
                    // 快甩也要先过 slop，否则一次点击就会被当成收起。
                    val flung = vy > dp(1100) && travel > touchSlop * 2
                    // busy 只阻止重复提交，不再封锁收起：归类中也能收起到角落。
                    val canCollapse = BubbleStatePolicy.canCollapse(session.state, session.busy)
                    if (canCollapse && grabberActive && (grabberArmed || flung)) {
                        runtime.enterPeek(app, grabberBaseCenterY)
                    } else {
                        session.root.animate().translationY(0f).alpha(1f)
                            .scaleX(1f).scaleY(1f)
                            .setDuration(180L)
                            .setInterpolator(DecelerateInterpolator())
                            .start()
                    }
                    true
                }

                else -> false
            }
        }
    }

    internal suspend fun persistNote(noteText: String?): PaymentCapture? {
        val repository = CaptureApp.from(app).repository
        return withContext(Dispatchers.IO) {
            val existing = repository.findById(session.capture.id) ?: return@withContext null
            val normalized = noteText?.trim().orEmpty()
            if (normalized == existing.note?.trim().orEmpty()) {
                existing
            } else {
                repository.updateNoteAndReclassify(app, existing.id, normalized)
            }
        }
    }

    internal fun showSummary() {
        session.renderSummary()
        applyState(BubbleState.SUMMARY)
    }

    /** 客户端超时：保留备注，回落输入态；已收起则把胶囊切到「待重试」。 */
    internal fun onBusyTimeout(messageOverride: String? = null) {
        if (!isActive()) return
        session.inputStatusOverride =
            messageOverride ?: "AI 超时了，备注已保留，点「记这笔」重试；也可以先「保存备注」"
        session.backgroundStatus = PeekBgStatus.ERROR
        if (runtime.isPeeking) {
            runtime.updatePeekBadge(session)
            runtime.extendPeekDeadline()
            runtime.schedulePeekDismiss(app)
        } else {
            applyState(BubbleState.INPUT)
        }
    }

    internal fun classifyBusyWithSplitTimeout() {
        val isSplit = session.splitEnabled
        runBusy(
            state = BubbleState.CLASSIFYING,
            timeoutMs = classifyBusyTimeoutMs(isSplit),
            timeoutMessage = if (isSplit) {
                "拆分超时了，备注已保留，点「记这笔」重试；也可以先「保存备注」"
            } else {
                null
            },
        ) { classifyThenResult() }
    }

    internal fun runBusy(
        state: BubbleState? = null,
        timeoutMs: Long = AI_TIMEOUT_MS,
        timeoutMessage: String? = null,
        block: suspend () -> Unit,
    ) {
        if (session.busy) return
        session.busy = true
        runtime.cancelAutoDismiss()
        runtime.cancelPeekDismiss()
        if (state != null) applyState(state)
        session.inputRecordButton.alpha = 0.6f
        session.resultRecordButton.alpha = 0.6f
        session.resultAdjustButton.alpha = 0.6f
        // 取消旧任务后再挂新任务：主动取消绝不能当成错误弹 toast。
        session.workJob?.cancel()
        session.workJob = runtime.scope.launch {
            try {
                val completed = withTimeoutOrNull(timeoutMs) { block() } != null
                if (!completed) onBusyTimeout(timeoutMessage)
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                if (isActive()) {
                    toast("操作失败：${t.message ?: t.javaClass.simpleName}")
                    session.backgroundStatus = PeekBgStatus.ERROR
                    showSummary()
                }
            } finally {
                session.busy = false
                session.workJob = null
                session.inputRecordButton.alpha = 1f
                session.inputRecordButton.isEnabled = true
                session.resultAdjustButton.alpha = 1f
                session.resultAdjustButton.isEnabled = true
                // 记账键同时受「缺分类」限制，且胶囊态下不会重走 applyState：统一按当前 capture 刷新。
                refreshResultConfirmButton()
                if (isActive()) {
                    if (runtime.isPeeking) {
                        // AI 完成后才开始胶囊倒计时，并刷新后台状态文案。
                        session.backgroundStatus = when (session.state) {
                            BubbleState.RESULT, BubbleState.SPLIT -> PeekBgStatus.READY
                            BubbleState.INPUT -> PeekBgStatus.ERROR
                            else -> PeekBgStatus.IDLE
                        }
                        runtime.extendPeekDeadline()
                        runtime.updatePeekBadge(session)
                        runtime.schedulePeekDismiss(app)
                    } else {
                        applyState(session.state)
                    }
                }
            }
        }
    }

    internal fun openInput() {
        // 第一时间拆掉所有自动收起定时器，避免刚展开就被缩回胶囊；
        // state 交给 applyState 切换，保证 INPUT 的聚焦与贴底逻辑一定执行。
        session.inputStatusOverride = null
        runtime.cancelAutoDismiss()
        runtime.cancelPeekDismiss()
        session.renderSummary()
        applyState(BubbleState.INPUT)
    }

    internal fun openBubbleRefundPicker() {
        if (session.busy) return
        runtime.cancelAutoDismiss()
        val linkedId = session.capture.refundSourceBillId?.takeIf { it > 0L }
        OverlayDialogs.showRefundBillPickerDialog(
            ctx = app,
            afterTimeMillis = 0L,
            defaultLimit = 30,
            enableScrollPagination = false,
            footerHintText = "30笔之前的可以在待记收件箱里找到",
            showUnlink = linkedId != null,
            onConfirm = { bill ->
                runBusy {
                    val noteText = session.noteInput.text?.toString()?.trim()
                    if (!noteText.isNullOrBlank()) {
                        persistNote(noteText)?.let { session.capture = it }
                    }
                    val targetBook = BookAccountManager
                        .resolveWritableBook(app, bill.bookName)
                    val oldBook = session.capture.bookName.orEmpty()
                    val updated = withContext(Dispatchers.IO) {
                        CaptureApp.from(app).repository.markAsRefund(session.capture.id, bill, targetBook)
                    }
                    if (updated != null) {
                        session.capture = updated
                        session.refundSource = bill
                        if (targetBook != oldBook) {
                            toast(app.getString(R.string.refund_book_switched_fmt, targetBook))
                        }
                        session.renderSummary()
                        refreshLinkSplitRow()
                        importFromResult(dismissImmediatelyOnSuccess = true)
                    }
                }
            },
            onUnlink = {
                runtime.scope.launch {
                    val updated = withContext(Dispatchers.IO) {
                        CaptureApp.from(app).repository.unlinkRefundSource(session.capture.id)
                    }
                    if (updated != null) {
                        session.capture = updated
                        session.refundSource = null
                        toast("已取消关联")
                        session.renderSummary()
                        refreshLinkSplitRow()
                    }
                }
            },
            onDismiss = {
                if (isActive() && session.state == BubbleState.SUMMARY && !session.busy) {
                    runtime.scheduleAutoPeek(app, 2_000L)
                }
            },
        )
    }

    // 转账确认统一入口：气泡内选转入账户，选完回到本面板再确认，不跳悬浮窗。
    internal fun showTransferSheet(capture: PaymentCapture) {
        TransferConfirmSheet.show(
            context = app,
            item = capture,
            onConfirm = { runBusy { importFromResult() } },
            onPickToAsset = {
                OverlayDialogs.showGridAssetPicker(
                    ctx = app,
                    currentSelectionText = capture.toAssetName.orEmpty(),
                    title = "选择转入账户",
                    allowClear = true,
                ) { chosen ->
                    runBusy {
                        val repository = CaptureApp.from(app).repository
                        val latest = withContext(Dispatchers.IO) {
                            repository.findById(session.capture.id) ?: session.capture
                        }
                        val picked = chosen.trim()
                        val updated = withContext(Dispatchers.IO) {
                            if (picked.isEmpty()) {
                                repository.updateToAssetName(latest.id, null)
                            } else {
                                repository.rememberToAssetMapping(app, latest.toAssetName, picked)
                                repository.updateToAssetName(latest.id, picked)
                            }
                            if (picked.isNotEmpty() && BubbleRecordPolicy.isTransfer(latest)) {
                                val assets = runCatching {
                                    AppDatabase.getDatabase(app).assetDao().getAllAssetsList()
                                }.getOrDefault(emptyList())
                                val target = assets.firstOrNull { it.name.trim() == picked }
                                if (target != null) {
                                    val targetType = if (target.assetCategory == "CREDIT_CARD") {
                                        LocalBillType.TYPE_TRANSFER to LocalBillType.SUBTYPE_REPAYMENT
                                    } else {
                                        LocalBillType.TYPE_TRANSFER to LocalBillType.SUBTYPE_NORMAL
                                    }
                                    if (latest.billType != targetType.first ||
                                        latest.subType != targetType.second
                                    ) {
                                        repository.updateBillTypeAndSubType(
                                            latest.id,
                                            targetType.first,
                                            targetType.second,
                                        )
                                    }
                                }
                            }
                            repository.findById(latest.id) ?: latest.copy(
                                toAssetName = picked.takeIf { it.isNotEmpty() },
                            )
                        }
                        if (!isActive()) return@runBusy
                        session.capture = updated
                        session.renderSummary()
                        toast(
                            if (picked.isEmpty()) "已清除转入账户" else "转入账户：$picked",
                        )
                        showTransferSheet(updated)
                    }
                }
            },
            onPickBook = {
                val books = runCatching {
                    BookAccountManager.getBookAccounts(app)
                }.getOrDefault(emptyList())
                    .filter { it != BookAccountManager.ALL_BOOK }
                OverlayDialogs.showBookPickerDialog(
                    ctx = app,
                    books = (books + currentBook).distinct(),
                    currentBook = currentBook,
                ) { chosen ->
                    runBusy {
                        val repository = CaptureApp.from(app).repository
                        val resolved = BookAccountManager
                            .resolveImportBook(app, chosen)
                        withContext(Dispatchers.IO) {
                            repository.updateBookName(session.capture.id, resolved)
                        }
                        if (!isActive()) return@runBusy
                        currentBook = resolved
                        styleBookChip(resolved)
                        session.capture = session.capture.copy(bookName = resolved)
                        session.renderSummary()
                        toast("账本已切换：$resolved")
                        showTransferSheet(session.capture)
                    }
                }
            },
        )
    }

    private fun wireButtons() {
        views.btnClose.setOnClickListener { runtime.dismissImmediate(app) }
        views.btnRefundList.setOnClickListener {
            openBubbleRefundPicker()
        }
        views.btnSmartIncome.setOnClickListener {
            if (session.busy) return@setOnClickListener
            if (BubbleRecordPolicy.isRefund(session.capture)) {
                // 退款分支的智能记账：按普通收入态打开悬浮窗（可备注/分类，右下仍可切退款）。
                runBusy { fineTuneAsNormalIncome(session.noteInput.text?.toString()?.trim()) }
            } else {
                openInput()
            }
        }
        views.btnDirect.setOnClickListener {
            if (session.busy) return@setOnClickListener
            if (BubbleRecordPolicy.isTransfer(session.capture)) {
                showTransferSheet(session.capture)
            } else {
                runBusy { importFromResult() }
            }
        }
        views.btnAdjust.setOnClickListener {
            if (session.busy) return@setOnClickListener
            runBusy { fineTune(session.noteInput.text?.toString()?.trim(), null) }
        }
        views.btnIgnore.setOnClickListener {
            if (session.busy) return@setOnClickListener
            runBusy { ignoreCapture() }
        }
        views.btnSaveOnly.setOnClickListener {
            if (session.busy) return@setOnClickListener
            runBusy { saveNoteOnly() }
        }
        views.btnRecordInput.setOnClickListener {
            classifyBusyWithSplitTimeout()
        }
        views.btnRecordResult.setOnClickListener {
            runBusy { importFromResult() }
        }
        views.btnAdjustResult.setOnClickListener {
            if (session.busy) return@setOnClickListener
            runBusy { fineTune(session.noteInput.text?.toString()?.trim(), null) }
        }
        // 归类中：收起到角落（AI 后台继续跑）/ 取消（立刻停掉在途任务，保留备注）。
        views.btnCollapseWhileBusy.setOnClickListener { runtime.enterPeek(app) }
        views.btnCancelClassify.setOnClickListener {
            session.workJob?.cancel()
            session.workJob = null
            session.busy = false
            session.backgroundStatus = PeekBgStatus.IDLE
            session.inputStatusOverride = "已取消归类，备注还在，可点「记这笔」重试"
            applyState(BubbleState.INPUT)
        }
    }

    /** 退款：异步补读原账单信息并刷新摘要（纯手动关联，不自动猜）。 */
    internal fun loadRefundSourceAsync() {
        val s = session
        runtime.scope.launch {
            val (db, repository) = withContext(Dispatchers.IO) {
                AppDatabase.getDatabase(app) to CaptureApp.from(app).repository
            }
            val latest = withContext(Dispatchers.IO) {
                repository.findById(s.capture.id)
            } ?: s.capture
            // 纯手动关联：只读已保存的 refundSourceBillId，不自动猜。
            val source = withContext(Dispatchers.IO) {
                latest.refundSourceBillId?.let { db.billDao().getBillById(it) }
            }
            withContext(Dispatchers.Main) {
                if (runtime.session !== s) return@withContext
                s.capture = latest
                s.refundSource = source
                s.renderSummary()
                if (source != null) {
                    views.amountText.animate().cancel()
                    views.amountText.scaleX = 1f
                    views.amountText.scaleY = 1f
                    views.amountText.animate()
                        .scaleX(1.05f)
                        .scaleY(1.05f)
                        .setDuration(150L)
                        .withEndAction {
                            views.amountText.animate()
                                .scaleX(1f)
                                .scaleY(1f)
                                .setDuration(180L)
                                .start()
                        }
                        .start()
                }
            }
        }
    }
}
