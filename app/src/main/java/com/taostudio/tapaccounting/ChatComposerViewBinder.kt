package com.taostudio.tapaccounting

import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updateLayoutParams
import androidx.recyclerview.widget.DefaultItemAnimator
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.bumptech.glide.load.engine.DiskCacheStrategy
import com.taostudio.tapaccounting.ui.common.EdgeToEdgeInsets
import com.taostudio.tapaccounting.ui.dialog.OverlayDialogs
import kotlin.math.roundToInt

// ---------------------------------------------------------------------------
// 视图绑定 / 模式切换 / 空态 / 权限与功能开关 / 附件预览 chip
// 从 ChatActivity 原样搬出，仅把 private 成员改为同包 internal 访问。
// ---------------------------------------------------------------------------

internal fun ChatActivity.bindViews() {
    rvMessages = findViewById(R.id.rv_chat_messages)
    btnScrollToLatest = findViewById(R.id.btn_chat_scroll_to_latest)
    etInput = findViewById(R.id.et_chat_input)
    btnSend = findViewById(R.id.btn_chat_send)
    btnStop = findViewById(R.id.btn_chat_stop)
    btnMore = findViewById(R.id.btn_chat_more)
    btnChatMode = findViewById(R.id.btn_chat_mode)
    btnAttach = findViewById(R.id.btn_chat_attach)
    btnVoiceToggle = findViewById(R.id.btn_voice_toggle)
    btnVoiceHold = findViewById(R.id.btn_voice_hold)
    tvAiName = findViewById(R.id.tv_ai_name)
    tvAiModel = findViewById(R.id.tv_ai_model)
    ivAiAvatar = findViewById(R.id.iv_ai_avatar)
    ivChatBg = findViewById(R.id.iv_chat_bg)
    chatRoot = findViewById(R.id.chat_root)
    bottomBar = findViewById(R.id.layout_chat_bottom)
    drawerSessions = findViewById(R.id.drawer_chat_sessions)
    drawerContainer = findViewById(R.id.layout_session_drawer_container)
    applySessionDrawerAdaptiveWidth()
    etSessionSearch = findViewById(R.id.et_session_search)
    btnNewSession = findViewById(R.id.btn_new_session)
    btnReplyStyle = findViewById(R.id.btn_reply_style)
    btnChangeChatBg = findViewById(R.id.btn_change_chat_bg)
    btnClearCurrentSession = findViewById(R.id.btn_clear_current_session)
    rvSessionList = findViewById(R.id.rv_session_list)
    tvVoiceModelHint = findViewById(R.id.tv_voice_model_hint)
    layoutChatInputRow = findViewById(R.id.layout_chat_input_row)
    layoutPendingImages = findViewById(R.id.layout_pending_images)
    containerPendingImages = findViewById(R.id.container_pending_images)
    tvPendingImageCount = findViewById(R.id.tv_pending_image_count)
    btnClearPendingImages = findViewById(R.id.btn_clear_pending_images)
    layoutVoiceRecordOverlay = findViewById(R.id.layout_voice_record_overlay)
    viewVoiceRecordDot = findViewById(R.id.view_voice_record_dot)
    ivVoiceRecordState = findViewById(R.id.iv_voice_record_state)
    tvVoiceRecordTitle = findViewById(R.id.tv_voice_record_title)
    tvVoiceRecordSubtitle = findViewById(R.id.tv_voice_record_subtitle)
    tvVoiceRecordTimer = findViewById(R.id.tv_voice_record_timer)
    layoutVoiceSelectionBar = findViewById(R.id.layout_voice_selection_bar)
    tvVoiceSelectionCount = findViewById(R.id.tv_voice_selection_count)
    btnVoiceSelectionCancel = findViewById(R.id.btn_voice_selection_cancel)
    btnVoiceSelectionDelete = findViewById(R.id.btn_voice_selection_delete)
    layoutChatEmptyState = findViewById(R.id.layout_chat_empty_state)
    ivChatEmptyAvatar = findViewById(R.id.iv_chat_empty_avatar)
    tvChatEmptyTitle = findViewById(R.id.tv_chat_empty_title)
    btnChatEmptyPrompt1 = findViewById(R.id.btn_chat_empty_prompt_1)
    btnChatEmptyPrompt2 = findViewById(R.id.btn_chat_empty_prompt_2)
    btnChatEmptyPrompt3 = findViewById(R.id.btn_chat_empty_prompt_3)

    val promptViews = listOf(btnChatEmptyPrompt1, btnChatEmptyPrompt2, btnChatEmptyPrompt3)
    promptViews.forEach { chip ->
        chip.setOnClickListener {
            val prompt = chip.text?.toString()?.trim().orEmpty()
            if (prompt.isEmpty()) return@setOnClickListener
            if (isVoiceMode) {
                isVoiceMode = false
                voiceInputController.updateVoiceModeUi()
            }
            etInput.setText(prompt)
            etInput.setSelection(prompt.length)
            sendText()
        }
    }
}

internal fun ChatActivity.applySessionDrawerAdaptiveWidth() {
    val density = resources.displayMetrics.density
    val maxWidth = (328f * density).roundToInt()
    val screenWidth = resources.displayMetrics.widthPixels
    val sideGap = (48f * density).roundToInt()
    val targetWidth = minOf(maxWidth, screenWidth - sideGap).coerceAtLeast((272f * density).roundToInt())
    drawerContainer.updateLayoutParams<ViewGroup.LayoutParams> {
        width = targetWidth.coerceAtMost(screenWidth)
    }
}

internal fun ChatActivity.setupToolbar() {
    findViewById<ImageView>(R.id.btn_chat_back).setOnClickListener { finish() }
    btnMore.setOnClickListener { sessionController.showSessionPanel() }
    btnChatMode.setOnClickListener { toggleChatPageMode() }
    ivAiAvatar.setOnClickListener { mediaController.showEditAiProfileDialog() }
    findViewById<View>(R.id.layout_ai_name_click).setOnClickListener { mediaController.showEditAiProfileDialog() }
}

internal fun ChatActivity.toggleChatPageMode() {
    chatMode = if (chatMode == ChatActivity.MODE_CONVERSATION) ChatActivity.MODE_ACCOUNTING else ChatActivity.MODE_CONVERSATION
    Prefs.setChatPageMode(this, chatMode)
    applyChatMode()
    Utils.toast(
        this,
        getString(
            if (chatMode == ChatActivity.MODE_CONVERSATION) {
                R.string.chat_mode_switched_conversation
            } else {
                R.string.chat_mode_switched_accounting
            }
        )
    )
}

/**
 * 回复气泡上的模式 nudge 点击：
 * - 对话模式（检测到记账内容）→ 直接切到记账模式
 * - 记账模式（闲聊）→ 走原有的切换对话模式对话框（可在当前窗口继续或新开窗口）
 */
internal fun ChatActivity.onModeNudgeClick() {
    if (chatMode == ChatActivity.MODE_CONVERSATION) {
        toggleChatPageMode()
    } else {
        showSwitchConversationModeDialog()
    }
}

internal fun ChatActivity.showSwitchConversationModeDialog() {
    if (chatMode == ChatActivity.MODE_CONVERSATION) return
    val panel = layoutInflater.inflate(R.layout.dialog_book_delete_options, null)
    panel.findViewById<TextView>(R.id.tv_delete_book_title).text =
        getString(R.string.chat_switch_mode_dialog_title)
    panel.findViewById<TextView>(R.id.tv_delete_book_desc).visibility = View.GONE
    val optionsContainer = panel.findViewById<LinearLayout>(R.id.layout_delete_book_options)
    optionsContainer.removeAllViews()

    val dialog = androidx.appcompat.app.AlertDialog.Builder(
        android.view.ContextThemeWrapper(this, R.style.Theme_TapAccounting)
    )
        .setView(panel)
        .create()

    fun addOption(title: String, desc: String, onClick: () -> Unit) {
        val item = layoutInflater.inflate(R.layout.item_book_delete_option, optionsContainer, false)
        item.findViewById<TextView>(R.id.tv_delete_option_title).text = title
        item.findViewById<TextView>(R.id.tv_delete_option_desc).text = desc
        item.findViewById<TextView>(R.id.tv_delete_option_risk).visibility = View.GONE
        item.setOnClickListener {
            dialog.dismiss()
            onClick()
        }
        optionsContainer.addView(item)
    }

    panel.findViewById<View>(R.id.btn_delete_book_cancel).setOnClickListener { dialog.dismiss() }

    addOption(
        getString(R.string.chat_switch_mode_continue),
        getString(R.string.chat_switch_mode_continue_desc)
    ) {
        if (chatMode != ChatActivity.MODE_CONVERSATION) toggleChatPageMode()
    }
    addOption(
        getString(R.string.chat_switch_mode_new_session),
        getString(R.string.chat_switch_mode_new_session_desc)
    ) {
        if (chatMode != ChatActivity.MODE_CONVERSATION) toggleChatPageMode()
        sessionController.startNewConversation()
    }
    dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
    OverlayDialogs.showPageCenterDialog(
        dialog = dialog,
        ctx = this,
        widthRatio = 0.9f,
        cancelOnTouchOutside = true,
        useSolidPanelBackground = false
    )
}

internal fun ChatActivity.applyChatMode() {
    btnAttach.visibility = View.VISIBLE
    val isConv = chatMode == ChatActivity.MODE_CONVERSATION
    btnChatMode.text = getString(
        if (isConv) R.string.chat_mode_conversation else R.string.chat_mode_accounting
    )
    val chipTint = ContextCompat.getColor(
        this,
        if (isConv) R.color.text_primary else R.color.brand_primary
    )
    btnChatMode.setTextColor(chipTint)
    btnChatMode.setBackgroundResource(
        if (isConv) R.drawable.bg_dialog_action_item else R.drawable.bg_chat_mode_chip
    )
    ContextCompat.getDrawable(this, R.drawable.ic_swap_arrows)?.mutate()?.let { icon ->
        val size = (14f * resources.displayMetrics.density).roundToInt()
        icon.setBounds(0, 0, size, size)
        icon.setTint(chipTint)
        btnChatMode.setCompoundDrawables(null, null, icon, null)
        btnChatMode.compoundDrawablePadding = (4f * resources.displayMetrics.density).roundToInt()
    }
    etInput.hint = getString(
        if (isConv) {
            R.string.conversation_chat_input_hint
        } else {
            R.string.accounting_chat_input_hint
        }
    )
}

internal fun ChatActivity.updateEmptyState() {
    if (!isChatEmptyStateViewInitialized()) return
    val empty = displayMessages.isEmpty()
    layoutChatEmptyState.visibility = if (empty) View.VISIBLE else View.GONE
    if (empty) {
        val aiName = Prefs.getAiChatName(this).ifBlank { "小计" }
        tvChatEmptyTitle.text = "你好，我是$aiName"
        uiHelperController.loadAiAvatar(ivChatEmptyAvatar)
    }
}

internal fun ChatActivity.showBottomDialogWithInsets(dialog: AlertDialog) {
    uiHelperController.showPageBottomDialog(dialog)
    val content = dialog.findViewById<View>(androidx.appcompat.R.id.custom)
        ?: dialog.window?.decorView
        ?: return
    val extra = (10f * resources.displayMetrics.density).roundToInt()
    EdgeToEdgeInsets.applyBottomNavPadding(content, extraBottomPx = extra, includeIme = true)
}

internal fun ChatActivity.setupRecyclerView() {
    chatLayoutManager = LinearLayoutManager(this).apply {
        stackFromEnd = true
    }
    rvMessages.layoutManager = chatLayoutManager
    rvMessages.adapter = adapter
    adapter.registerAdapterDataObserver(object : RecyclerView.AdapterDataObserver() {
        override fun onChanged() = updateEmptyState()
        override fun onItemRangeInserted(positionStart: Int, itemCount: Int) = updateEmptyState()
        override fun onItemRangeRemoved(positionStart: Int, itemCount: Int) = updateEmptyState()
    })
    updateEmptyState()
    rvMessages.itemAnimator = DefaultItemAnimator().apply {
        supportsChangeAnimations = false
        addDuration = 180L
        removeDuration = 160L
    }
    rvMessages.addOnLayoutChangeListener { _, _, _, _, bottom, _, _, _, oldBottom ->
        if (bottom < oldBottom && !isInlineAmountEditing() && !voiceController.isVoiceSelectionMode()) {
            scrollToBottom(force = true)
        }
    }
    // 用户停留在底部时，流式增长应始终露出最新一行；上翻阅读历史时不硬拽。
    rvMessages.addOnScrollListener(object : RecyclerView.OnScrollListener() {
        override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
            userPinnedToBottom = computeUserPinnedToBottom()
            updateScrollToLatestButton()
        }
    })
    btnScrollToLatest.setOnClickListener {
        // 强制滚到底（用户主动操作，忽略 pinned 守卫）
        scrollToBottom(force = true)
    }
}

internal fun ChatActivity.computeUserPinnedToBottom(): Boolean {
    val lm = chatLayoutManager ?: return true
    if (displayMessages.isEmpty()) return true
    if (lm.findLastCompletelyVisibleItemPosition() == displayMessages.lastIndex) return true
    return !rvMessages.canScrollVertically(1)
}

internal fun ChatActivity.updateScrollToLatestButton() {
    if (!isScrollToLatestViewInitialized()) return
    val shouldShow = !isUserPinnedToBottom() && displayMessages.isNotEmpty()
    if (btnScrollToLatest.visibility == View.VISIBLE != shouldShow) {
        btnScrollToLatest.visibility = if (shouldShow) View.VISIBLE else View.GONE
    }
}

internal fun ChatActivity.setupInput() {
    btnSend.setOnClickListener { sendText() }
    btnStop.setOnClickListener { interruptAiResponse() }
    btnAttach.setOnClickListener { mediaController.showAttachmentMenu(pendingImages.size) }
    btnClearPendingImages.setOnClickListener {
        pendingImages.clear()
        updatePendingImagePreview()
    }
    etInput.setOnFocusChangeListener { _, hasFocus ->
        if (hasFocus) scrollToBottom(force = true)
    }
    etInput.setOnClickListener { scrollToBottom(force = true) }
    etInput.addTextChangedListener(object : android.text.TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
        override fun afterTextChanged(s: android.text.Editable?) {
            updateInputActionUi()
        }
    })
    updateInputActionUi()
    btnVoiceSelectionCancel.setOnClickListener { voiceController.exitVoiceSelectionMode() }
    btnVoiceSelectionDelete.setOnClickListener { voiceController.deleteSelectedVoiceMessages() }
}

internal fun ChatActivity.requestGalleryPermission() {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
        mediaController.pickImagesFromSystem(pendingImages.size)
        return
    }
    val permission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        android.Manifest.permission.READ_MEDIA_IMAGES
    } else {
        android.Manifest.permission.READ_EXTERNAL_STORAGE
    }
    if (checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED) {
        mediaController.pickImagesFromSystem(pendingImages.size)
    } else {
        requestPermissions(arrayOf(permission), ChatActivity.REQ_IMAGE_PERMISSION)
    }
}

internal fun ChatActivity.requestCameraPermission() {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
        mediaController.onCameraPermissionGranted()
        return
    }
    if (checkSelfPermission(android.Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
        mediaController.onCameraPermissionGranted()
    } else {
        requestPermissions(arrayOf(android.Manifest.permission.CAMERA), ChatActivity.REQ_CAMERA_PERMISSION)
    }
}

internal fun ChatActivity.ensureRecordPermission(): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
    val granted = checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
        PackageManager.PERMISSION_GRANTED
    if (!granted) {
        requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), 1001)
        Utils.toast(this, getString(R.string.mic_permission_required))
    }
    return granted
}

internal fun ChatActivity.ensureAiVoiceFeatureEnabled(): Boolean {
    if (Prefs.isShowAiVoice(this)) return true
    uiHelperController.showCustomConfirmDialog(
        title = getString(R.string.chat_voice_dialog_title),
        message = getString(R.string.chat_voice_dialog_message),
        confirmText = getString(R.string.chat_goto_settings),
        onConfirm = {
            startActivity(
                Intent(this, MainActivity::class.java)
                    .putExtra(MainActivity.EXTRA_OPEN_TAB_INDEX, 3)
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            )
        }
    )
    return false
}

internal fun ChatActivity.ensureAiImageFeatureEnabled(): Boolean {
    if (Prefs.isShowAiImage(this)) return true
    uiHelperController.showCustomConfirmDialog(
        title = getString(R.string.chat_image_dialog_title),
        message = getString(R.string.chat_image_dialog_message),
        confirmText = getString(R.string.chat_goto_settings),
        onConfirm = {
            startActivity(
                Intent(this, MainActivity::class.java)
                    .putExtra(MainActivity.EXTRA_OPEN_TAB_INDEX, 3)
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            )
        }
    )
    return false
}

internal fun ChatActivity.setupKeyboardInsets() {
    window.setSoftInputMode(
        WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
            WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN
    )
    val initialBottomPadding = bottomBar.paddingBottom
    ViewCompat.setOnApplyWindowInsetsListener(chatRoot) { _, insets ->
        val nav = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
        val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
        val imeVisible = ime.bottom > 0
        val extra = if (imeVisible) 0 else nav.bottom
        bottomBar.setPadding(
            bottomBar.paddingLeft,
            bottomBar.paddingTop,
            bottomBar.paddingRight,
            initialBottomPadding + extra
        )
        if (imeVisible && !isInlineAmountEditing()) ensureLastMessageVisible()
        insets
    }
    EdgeToEdgeInsets.applyTopStatusPadding(drawerContainer)
    EdgeToEdgeInsets.applyBottomNavPadding(drawerContainer, includeIme = true)
}

internal fun ChatActivity.updateConversationSubtitle() {
    val identity = Prefs.getAiChatIdentity(this).trim()
    if (identity.isNotBlank()) {
        tvAiModel.text = identity
        tvAiModel.visibility = View.VISIBLE
    } else {
        tvAiModel.visibility = View.GONE
    }
}

internal fun ChatActivity.onAttachmentReady(attachment: PendingImage) {
    if (ChatImageComposer.isAtLimit(pendingImages.size)) {
        Utils.toast(this, getString(R.string.toast_max_attachments, ChatImageComposer.MAX_PENDING_IMAGES))
        return
    }
    pendingImages.add(attachment)
    updatePendingImagePreview()
    updateInputActionUi()
}

internal fun ChatActivity.updatePendingImagePreview() {
    if (!isPendingImagesViewInitialized()) return

    containerPendingImages.removeAllViews()

    if (pendingImages.isEmpty()) {
        layoutPendingImages.visibility = View.GONE
        return
    }

    layoutPendingImages.visibility = View.VISIBLE
    tvPendingImageCount.text = getString(
        R.string.selected_attachment_count_fmt,
        pendingImages.size,
        ChatImageComposer.MAX_PENDING_IMAGES
    )

    val density = resources.displayMetrics.density
    val size = (68 * density).toInt()
    val margin = (4 * density).toInt()
    val removeBtnSize = (22 * density).toInt()

    pendingImages.forEachIndexed { index, attachment ->
        when {
            attachment.showsAsImageThumbnail ->
                addImagePreviewChip(index, attachment, size, margin, removeBtnSize)
            attachment.showsAsFileCard ->
                addFilePreviewChip(index, attachment, density, margin, removeBtnSize)
        }
    }
}

internal fun ChatActivity.addImagePreviewChip(
    index: Int,
    attachment: PendingImage,
    size: Int,
    margin: Int,
    removeBtnSize: Int
) {
    val frameLayout = FrameLayout(this).apply {
        background = ContextCompat.getDrawable(
            this@addImagePreviewChip,
            R.drawable.bg_chat_image_thumb
        )
        clipToOutline = true
        layoutParams = LinearLayout.LayoutParams(size, size).apply {
            setMargins(margin, 0, margin, 0)
        }
    }
    val imageView = ImageView(this).apply {
        layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        )
        scaleType = ImageView.ScaleType.CENTER_CROP
    }
    Glide.with(this)
        .load(attachment.uri)
        .diskCacheStrategy(DiskCacheStrategy.NONE)
        .skipMemoryCache(true)
        .centerCrop()
        .into(imageView)
    frameLayout.addView(imageView)
    frameLayout.addView(buildAttachmentRemoveButton(index, removeBtnSize))
    containerPendingImages.addView(frameLayout)
}

internal fun ChatActivity.addFilePreviewChip(
    index: Int,
    attachment: PendingImage,
    density: Float,
    margin: Int,
    removeBtnSize: Int
) {
    val chipWidth = (176 * density).toInt()
    val chipHeight = (56 * density).toInt()
    val frameLayout = FrameLayout(this).apply {
        layoutParams = LinearLayout.LayoutParams(chipWidth, chipHeight).apply {
            setMargins(margin, 0, margin, 0)
        }
    }
    val chip = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = ContextCompat.getDrawable(
            this@addFilePreviewChip,
            R.drawable.bg_chat_file_chip
        )
        layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        )
        setPadding((10 * density).toInt(), (8 * density).toInt(), (10 * density).toInt(), (8 * density).toInt())
    }
    val iconView = ImageView(this).apply {
        layoutParams = LinearLayout.LayoutParams((28 * density).toInt(), (28 * density).toInt())
        setImageResource(R.drawable.ic_chat_file)
        scaleType = ImageView.ScaleType.CENTER_INSIDE
    }
    val textColumn = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = (8 * density).toInt()
        }
    }
    val displayName = attachment.fileName.ifBlank { getString(R.string.chat_attach_pdf) }
    textColumn.addView(TextView(this).apply {
        text = displayName
        textSize = 12f
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.MIDDLE
        setTextColor(Color.parseColor("#1F2937"))
        setTypeface(typeface, android.graphics.Typeface.BOLD)
    })
    textColumn.addView(TextView(this).apply {
        text = ChatAttachmentHelper.fileTypeLabel(this@addFilePreviewChip, attachment.mime, displayName)
        textSize = 10f
        maxLines = 2
        setTextColor(Color.parseColor("#7B8798"))
    })
    chip.addView(iconView)
    chip.addView(textColumn)
    frameLayout.addView(chip)
    frameLayout.addView(buildAttachmentRemoveButton(index, removeBtnSize))
    containerPendingImages.addView(frameLayout)
}

internal fun ChatActivity.buildAttachmentRemoveButton(index: Int, removeBtnSize: Int): TextView {
    return TextView(this).apply {
        layoutParams = FrameLayout.LayoutParams(removeBtnSize, removeBtnSize).apply {
            gravity = Gravity.TOP or Gravity.END
        }
        text = "×"
        textSize = 12f
        setTextColor(Color.WHITE)
        gravity = Gravity.CENTER
        setBackgroundResource(R.drawable.bg_chat_attachment_remove)
        contentDescription = getString(R.string.remove_attachment_cd, index + 1)
        setOnClickListener { removePendingImage(index) }
    }
}

internal fun ChatActivity.removePendingImage(index: Int) {
    if (index in pendingImages.indices) {
        pendingImages.removeAt(index)
        updatePendingImagePreview()
        updateInputActionUi()
    }
}

internal fun ChatActivity.openImagePreview(item: ChatDisplayItem) {
    val imageUris = displayMessages
        .asSequence()
        .filter { it.msgType == ChatActivity.MSG_TYPE_USER_IMAGE && it.imageUri.isNotBlank() }
        .map { it.imageUri }
        .toList()
    if (imageUris.isEmpty()) return
    val index = imageUris.indexOf(item.imageUri).coerceAtLeast(0)
    val intent = Intent(this, ChatImagePreviewActivity::class.java).apply {
        putStringArrayListExtra(ChatImagePreviewActivity.EXTRA_IMAGE_URIS, ArrayList(imageUris))
        putExtra(ChatImagePreviewActivity.EXTRA_INDEX, index)
    }
    startActivity(intent)
    overridePendingTransition(android.R.anim.fade_in, 0)
}
