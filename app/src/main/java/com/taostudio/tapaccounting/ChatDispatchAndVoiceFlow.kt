package com.taostudio.tapaccounting

import android.view.View
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// ---------------------------------------------------------------------------
// 会话初始化 / 语音录制与转写 / 删除级联 / 发送与生成状态
// 从 ChatActivity 原样搬出，仅把 private 成员改为同包 internal 访问。
// ---------------------------------------------------------------------------

/** 删除级联里被视为“用户发起消息”的类型集合，与适配器及搜索的用户消息集合一致。 */
internal fun chatCascadeUserTypes(): List<Int> = listOf(
    ChatActivity.MSG_TYPE_USER_TEXT,
    ChatActivity.MSG_TYPE_USER_IMAGE,
    ChatActivity.MSG_TYPE_USER_VOICE,
    ChatActivity.MSG_TYPE_USER_FILE
)

/** 删除级联里被视为“助手回复消息”的类型集合。 */
internal fun chatCascadeAssistantTypes(): List<Int> = listOf(
    ChatActivity.MSG_TYPE_AI_TEXT,
    ChatActivity.MSG_TYPE_AI_BILL
)

internal fun isChatUserMessageType(msgType: Int): Boolean =
    msgType == ChatActivity.MSG_TYPE_USER_TEXT ||
        msgType == ChatActivity.MSG_TYPE_USER_IMAGE ||
        msgType == ChatActivity.MSG_TYPE_USER_VOICE ||
        msgType == ChatActivity.MSG_TYPE_USER_FILE

internal suspend fun ChatActivity.bootstrapConversationState() {
    currentBookName = BookAccountManager.normalizeBookName(currentBookName)
    db.chatMessageDao().migrateLegacyBookAndConversation(currentBookName, "legacy")

    val fromIntentConversation = intent?.getStringExtra(ChatActivity.EXTRA_CONVERSATION_ID).orEmpty().trim()
    if (fromIntentConversation.isNotEmpty()) {
        // Reject agent-prefixed conversation IDs — create a new accounting conversation.
        if (fromIntentConversation.startsWith("agent_")) {
            currentConversationId = newConversationId()
            return
        }
        currentConversationId = fromIntentConversation
        return
    }

    if (pendingScrollToMessageId > 0L) {
        val msg = db.chatMessageDao().getById(pendingScrollToMessageId)
        if (msg != null) {
            if (msg.bookName.isNotBlank()) currentBookName = msg.bookName
            if (msg.conversationId.isNotBlank()) {
                // Reject agent-prefixed conversation IDs
                if (msg.conversationId.startsWith("agent_")) {
                    currentConversationId = newConversationId()
                    return
                }
                currentConversationId = msg.conversationId
                return
            }
        }
    }

    val latest = db.chatMessageDao().getLatestAccountingConversationIdByBook(currentBookName).orEmpty()
    currentConversationId = if (latest.isNotBlank()) latest else newConversationId()
}

internal fun ChatActivity.setupFallbackVoiceUi() {
    btnVoiceToggle.setOnClickListener { voiceInputController.toggleVoiceMode() }
    btnVoiceHold.setOnTouchListener { _, event -> voiceInputController.handleVoiceButtonTouch(event) }
    voiceInputController.updateVoiceModeUi()
    refreshVoiceSupportHint()
}

internal fun ChatActivity.clearPendingLongPress() {
    pendingLongPressRunnable?.let { voiceHandler.removeCallbacks(it) }
    pendingLongPressRunnable = null
}

internal fun ChatActivity.onVoiceRecorded(tempFile: java.io.File, durationSec: Int) {
    lifecycleScope.launch {
        val copiedFile = withContext(Dispatchers.IO) {
            audioRecordController.copyVoiceFileToStorage(tempFile)
        }
        if (durationSec > maxVoiceRecordDurationSec || copiedFile.length() > maxVoiceRecordBytes) {
            runCatching { copiedFile.delete() }
            appendAiTextMessage(getString(R.string.voice_too_long), isLoading = false)
            return@launch
        }

        appendUserVoiceMessage(copiedFile, durationSec, "")
        val audioPath = copiedFile.absolutePath
        val directAudioInput = currentChatModelSupportsDirectAudioInput()
        Logger.d(
            this@onVoiceRecorded,
            "ChatVoiceRoute",
            "directAudio=$directAudioInput, provider=${Prefs.getAiProvider(this@onVoiceRecorded)}, model=${AiModelSlots.resolveChatModel(this@onVoiceRecorded)}"
        )
        if (directAudioInput) {
            callAiAccountingWithVoice(copiedFile)
            return@launch
        }

        transcribingPaths.add(audioPath)
        refreshVoiceMessageUi(audioPath)

        val transcript = withContext(Dispatchers.IO) {
            transcribeVoiceToTextWithFallback(copiedFile)
        }.trim()

        transcribingPaths.remove(audioPath)
        refreshVoiceMessageUi(audioPath)

        when {
            transcript == "API_KEY_NOT_SETUP" -> {
                appendAiTextMessage(getString(R.string.api_key_required_cloud_asr), isLoading = false)
                return@launch
            }
            transcript == "MODEL_DOWNLOADING" -> {
                appendAiTextMessage(getString(R.string.asr_model_downloading), isLoading = false)
                return@launch
            }
            transcript == "WHISPER_NOT_SETUP" -> {
                appendAiTextMessage(getString(R.string.asr_model_needed_for_local), isLoading = false)
                return@launch
            }
            transcript.isBlank() -> {
                appendAiTextMessage(getString(R.string.voice_not_clear), isLoading = false)
                return@launch
            }
        }

        voiceController.updateVoiceTranscriptByPath(audioPath, transcript, revealTranscript = false)
        callAiAccounting(
            userText = transcript,
            appendUserBubble = false,
            forceTextReply = true
        )
    }
}

internal fun ChatActivity.refreshVoiceMessageUi(audioPath: String) {
    val idx = displayMessages.indexOfFirst { it.voice?.audioPath == audioPath }
    if (idx >= 0) {
        adapter.notifyItemChanged(idx)
        scrollToBottom()
    }
}

internal fun ChatActivity.currentChatModelSupportsDirectAudioInput(): Boolean {
    return AiModelCapabilities.supportsDirectAudioInput(this)
}

internal suspend fun ChatActivity.transcribeVoiceToTextWithFallback(audioFile: java.io.File): String {
    fun normalize(raw: String?): String {
        val text = raw.orEmpty().trim()
        return if (
            text.isBlank() ||
            text == "WHISPER_NOT_SETUP" ||
            text == "MODEL_DOWNLOADING"
        ) "" else text
    }
    val asrMode = Prefs.getAsrMode(this)
    return if (asrMode == Prefs.ASR_MODE_WHISPER) {
        normalize(LocalAsrService.speechToText(this@transcribeVoiceToTextWithFallback, audioFile))
    } else {
        normalize(AIService.speechToText(this@transcribeVoiceToTextWithFallback, audioFile))
    }
}

internal fun ChatActivity.ensureModelAudioSupportProbed() {
    val model = AiModelSlots.resolveChatModel(this)
    if (AiModelCapabilities.supportsDirectAudioInput(this, model) ||
        Prefs.getAiChatModelAudioSupport(this, model) != null ||
        audioSupportProbeJob?.isActive == true
    ) {
        refreshVoiceSupportHint()
        return
    }
    audioSupportProbeJob = lifecycleScope.launch {
        val support = withContext(Dispatchers.IO) {
            AIService.probeDirectAudioInputSupport(this@ensureModelAudioSupportProbed)
        }
        Prefs.setAiChatModelAudioSupport(this@ensureModelAudioSupportProbed, model, support)
        refreshVoiceSupportHint()
    }
}

internal fun ChatActivity.refreshVoiceSupportHint() {
    tvVoiceModelHint.visibility = View.GONE
    val lp = layoutChatInputRow.layoutParams as? android.view.ViewGroup.MarginLayoutParams ?: return
    if (lp.topMargin != 0) {
        lp.topMargin = 0
        layoutChatInputRow.layoutParams = lp
    }
}

internal fun ChatActivity.sendText() {
    val text = etInput.text?.toString().orEmpty().trim()
    val images = pendingImages.toList()

    if (text.isEmpty() && images.isEmpty()) {
        messagePipeline.sendText()  // Pipeline handles the empty-toast
        return
    }

    if (images.isEmpty()) {
        messagePipeline.sendText()
        return
    }

    etInput.setText("")
    pendingImages.clear()
    updatePendingImagePreview()
    dispatchToAccounting(text, images)
}

/**
 * Route [text] + [images] to the accounting pipeline.
 */
internal fun ChatActivity.dispatchToAccounting(text: String, attachments: List<PendingImage>) {
    val mergedText = text.trim()
    val binaryAttachments = attachments.filter { it.hasApiPayload }
    val (imageAttachments, fileAttachments) = ChatAttachmentHelper.groupAttachmentsForDisplay(binaryAttachments)

    if (binaryAttachments.isEmpty()) {
        if (mergedText.isNotBlank()) {
            messagePipeline.callAiAccounting(mergedText)
        }
        return
    }

    val useNaturalLanguage = Prefs.isImageAccountingNaturalLanguage(this)
    val apiAttachments = ChatAttachmentHelper.flattenForApiPayload(binaryAttachments)
    val apiSupplement = buildString {
        if (fileAttachments.isNotEmpty()) {
            append(ChatAttachmentHelper.PDF_PAYLOAD_MARKER)
            append('\n')
        }
        append(mergedText)
    }.trim()
    val payload = ChatImageComposer.encodeMultiImagePayload(apiAttachments, apiSupplement, useNaturalLanguage)
    imageAttachments.forEach { attachment ->
        appendUserMessage(
            "",
            ChatActivity.MSG_TYPE_USER_IMAGE,
            attachment.uri?.toString().orEmpty()
        )
    }
    fileAttachments.forEach { attachment ->
        appendUserMessage(
            ChatAttachmentHelper.encodeFileMessageContent(
                attachment.mime,
                attachment.fileName.ifBlank { getString(R.string.chat_attach_pdf) }
            ),
            ChatActivity.MSG_TYPE_USER_FILE,
            attachment.uri?.toString().orEmpty()
        )
    }
    if (mergedText.isNotBlank()) {
        appendUserMessage(mergedText, ChatActivity.MSG_TYPE_USER_TEXT)
    }
    val loadingText = when {
        fileAttachments.isNotEmpty() && imageAttachments.isEmpty() ->
            getString(R.string.chat_analyzing_pdf)
        binaryAttachments.size > 1 -> getString(R.string.chat_analyzing_attachments_fmt, binaryAttachments.size)
        else -> ""
    }
    messagePipeline.callAiAccounting(
        userText = payload,
        appendUserBubble = false,
        loadingInitialText = loadingText
    )
}

internal fun ChatActivity.callAiAccounting(
    userText: String,
    appendUserBubble: Boolean = true,
    forceTextReply: Boolean = false,
    loadingIdxOverride: String? = null,
    loadingBootstrapText: String = "",
    loadingInitialText: String = ""
) {
    messagePipeline.callAiAccounting(
        userText = userText,
        appendUserBubble = appendUserBubble,
        forceTextReply = forceTextReply,
        loadingIdxOverride = loadingIdxOverride,
        loadingBootstrapText = loadingBootstrapText,
        loadingInitialText = loadingInitialText
    )
}

internal fun ChatActivity.callAiAccountingWithVoice(audioFile: java.io.File) {
    messagePipeline.callAiAccountingWithVoice(audioFile)
}

internal fun ChatActivity.interruptAiResponse() {
    messagePipeline.cancelCurrentRequest()
    updateComposerGenerationState()
}

internal fun ChatActivity.isAiGenerating(): Boolean =
    displayMessages.any { it.isLoading && it.msgType == ChatActivity.MSG_TYPE_AI_TEXT }

internal fun ChatActivity.updateComposerGenerationState() {
    if (!isComposerGenerationViewInitialized()) return
    updateInputActionUi()
}

internal fun ChatActivity.ensureLastMessageVisible(force: Boolean = false) {
    scrollToBottom(force)
}

internal fun ChatActivity.requestDeleteFromLongPressMenu(item: ChatDisplayItem) {
    uiHelperController.showCustomConfirmDialog(
        getString(R.string.confirm_delete),
        "删除后可在回收站恢复，是否继续？\n删除聊天记录不会删除附带账单。",
        getString(R.string.delete),
        true
    ) {
        voiceController.deleteVoiceMessages(listOf(item))
    }
}

internal suspend fun ChatActivity.findDependentAssistantMessageIds(ids: List<Long>): List<Long> {
    if (ids.isEmpty()) return emptyList()
    val result = mutableListOf<Long>()
    val userTypes = chatCascadeUserTypes()
    val assistantTypes = chatCascadeAssistantTypes()
    for (id in ids.distinct()) {
        val start = db.chatMessageDao().getById(id) ?: continue
        if (!isChatUserMessageType(start.msgType)) continue
        val nextUser = db.chatMessageDao().findNextUserMessage(
            bookName = start.bookName,
            conversationId = start.conversationId,
            timestamp = start.timestamp,
            id = start.id,
            userTypes = userTypes
        )
        result += db.chatMessageDao().findAssistantMessageIdsBetween(
            bookName = start.bookName,
            conversationId = start.conversationId,
            startTimestamp = start.timestamp,
            startId = start.id,
            endTimestamp = nextUser?.timestamp ?: -1L,
            endId = nextUser?.id ?: -1L,
            assistantTypes = assistantTypes
        )
    }
    return result.distinct()
}

internal suspend fun ChatActivity.buildAnalysisInput(userText: String): String {
    return userText.removePrefix("[图片OCR文本]: ").trim()
}
