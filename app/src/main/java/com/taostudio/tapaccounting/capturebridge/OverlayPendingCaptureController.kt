package com.taostudio.tapaccounting.capturebridge

import android.content.Context
import android.graphics.Rect
import android.net.Uri
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.widget.SwitchCompat
import com.taostudio.tapaccounting.Prefs
import com.taostudio.tapaccounting.R
import com.taostudio.tapaccounting.capture.contract.LocalBillType
import com.taostudio.tapaccounting.capture.data.CaptureTypeRules
import com.taostudio.tapaccounting.capture.rules.DefaultAccountingRuleEngine
import com.taostudio.tapaccounting.data.local.AppDatabase
import com.taostudio.tapaccounting.data.local.entity.BillRuleProvenance
import com.taostudio.tapaccounting.logic.AccountingFormController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * 敲敲记账悬浮窗内的「待记无感联动控制器」：
 * - 未安装插件或无待记时：完全隐身（View.GONE），对普通用户 0 影响；
 * - 有待记时：自动将最新一笔带入记账悬浮窗，顶部用细上下文条展示待记笔数与当前一笔；
 * - 支持在同一个悬浮窗内切换「待记 / 新账」两种草稿，并展开多笔速清面板。
 *
 * 本类保留状态与模式切换；列表渲染、批量就绪条、拆单编辑面分别委托给
 * [OverlayPendingListRenderer] / [OverlayPendingBatchBarController] /
 * [OverlayPendingEditSheetController]，三者共享同一份可变待记列表。
 */
class OverlayPendingCaptureController(
    internal val ctx: Context,
    private val rootFloatingView: View,
    internal val formController: AccountingFormController,
    internal val onCloseOverlay: (isSaved: Boolean) -> Unit,
    internal val onPickerWindowVisibility: (hidden: Boolean) -> Unit = {},
) {
    internal val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val density = ctx.resources.displayMetrics.density
    internal fun dp(value: Int): Int = (value * density + 0.5f).toInt()

    internal val formBody: View? = rootFloatingView.findViewById(R.id.layout_form_body)
    internal val amountRow: View? = rootFloatingView.findViewById(R.id.layout_amount_row)
    internal val contextContainer: View? = rootFloatingView.findViewById(R.id.layout_capture_context)
    internal val capturePanel: LinearLayout? = rootFloatingView.findViewById(R.id.layout_capture_panel)
    internal val sourceDot: View? = rootFloatingView.findViewById(R.id.view_capture_source_dot)
    internal val tvCaptureCount: TextView? = rootFloatingView.findViewById(R.id.tv_capture_count)
    internal val tvCaptureSummary: TextView? = rootFloatingView.findViewById(R.id.tv_capture_summary)
    internal val btnModePending: TextView? = rootFloatingView.findViewById(R.id.btn_capture_mode_pending)
    internal val btnModeNew: TextView? = rootFloatingView.findViewById(R.id.btn_capture_mode_new)

    internal val splitToggleRow: View? = rootFloatingView.findViewById(R.id.layout_split_toggle_row)
    internal val switchSplitBill: SwitchCompat? = rootFloatingView.findViewById(R.id.switch_split_bill)
    internal val tvSplitHint: TextView? = rootFloatingView.findViewById(R.id.tv_split_hint)
    internal val btnSplitPreview: TextView? = rootFloatingView.findViewById(R.id.btn_split_preview)
    internal val tvCategory: TextView? = rootFloatingView.findViewById(R.id.tv_category)
    internal val tvCategorySourceBadge: View? = rootFloatingView.findViewById(R.id.tv_category_source_badge)
    internal val etRemark: EditText? = rootFloatingView.findViewById(R.id.et_remark)
    internal val etAmount: EditText? = rootFloatingView.findViewById(R.id.et_amount)
    internal val btnSave: TextView? = rootFloatingView.findViewById(R.id.btn_save)
    internal val tvSaveDisabledHint: TextView? = rootFloatingView.findViewById(R.id.tv_save_disabled_hint)

    internal var isSplitMode: Boolean = false
    /** 当前待记是普通收入时，底部开关表达「关联退款（可选）」而不是拆分。 */
    internal var isIncomeRefundToggle: Boolean = false
    internal var previousCategoryText: String? = null
    internal val splitItemIds = mutableSetOf<String>()

    internal var mode: OverlayPendingMode = OverlayPendingMode.NEW_BILL
    internal var pendingItems: MutableList<CapturePluginClient.PendingCaptureItem> = mutableListOf()
    internal var currentIndex: Int = 0
    internal var isBatchDrawerOpen: Boolean = false
    internal var isBusy: Boolean = false
    internal val noteSyncJobs = mutableMapOf<String, Job>()
    /** 正在请求 AI 分类的 captureId，防止反复开关备注栏重复调用。 */
    internal val classifyingCaptureIds = mutableSetOf<String>()
    internal val batchRowViews = mutableMapOf<String, View>()
    internal val batchCategoryChips = mutableMapOf<String, TextView>()
    internal var batchCommitButton: TextView? = null
    internal var batchSubHint: TextView? = null
    private var imeWasVisible = false
    /** 新账模式（无 captureId）写完备注后的自动分类任务。 */
    private var newBillClassifyJob: Job? = null
    /** 上一次正在分类/已分类的 (billType, note)，相同输入不重复请求。 */
    private var lastNewBillClassifyKey: Pair<Int, String>? = null

    /** 待记模式草稿（切到新账/批量面板时暂存）。 */
    internal var pendingDraft: AccountingFormController.DraftSnapshot? = null
    internal var pendingDraftItemId: String? = null
    internal var hasPendingDraft: Boolean = false
    /** 新账模式草稿（切回待记时暂存）。 */
    private var newBillDraft: AccountingFormController.DraftSnapshot? = null

    internal val listRenderer = OverlayPendingListRenderer(this)
    internal val batchBar = OverlayPendingBatchBarController(this)
    internal val editSheet = OverlayPendingEditSheetController(this)

    init {
        tvCaptureCount?.setOnClickListener { openBatchPanelFromBar() }
        btnModePending?.setOnClickListener { switchToPendingMode() }
        btnModeNew?.setOnClickListener { switchToNewBillMode() }
        formController.setOnRemarkChangedListener { note -> onSingleRemarkChanged(note) }
        formController.onImeClosed = { onRemarkImeClosed() }
        formController.setOnCategoryChangedListener { categoryName -> onSingleCategoryChanged(categoryName) }

        switchSplitBill?.setOnCheckedChangeListener { _, isChecked ->
            if (isIncomeRefundToggle) {
                editSheet.onRefundToggleChanged(isChecked)
            } else {
                editSheet.onSplitToggleChanged(isChecked)
            }
        }
        btnSplitPreview?.setOnClickListener {
            editSheet.triggerSplitPreview()
        }
        // 拆分模式下用原生点击钩子接管保存键/分类行：不吞 ACTION_UP，保留涟漪与 performClick。
        formController.onSaveClickIntercept = {
            if (isSplitMode) {
                editSheet.triggerSplitPreview()
                true
            } else {
                false
            }
        }
        formController.onCategoryClickIntercept = {
            if (isSplitMode) {
                editSheet.onCategoryClickedWhileSplit()
                true
            } else {
                false
            }
        }
        // 拆分模式下保存键可用性由备注决定；updateSaveButtonState() 经此钩子交给拆分守卫接管。
        formController.splitSaveGuardHandler = {
            if (isSplitMode) {
                editSheet.updateSplitSaveGuard()
                true
            } else {
                false
            }
        }

        etRemark?.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) autoClassifyOnRemarkDone()
        }
        installImeHideWatcher()
        listRenderer.renderContextBar()
    }

    /**
     * 当悬浮窗打开时调用。
     * @param hasExplicitPrefill 调用方已经传了特定 prefill（比如从插件点“悬浮窗细改”跳过来），此时不再重复拉取覆盖。
     * @param startInBatchMode 是否直接展开多笔批量速清面板。
     */
    fun loadIfNeeded(hasExplicitPrefill: Boolean, startInBatchMode: Boolean = false, splitRequested: Boolean = false) {
        if (hasExplicitPrefill) {
            if (splitRequested && switchSplitBill != null) {
                val cid = formController.currentCaptureId()
                if (cid != null) splitItemIds.add(cid)
                if (currentItem()?.id == cid) {
                    splitToggleRow?.visibility = View.VISIBLE
                    switchSplitBill.isChecked = true
                } else if (cid != null && CapturePluginClient.isPluginInstalled(ctx)) {
                    // 显式 prefill 时 pendingItems 为空：先把该待记项挂上，再勾选拆分，
                    // 否则 isSplitMode 会在没有 currentItem 的情况下被置 true，保存键失效。
                    scope.launch {
                        val items = CapturePluginClient.listPendingCaptures(ctx, limit = 30)
                        val idx = items.indexOfFirst { it.id == cid }
                        if (idx >= 0) {
                            pendingItems = items.toMutableList()
                            currentIndex = idx
                            splitToggleRow?.visibility = View.VISIBLE
                            switchSplitBill.isChecked = true
                        } else {
                            splitItemIds.remove(cid)
                        }
                    }
                } else if (cid != null) {
                    splitItemIds.remove(cid)
                }
            }
            return
        }
        if (!CapturePluginClient.isPluginInstalled(ctx)) return

        scope.launch {
            val items = CapturePluginClient.listPendingCaptures(ctx, limit = 30)
            if (items.isEmpty()) {
                pendingItems.clear()
                clearPendingContext()
                return@launch
            }
            pendingItems = items.toMutableList()
            currentIndex = 0
            mode = OverlayPendingMode.PENDING
            hasPendingDraft = false
            pendingDraft = null
            pendingDraftItemId = null
            if (startInBatchMode && pendingItems.size > 1) {
                listRenderer.showContextBarAnimated()
                batchBar.openBatchDrawer()
            } else {
                applyItemToSingleForm(0)
            }
            applyAiEntriesForMode()
        }
    }

    fun destroy() {
        formController.setOnRemarkChangedListener(null)
        formController.onImeClosed = null
        formController.setOnCategoryChangedListener(null)
        formController.onSaveClickIntercept = null
        formController.onCategoryClickIntercept = null
        formController.splitSaveGuardHandler = null
        noteSyncJobs.values.forEach { it.cancel() }
        classifyingCaptureIds.clear()
        newBillClassifyJob?.cancel()
        newBillClassifyJob = null
        scope.cancel()
    }

    internal fun applyItemToSingleForm(index: Int) {
        if (pendingItems.isEmpty()) {
            clearPendingContext()
            return
        }
        formController.hideAmountKeypad()
        currentIndex = index.coerceIn(0, pendingItems.lastIndex)
        isBatchDrawerOpen = false
        mode = OverlayPendingMode.PENDING
        pendingDraft = null
        pendingDraftItemId = null
        hasPendingDraft = true
        hideBatchPanel()
        setSingleFormVisible(true)
        listRenderer.showContextBarAnimated()

        val item = pendingItems[currentIndex]
        val prefill = CapturePluginClient.toPrefillJson(item)
        formController.clearRefundSource()
        formController.updateCaptureContext(item.id, UUID.randomUUID().toString())
        formController.fillDataToUi(prefill, showToast = false, forceMultiMode = false)

        val isRefund = isRefundItem(item)
        val isTransfer = isTransferItem(item)
        val isIncome = item.billType == LocalBillType.TYPE_INCOME
        val canSplit = !isRefund && !isTransfer &&
            (item.billType == LocalBillType.TYPE_EXPENSE || isIncome)
        if (canSplit) {
            splitToggleRow?.visibility = View.VISIBLE
            isIncomeRefundToggle = isIncome
            if (isIncome) {
                switchSplitBill?.text = "关联退款（可选）"
                tvSplitHint?.text = "选一笔原支出账单"
                btnSplitPreview?.visibility = View.GONE
                switchSplitBill?.isChecked = false
                if (isSplitMode) editSheet.onSplitToggleChanged(false)
            } else {
                switchSplitBill?.text = "拆分记账"
                tvSplitHint?.text = "按备注拆为多条明细"
                val isSplit = item.id in splitItemIds
                switchSplitBill?.isChecked = isSplit
                if (isSplit) {
                    editSheet.onSplitToggleChanged(true)
                }
            }
        } else {
            isIncomeRefundToggle = false
            splitToggleRow?.visibility = View.GONE
            switchSplitBill?.isChecked = false
            if (isSplitMode) {
                editSheet.onSplitToggleChanged(false)
            }
        }
        listRenderer.renderContextBar()
    }

    /** 待记全部处理完后收起上下文条，回到普通新账。 */
    internal fun clearPendingContext() {
        isBatchDrawerOpen = false
        mode = OverlayPendingMode.NEW_BILL
        hasPendingDraft = false
        pendingDraft = null
        pendingDraftItemId = null
        currentIndex = 0
        noteSyncJobs.values.forEach { it.cancel() }
        noteSyncJobs.clear()
        newBillClassifyJob?.cancel()
        newBillClassifyJob = null
        lastNewBillClassifyKey = null
        isIncomeRefundToggle = false
        switchSplitBill?.text = "拆分记账"
        splitToggleRow?.visibility = View.GONE
        formController.clearRefundSource()
        if (isSplitMode) {
            editSheet.onSplitToggleChanged(false)
            switchSplitBill?.isChecked = false
        }
        contextContainer?.visibility = View.GONE
        hideBatchPanel()
        setSingleFormVisible(true)
        formController.updateCaptureContext(null, null)
        formController.restoreDraft(newBillDraft)
        applyAiEntriesForMode()
        listRenderer.renderContextBar()
    }

    internal fun setSingleFormVisible(visible: Boolean) {
        val v = if (visible) View.VISIBLE else View.GONE
        amountRow?.visibility = v
        formBody?.visibility = v
    }

    internal fun currentItem(): CapturePluginClient.PendingCaptureItem? {
        if (pendingItems.isEmpty()) return null
        currentIndex = currentIndex.coerceIn(0, pendingItems.lastIndex)
        return pendingItems[currentIndex]
    }

    internal fun isRefundItem(item: CapturePluginClient.PendingCaptureItem): Boolean =
        CaptureTypeRules.isRefundLike(item.subType, item.needsRefundLink)

    internal fun isTransferItem(item: CapturePluginClient.PendingCaptureItem): Boolean =
        CaptureTypeRules.isTransferLike(item.billType, item.subType)

    internal fun isTransferBatchReadyItem(item: CapturePluginClient.PendingCaptureItem): Boolean =
        batchBar.isTransferBatchReadyItem(item)

    /** 悬浮窗批量就绪（与待记页 [com.taostudio.tapaccounting.capture.ui.PendingImportPlanner] 同一口径）。 */
    internal fun isBatchReadyItem(item: CapturePluginClient.PendingCaptureItem): Boolean =
        batchBar.isBatchReadyItem(item)

    internal fun renderContextBar() = listRenderer.renderContextBar()

    internal fun renderBatchDrawer() = listRenderer.renderBatchDrawer()

    internal fun styleBatchCategoryChip(tv: TextView, cat: String?, source: String?) =
        listRenderer.styleBatchCategoryChip(tv, cat, source)

    internal fun snapshotPendingDraftIfNeeded() {
        if (mode != OverlayPendingMode.PENDING || !hasPendingDraft) return
        val item = currentItem() ?: return
        if (pendingDraftItemId != null && pendingDraftItemId != item.id) {
            pendingDraft = null
            pendingDraftItemId = null
            hasPendingDraft = false
        }
        if (hasPendingDraft && pendingDraft == null) {
            pendingDraft = formController.snapshotDraft()
            pendingDraftItemId = item.id
        }
    }

    /** 待记模式不需要整张账单的智能识别；只保留图片/截图的识图拆单入口。 */
    private fun applyAiEntriesForMode() {
        val pending = mode == OverlayPendingMode.PENDING
        formController.btnAiIcon.visibility = if (pending) View.GONE else View.VISIBLE
        formController.btnVoice.visibility = when {
            pending -> View.GONE
            Prefs.isShowAiVoice(ctx) -> View.VISIBLE
            else -> View.GONE
        }
        formController.layoutAiTextEntry.visibility = if (pending) View.GONE else View.VISIBLE
    }

    internal fun switchToNewBillMode() {
        if (isBusy || mode == OverlayPendingMode.NEW_BILL) return
        formController.hideAmountKeypad()
        snapshotPendingDraftIfNeeded()
        mode = OverlayPendingMode.NEW_BILL
        isBatchDrawerOpen = false
        isIncomeRefundToggle = false
        newBillClassifyJob?.cancel()
        newBillClassifyJob = null
        lastNewBillClassifyKey = null
        splitToggleRow?.visibility = View.GONE
        switchSplitBill?.text = "拆分记账"
        if (isSplitMode) {
            editSheet.onSplitToggleChanged(false)
            switchSplitBill?.isChecked = false
        }
        hideBatchPanel()
        setSingleFormVisible(true)
        formController.updateCaptureContext(null, null)
        formController.restoreDraft(newBillDraft)
        listRenderer.renderContextBar()
        applyAiEntriesForMode()
        listRenderer.animateFormSwap()
    }

    private fun switchToPendingMode() {
        if (isBusy || mode == OverlayPendingMode.PENDING || pendingItems.isEmpty()) return
        formController.hideAmountKeypad()
        newBillDraft = formController.snapshotDraft()
        mode = OverlayPendingMode.PENDING
        isBatchDrawerOpen = false
        val current = currentItem()
        val isRefundItem = current != null &&
            (current.subType == LocalBillType.SUBTYPE_REFUND || current.needsRefundLink)
        val canSplit = current != null && !isRefundItem &&
            (current.billType == LocalBillType.TYPE_EXPENSE || current.billType == LocalBillType.TYPE_INCOME)
        if (canSplit) {
            splitToggleRow?.visibility = View.VISIBLE
            isIncomeRefundToggle = current?.billType == LocalBillType.TYPE_INCOME
            if (isIncomeRefundToggle) {
                switchSplitBill?.text = "关联退款（可选）"
                tvSplitHint?.text = "选一笔原支出账单"
                btnSplitPreview?.visibility = View.GONE
                switchSplitBill?.isChecked = false
            } else {
                switchSplitBill?.text = "拆分记账"
                tvSplitHint?.text = "按备注拆为多条明细"
                switchSplitBill?.isChecked = current?.id in splitItemIds
            }
        } else {
            isIncomeRefundToggle = false
            splitToggleRow?.visibility = View.GONE
        }
        hideBatchPanel()
        setSingleFormVisible(true)
        restorePendingDraftOrItem()
        listRenderer.renderContextBar()
        applyAiEntriesForMode()
        listRenderer.animateFormSwap()
    }

    private fun restorePendingDraftOrItem() {
        val item = currentItem() ?: run {
            clearPendingContext()
            return
        }
        val draft = pendingDraft
        if (draft != null && pendingDraftItemId == item.id) {
            formController.updateCaptureContext(item.id, UUID.randomUUID().toString())
            formController.restoreDraft(draft)
            pendingDraft = null
            pendingDraftItemId = null
            hasPendingDraft = true
            listRenderer.renderContextBar()
        } else {
            applyItemToSingleForm(currentIndex)
        }
    }

    /** 点“待记 N 笔”：任意模式下都打开速清面板，不关闭悬浮窗、不清空待记。 */
    private fun openBatchPanelFromBar() {
        if (isBusy || pendingItems.isEmpty()) return
        if (mode == OverlayPendingMode.NEW_BILL) {
            formController.hideAmountKeypad()
            newBillDraft = formController.snapshotDraft()
            mode = OverlayPendingMode.PENDING
            // 新账草稿先存着；这里直接进批量面板，不改写表单内容。
            hasPendingDraft = false
        }
        if (isBatchDrawerOpen) return
        batchBar.openBatchDrawer()
    }

    /** 从批量面板“细改/分类胶囊”进入单笔；当前笔优先恢复未提交草稿，避免清空。 */
    internal fun editItemFromBatch(index: Int) {
        val target = pendingItems.getOrNull(index) ?: return
        if (index == currentIndex && pendingDraftItemId == target.id && pendingDraft != null) {
            returnToSinglePendingForm()
        } else {
            applyItemToSingleForm(index)
        }
    }

    internal fun returnToSinglePendingForm() {
        if (pendingItems.isEmpty()) {
            clearPendingContext()
            return
        }
        formController.hideAmountKeypad()
        mode = OverlayPendingMode.PENDING
        isBatchDrawerOpen = false
        hideBatchPanel()
        setSingleFormVisible(true)
        restorePendingDraftOrItem()
        listRenderer.renderContextBar()
        listRenderer.animateFormSwap()
    }

    internal fun hideBatchPanel() {
        capturePanel?.removeAllViews()
        capturePanel?.visibility = View.GONE
    }

    internal fun commitAllPendingBills() = batchBar.commitAllPendingBills()

    internal fun updateBatchFooter() = batchBar.updateBatchFooter()

    internal fun ignoreItem(index: Int) = batchBar.ignoreItem(index)

    internal suspend fun classifyPendingItems(
        items: List<CapturePluginClient.PendingCaptureItem>,
        showToast: Boolean,
    ): Int = batchBar.classifyPendingItems(items, showToast)

    private fun onSingleRemarkChanged(note: String) {
        if (isBatchDrawerOpen) return
        if (mode == OverlayPendingMode.PENDING) {
            val item = currentItem() ?: return
            // 悬浮窗被外部 prefill 复用时，表单已不属于当前待记，不能把备注写回旧 capture。
            if (formController.currentCaptureId() != item.id) return
            if (isSplitMode) {
                editSheet.updateSplitSaveGuard()
            }
            scheduleSingleNoteSync(item, note)
            return
        }
        // 气泡态「悬浮窗修改」不会拉取待记列表，但表单仍绑定具体的 captureId。
        val cid = formController.currentCaptureId()?.takeIf { it.isNotBlank() } ?: return
        if (cid in splitItemIds) return
        scheduleExplicitNoteSync(cid, note)
    }

    /** 关闭输入法即触发一次自动分类，不用按回车。 */
    private fun onRemarkImeClosed() {
        if (isBatchDrawerOpen || isBusy) return
        autoClassifyOnRemarkDone()
    }

    /**
     * 备注输入结束后的统一分流：
     * - 普通新账（无 captureId）走本地规则 + 轻量 AI 的独立分支；
     * - 待记 / 气泡态显式 captureId 仍走原有链路。
     */
    private fun autoClassifyOnRemarkDone() {
        if (isBatchDrawerOpen || isBusy) return
        if (mode == OverlayPendingMode.NEW_BILL && formController.currentCaptureId().isNullOrBlank()) {
            autoClassifyNewBillRemark()
        } else {
            autoClassifySinglePending()
        }
    }

    private fun onSingleCategoryChanged(categoryName: String) {
        if (mode != OverlayPendingMode.PENDING) return
        val item = currentItem() ?: return
        if (formController.currentCaptureId() != item.id) return
        val cleanCat = categoryName.trim().takeIf { it.isNotEmpty() }
        item.categoryName = cleanCat
        item.categorySource = if (cleanCat != null) "MANUAL" else null
        item.categoryRuleId = null
        if (pendingDraft != null && pendingDraftItemId == item.id) {
            val draftCategory = pendingDraft?.categoryName.orEmpty()
            pendingDraft = pendingDraft?.copy(
                categoryName = cleanCat.orEmpty(),
                categorySource = if (cleanCat != null) "MANUAL" else null,
                categoryRuleId = null,
            )
        }
        scope.launch {
            CapturePluginClient.updateCaptureDraft(
                context = ctx,
                captureId = item.id,
                categoryName = cleanCat.orEmpty(),
                categorySource = if (cleanCat != null) "MANUAL" else null,
            )
            if (isBatchDrawerOpen) {
                renderBatchDrawer()
            }
        }
    }

    private fun scheduleSingleNoteSync(
        item: CapturePluginClient.PendingCaptureItem,
        note: String,
    ) {
        noteSyncJobs[item.id]?.cancel()
        noteSyncJobs[item.id] = scope.launch {
            delay(280L)
            val cleanNote = note.trim()
            val res = CapturePluginClient.updateCaptureDraft(ctx, item.id, note = cleanNote)
            if (!res.ok) return@launch
            item.note = cleanNote.takeIf { it.isNotEmpty() }
            val previousCategory = item.categoryName.orEmpty()
            val formCategory = formController.currentCategoryName()
            if (res.categoryName != item.categoryName || res.categorySource != item.categorySource) {
                item.categoryName = res.categoryName
                item.categorySource = res.categorySource
                item.categoryRuleId = res.categoryRuleId
                if (formCategory == previousCategory &&
                    mode == OverlayPendingMode.PENDING && !isBatchDrawerOpen &&
                    pendingItems.getOrNull(currentIndex)?.id == item.id
                ) {
                    formController.applyCategoryName(res.categoryName, res.categorySource, res.categoryRuleId)
                }
            }
            if (pendingDraft != null && pendingDraftItemId == item.id) {
                val draftCategory = pendingDraft?.categoryName.orEmpty()
                pendingDraft = pendingDraft?.copy(
                    remark = cleanNote,
                    categoryName = if (draftCategory == previousCategory) {
                        res.categoryName.orEmpty()
                    } else {
                        draftCategory
                    },
                    categorySource = if (draftCategory == previousCategory) {
                        res.categorySource
                    } else {
                        pendingDraft?.categorySource
                    },
                    categoryRuleId = if (draftCategory == previousCategory) {
                        res.categoryRuleId
                    } else {
                        pendingDraft?.categoryRuleId
                    },
                )
            }
        }
    }

    /** 气泡态「悬浮窗修改」：表单绑定 captureId 时的备注防抖同步。 */
    private fun scheduleExplicitNoteSync(cid: String, note: String) {
        noteSyncJobs[cid]?.cancel()
        noteSyncJobs[cid] = scope.launch {
            delay(280L)
            val cleanNote = note.trim()
            val previousCategory = formController.currentCategoryName()
            val res = CapturePluginClient.updateCaptureDraft(ctx, cid, note = cleanNote)
            if (!res.ok) return@launch
            val resolvedCategory = res.categoryName?.takeIf { it.isNotBlank() } ?: return@launch
            if (formController.currentCaptureId() != cid) return@launch
            if (etRemark?.text?.toString()?.trim().orEmpty() != cleanNote) return@launch
            // 用户在这 280ms 内手动改过分类，就不用规则结果覆盖。
            if (formController.currentCategoryName() == previousCategory) {
                formController.applyCategoryName(
                    resolvedCategory,
                    res.categorySource,
                    res.categoryRuleId,
                )
            }
        }
    }

    private fun installImeHideWatcher() {
        rootFloatingView.viewTreeObserver.addOnGlobalLayoutListener {
            val rect = Rect()
            rootFloatingView.getWindowVisibleDisplayFrame(rect)
            val height = rootFloatingView.rootView.height
            val visible = height > 0 && height - rect.bottom > dp(120)
            if (imeWasVisible && !visible) {
                (rootFloatingView.findFocus() as? EditText)?.clearFocus()
            }
            imeWasVisible = visible
        }
    }

    private fun autoClassifySinglePending() {
        if (isBatchDrawerOpen || isBusy) return
        // 退款模式不参与备注自动分类（避免被归成收入分类 / 覆盖「退款」）。
        if (formController.isRefundMode) return
        val isPending = mode == OverlayPendingMode.PENDING
        val item = if (isPending) currentItem() else null
        // ① 悬浮窗打开待记；② 气泡态转悬浮窗修改（表单绑定 captureId）。
        val cid = (if (isPending) item?.id else formController.currentCaptureId())
            ?.takeIf { it.isNotBlank() } ?: return
        if (cid in splitItemIds) return
        if (cid in classifyingCaptureIds) return
        // 表单已被其它账单接管，不处理旧的 cid。
        formController.currentCaptureId()?.let { bound ->
            if (bound != cid) return
        }
        // 用输入框里的最新备注，而不是等 debounce 落库后的旧 note。
        val note = etRemark?.text?.toString()?.trim().orEmpty()
        if (note.isBlank()) return
        if (isPending) {
            val current = item ?: return
            // 空分类 / “其他” / 之前由规则或 AI 自动填的分类允许按新备注重新分类；
            // 用户手动锁定的分类不覆盖。
            if (!canAutoFillCategory(current.categoryName, current.categorySource)) return
            if (isTransferItem(current) || isRefundItem(current)) return
            current.note = note
        } else {
            if (!canAutoFillCategory(formController.currentCategoryName(), formController.currentCategorySource)) return
            // 转账 / 还款不参与分类（spinner: 0 支出 1 收入 2 转账 3 还款）。
            if (formController.spType.selectedItemPosition >= 2) return
        }
        // 取消还在 debounce 中的同步，避免它把旧结果写回来。
        noteSyncJobs[cid]?.cancel()
        noteSyncJobs.remove(cid)
        classifyingCaptureIds.add(cid)
        scope.launch {
            try {
                // 先让本地规则匹配，命中就直接回填，不再浪费 AI 调用。
                val local = CapturePluginClient.updateCaptureDraft(ctx, cid, note = note)
                val localCategory = local.categoryName?.takeIf { it.isNotBlank() }
                if (localCategory != null) {
                    applyResolvedCategory(cid, note, localCategory, local.categorySource, local.categoryRuleId)
                    return@launch
                }
                if (isPending) {
                    val current = pendingItems.firstOrNull { it.id == cid } ?: return@launch
                    val updatedCount = classifyPendingItems(listOf(current), showToast = false)
                    if (updatedCount <= 0) return@launch
                    val updated = pendingItems.firstOrNull { it.id == cid } ?: return@launch
                    applyResolvedCategory(
                        cid,
                        note,
                        updated.categoryName,
                        updated.categorySource,
                        updated.categoryRuleId,
                    )
                } else {
                    classifyExplicitCapture(cid, note)
                }
            } finally {
                classifyingCaptureIds.remove(cid)
            }
        }
    }

    /**
     * 普通新账（NEW_BILL，未绑定 captureId）写完备注后的自动分类：
     * 1. 先在 IO 线程查本地 [DefaultAccountingRuleEngine] 规则，命中立即回填，0 AI 成本；
     * 2. 本地未命中且配置了 AI Key 时，只把 note/billType 交给
     *    [CaptureImportService.classifyNotes]（临时 captureId 不会被读/写 DB）。
     *
     * 用户手动锁定过非“其他”分类时不覆盖；相同 (billType, note) 只请求一次。
     */
    private fun autoClassifyNewBillRemark() {
        if (isBatchDrawerOpen || isBusy) return
        if (formController.isRefundMode) return
        if (mode != OverlayPendingMode.NEW_BILL) return
        if (!formController.currentCaptureId().isNullOrBlank()) return
        // 转账 / 还款不参与分类（spinner: 0 支出 1 收入 2 转账 3 还款）。
        val typePosition = formController.spType.selectedItemPosition
        if (typePosition >= 2) return
        val note = etRemark?.text?.toString()?.trim().orEmpty()
        if (note.isEmpty()) return
        if (!canAutoFillCategory(formController.currentCategoryName(), formController.currentCategorySource)) return

        val billType = if (typePosition == 1) LocalBillType.TYPE_INCOME else LocalBillType.TYPE_EXPENSE
        val key = billType to note
        if (key == lastNewBillClassifyKey) return

        // 新请求开始前取消旧请求，避免旧备注的 AI 结果回填到新备注。
        newBillClassifyJob?.cancel()
        lastNewBillClassifyKey = key
        newBillClassifyJob = scope.launch {
            try {
                val rules = withContext(Dispatchers.IO) {
                    AppDatabase.getDatabase(ctx).accountingRuleDao().listEnabled()
                }
                val typedRules = rules.filter { rule ->
                    rule.enabled &&
                        !rule.targetCategory.isNullOrBlank() &&
                        (rule.targetType == null || rule.targetType == billType)
                }
                val localMatch = DefaultAccountingRuleEngine.matchAiBillWithRules(typedRules, note, note)
                    ?: DefaultAccountingRuleEngine.matchNoteWithRules(typedRules, note)
                val localCategory = localMatch?.categoryName?.takeIf { it.isNotBlank() }
                if (localCategory != null) {
                    if (isNewBillRequestStillValid(note, typePosition, billType)) {
                        formController.applyCategoryName(
                            localCategory,
                            BillRuleProvenance.Source.RULE,
                            localMatch.ruleId,
                        )
                    }
                    return@launch
                }

                if (Prefs.getAiKey(ctx).isBlank()) return@launch
                val input = JSONArray().put(
                    JSONObject().apply {
                        put("captureId", "new_bill_${UUID.randomUUID()}")
                        putOpt("note", note)
                        putOpt("billType", billType)
                    },
                )
                val res = withContext(Dispatchers.IO) {
                    CaptureImportService.classifyNotes(ctx, input)
                }
                if (!res.optBoolean("ok", false)) {
                    if (lastNewBillClassifyKey == key) lastNewBillClassifyKey = null
                    return@launch
                }
                val category = res.optJSONArray("drafts")
                    ?.optJSONObject(0)
                    ?.optString("categoryName", "")
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?: return@launch
                if (isNewBillRequestStillValid(note, typePosition, billType)) {
                    formController.applyCategoryName(category, BillRuleProvenance.Source.AI, null)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Throwable) {
                // 失败允许下次收起键盘或重新聚焦后重试，不永久锁死同一备注。
                if (lastNewBillClassifyKey == key) lastNewBillClassifyKey = null
            }
        }
    }

    /** AI/规则返回前再核一次：模式、captureId、备注、类型、用户手选状态都没变。 */
    private fun isNewBillRequestStillValid(note: String, typePosition: Int, billType: Int): Boolean {
        if (mode != OverlayPendingMode.NEW_BILL) return false
        if (!formController.currentCaptureId().isNullOrBlank()) return false
        if (formController.spType.selectedItemPosition != typePosition) return false
        val currentBillType = if (typePosition == 1) LocalBillType.TYPE_INCOME else LocalBillType.TYPE_EXPENSE
        if (currentBillType != billType) return false
        if (etRemark?.text?.toString()?.trim().orEmpty() != note) return false
        return canAutoFillCategory(formController.currentCategoryName(), formController.currentCategorySource)
    }

    /**
     * 当前分类能否被自动结果覆盖：空、叶子名为“其他/其它”，或之前就是规则/AI 自动填的。
     * 用户手动选过且不是“其他”的分类必须保留。
     */
    private fun canAutoFillCategory(categoryName: String?, source: String?): Boolean {
        val clean = categoryName?.trim().orEmpty()
        if (clean.isEmpty()) return true
        val leaf = clean.split(Regex("""\s*(?:-|/|>|›|→)\s*"""))
            .lastOrNull { it.isNotBlank() }
            ?.trim()
            .orEmpty()
        if (leaf == "其他" || leaf == "其它") return true
        return source == BillRuleProvenance.Source.RULE || source == BillRuleProvenance.Source.AI
    }

    /**
     * 显式 captureId（气泡态转悬浮窗修改）走轻量 AI 分类：
     * 只把 captureId/note/billType 交给 [CaptureImportService.classifyNotes]。
     */
    private suspend fun classifyExplicitCapture(cid: String, note: String): Boolean {
        if (Prefs.getAiKey(ctx).isBlank()) return false
        val billType = if (formController.spType.selectedItemPosition == 1) {
            LocalBillType.TYPE_INCOME
        } else {
            LocalBillType.TYPE_EXPENSE
        }
        val input = JSONArray().put(
            JSONObject().apply {
                put("captureId", cid)
                putOpt("note", note)
                putOpt("billType", billType)
            },
        )
        val res = withContext(Dispatchers.IO) {
            CaptureImportService.classifyNotes(ctx, input)
        }
        if (!res.optBoolean("ok", false)) return false
        val drafts = res.optJSONArray("drafts") ?: return false
        val draft = drafts.optJSONObject(0) ?: return false
        val category = draft.optString("categoryName", "").trim().takeIf { it.isNotEmpty() }
            ?: return false
        if (formController.currentCaptureId() != cid ||
            etRemark?.text?.toString()?.trim().orEmpty() != note ||
            !canAutoFillCategory(formController.currentCategoryName(), formController.currentCategorySource)
        ) {
            return false
        }
        CapturePluginClient.updateCaptureDraft(
            context = ctx,
            captureId = cid,
            note = note,
            categoryName = category,
            categorySource = "AI",
        )
        formController.applyCategoryName(category, "AI", null)
        return true
    }

    /** 把本地规则 / AI 得到的分类回填到待记条目和当前表单（备注未再变化才覆盖）。 */
    private fun applyResolvedCategory(
        cid: String,
        note: String,
        categoryName: String?,
        categorySource: String?,
        categoryRuleId: Long?,
    ) {
        val category = categoryName?.takeIf { it.isNotBlank() } ?: return
        if (mode == OverlayPendingMode.PENDING) {
            val current = pendingItems.firstOrNull { it.id == cid } ?: return
            val previousCategory = current.categoryName.orEmpty()
            current.note = note
            current.categoryName = category
            current.categorySource = categorySource
            current.categoryRuleId = categoryRuleId
            if (isBatchDrawerOpen) return
            if (formController.currentCaptureId() != cid) return
            if (etRemark?.text?.toString()?.trim().orEmpty() != note) return
            val formCategory = formController.currentCategoryName()
            if (formCategory.isNotBlank() && formCategory != previousCategory) return
            formController.applyCategoryName(category, categorySource, categoryRuleId)
            return
        }
        if (isBatchDrawerOpen) return
        if (formController.currentCaptureId() != cid) return
        if (etRemark?.text?.toString()?.trim().orEmpty() != note) return
        // 允许覆盖空分类/“其他”/之前自动填的分类，但不覆盖用户手动锁定的分类。
        if (!canAutoFillCategory(formController.currentCategoryName(), formController.currentCategorySource)) return
        formController.applyCategoryName(category, categorySource, categoryRuleId)
    }

    /** 当前悬浮窗是否处于待记模式（有待记数据时自动进入）。 */
    fun isPendingMode(): Boolean = mode == OverlayPendingMode.PENDING

    /** 图片拆单：选择图片，把当前待记拆成多条明细。 */
    fun startImageSplitFromPicker() = editSheet.startImageSplitFromPicker()

    /** 截图/选图统一入口：按图片识别明细，再走现有拆单确认面板。 */
    fun splitCurrentItemWithImage(uri: Uri) {
        splitCurrentItemWithImages(listOf(uri))
    }

    fun splitCurrentItemWithImages(uris: List<Uri>) = editSheet.splitCurrentItemWithImages(uris)

    data class ParsedSplitItem(
        var name: String,
        var amountCents: Long,
        var categoryName: String?,
        var inferred: Boolean = false,
    )

    companion object {
        /**
         * 批量就绪决议（纯函数，便于单测）：退款只有已关联（refundSourceBillId>0）
         * 才就绪；未关联退款不计入一键入账按钮计数，进 unlinkedRefunds 保留待记。
         * 与待记页 [PendingImportPlanner] 分桶口径一致。
         */
        internal fun isBatchReadyItemFor(
            categoryName: String?,
            isRefundItem: Boolean,
            refundSourceBillId: Long?,
        ): Boolean {
            if (isRefundItem) return (refundSourceBillId ?: 0L) > 0L
            return !categoryName.isNullOrBlank()
        }
    }
}
