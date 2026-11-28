package com.taostudio.tapaccounting

import android.content.Intent
import android.graphics.Rect
import android.media.AudioFormat
import android.media.AudioRecord
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.view.MotionEvent
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.GravityCompat
import androidx.drawerlayout.widget.DrawerLayout
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.taostudio.tapaccounting.data.local.AppDatabase
import com.taostudio.tapaccounting.data.local.entity.Bill
import com.taostudio.tapaccounting.ui.common.StatusBarStyle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import java.util.UUID

/**
 * 聊天页薄壳：生命周期、视图/状态字段、常量与控制器装配。
 * 业务流程见同包 ChatComposerViewBinder / ChatDispatchAndVoiceFlow / ChatRuleAndBillFlow。
 */
class ChatActivity : AppCompatActivity() {
    internal val maxVoiceRecordBytes = 8L * 1024L * 1024L
    internal val maxVoiceRecordDurationSec = 180
    internal enum class RuleSaveOutcome { SAVED, OVERWRITTEN, CANCELED }
    companion object {
        const val MSG_TYPE_USER_TEXT = 0
        const val MSG_TYPE_USER_IMAGE = 1
        const val MSG_TYPE_USER_VOICE = 2
        const val MSG_TYPE_USER_FILE = 7
        const val MSG_TYPE_AI_TEXT = 3
        const val MSG_TYPE_AI_BILL = 4
        const val BILL_INTERACTION_NONE = 0
        const val BILL_INTERACTIVE_ACTION_PRIMARY = 1
        const val BILL_INTERACTIVE_ACTION_SECONDARY = 2

        const val EXTRA_SOURCE_BOOK = "extra_source_book"
        const val EXTRA_CONVERSATION_ID = "extra_conversation_id"
        const val EXTRA_MODE = "extra_chat_mode"
        const val MODE_ACCOUNTING = Prefs.CHAT_PAGE_MODE_ACCOUNTING
        const val MODE_CONVERSATION = Prefs.CHAT_PAGE_MODE_CONVERSATION
        private const val EXTRA_SCROLL_TO_MSG_ID = "scroll_to_msg_id"

        internal const val REQ_PICK_IMAGE = 101
        internal const val REQ_PICK_BG = 102
        internal const val REQ_PICK_AI_AVATAR = 103
        internal const val REQ_PICK_USER_AVATAR = 104
        internal const val REQ_CROP_AI_AVATAR = 105
        internal const val REQ_CROP_USER_AVATAR = 106
        internal const val REQ_CROP_BG = 107
        internal const val REQ_TAKE_PHOTO = 109
        internal const val REQ_PICK_FILE = 110
        internal const val REQ_IMAGE_PERMISSION = 1002
        internal const val REQ_CAMERA_PERMISSION = 1003
    }

    internal lateinit var rvMessages: RecyclerView
    internal var chatLayoutManager: LinearLayoutManager? = null
    internal lateinit var etInput: EditText
    internal lateinit var btnSend: ImageView
    internal lateinit var btnStop: ImageView
    internal lateinit var btnMore: ImageView
    internal lateinit var btnChatMode: TextView
    internal lateinit var btnAttach: ImageView
    internal lateinit var btnVoiceToggle: ImageView
    internal lateinit var btnVoiceHold: MaterialButton
    internal lateinit var btnScrollToLatest: ImageView
    internal lateinit var tvAiName: TextView
    internal lateinit var tvAiModel: TextView
    internal lateinit var ivAiAvatar: ImageView
    internal lateinit var ivChatBg: ImageView
    internal lateinit var chatRoot: android.view.View
    internal lateinit var bottomBar: android.view.View
    internal lateinit var drawerSessions: DrawerLayout
    internal lateinit var drawerContainer: android.view.View
    internal lateinit var etSessionSearch: EditText
    internal lateinit var btnNewSession: TextView
    internal lateinit var btnReplyStyle: TextView
    internal lateinit var btnChangeChatBg: TextView
    internal lateinit var btnClearCurrentSession: TextView
    internal lateinit var rvSessionList: RecyclerView
    internal lateinit var tvVoiceModelHint: TextView
    internal lateinit var layoutVoiceRecordOverlay: android.view.View
    internal lateinit var viewVoiceRecordDot: android.view.View
    internal lateinit var ivVoiceRecordState: ImageView
    internal lateinit var tvVoiceRecordTitle: TextView
    internal lateinit var tvVoiceRecordSubtitle: TextView
    internal lateinit var tvVoiceRecordTimer: TextView
    internal lateinit var layoutVoiceSelectionBar: LinearLayout
    internal lateinit var tvVoiceSelectionCount: TextView
    internal lateinit var btnVoiceSelectionCancel: TextView
    internal lateinit var btnVoiceSelectionDelete: TextView
    internal lateinit var layoutChatInputRow: android.view.View
    internal lateinit var layoutPendingImages: android.view.View
    internal lateinit var containerPendingImages: LinearLayout
    internal lateinit var tvPendingImageCount: TextView
    internal lateinit var btnClearPendingImages: TextView
    internal lateinit var layoutChatEmptyState: android.view.View
    internal lateinit var ivChatEmptyAvatar: ImageView
    internal lateinit var tvChatEmptyTitle: TextView
    internal lateinit var btnChatEmptyPrompt1: TextView
    internal lateinit var btnChatEmptyPrompt2: TextView
    internal lateinit var btnChatEmptyPrompt3: TextView

    internal val db by lazy { AppDatabase.getDatabase(this) }
    internal val aiScopeJob = SupervisorJob()
    internal val aiWorkScope = CoroutineScope(aiScopeJob + Dispatchers.Main.immediate)
    internal val messagePipeline by lazy {
        ChatMessagePipeline(
            context = this,
            aiWorkScope = aiWorkScope,
            getInputText = { etInput.text?.toString().orEmpty() },
            clearInput = { etInput.setText("") },
            updateInputActionUi = { updateInputActionUi() },
            appendUserMessage = { text, type -> appendUserMessage(text, type) },
            consumePendingHabitSuggestionReply = { text -> consumePendingHabitSuggestionReply(text) },
            appendAiTextMessage = { text, loading, bookName, conversationId, showNudge ->
                appendAiTextMessage(text, loading, bookName, conversationId, showNudge)
            },
            removeLoadingMessage = { uiKey -> removeLoadingMessage(uiKey) },
            updateLoadingMessage = { uiKey, text -> updateLoadingMessage(uiKey, text) },
            finalizeLoadingMessage = { uiKey, text, bookName, conversationId, showNudge ->
                finalizeLoadingMessage(uiKey, text, bookName, conversationId, showNudge)
            },
            buildAnalysisInput = { userText -> buildAnalysisInput(userText) },
            processBillResult = { result, userText, bookName, conversationId ->
                processBillResult(result, userText, bookName, conversationId)
            },
            confirmVisualAccountingDraft = { summary, bookName, conversationId ->
                confirmVisualAccountingDraftInChat(summary, bookName, conversationId)
            },
            buildBillSummary = { bills -> buildBillSummary(bills) },
            transcribeVoiceToTextWithFallback = { file -> transcribeVoiceToTextWithFallback(file) },
            persistAiTextMessage = { text, bookName, conversationId ->
                persistAiTextMessage(text, bookName, conversationId)
            },
            db = db,
            getCurrentBookName = { currentBookName },
            getCurrentConversationId = { currentConversationId },
            isConversationMode = { chatMode == MODE_CONVERSATION }
        )
    }
    internal val billCorrectionService by lazy {
        ChatBillCorrectionService(
            context = this,
            db = db,
            displayMessages = displayMessages,
            adapterProvider = { adapter },
            appendAiTextMessage = { text, loading, bookName, conversationId ->
                appendAiTextMessage(text, loading, bookName, conversationId)
            },
            scrollToBottom = { scrollToBottom() },
            refreshSessionRows = { sessionController.refreshSessionRows() },
            getCurrentBookName = { currentBookName },
            setCurrentBookName = { currentBookName = it },
            getCurrentConversationId = { currentConversationId },
            parseTimeToMillis = { timeStr -> parseTimeToMillis(timeStr) },
            buildBillMessageContent = { bills, deprecatedIds, editedIds, snapshotOnly ->
                buildBillMessageContent(bills, deprecatedIds, editedIds, snapshotOnly)
            },
            onBillMessagesUpdated = { syncBillReplyGrouping() }
        )
    }
    internal val voiceController: ChatVoiceController by lazy {
        ChatVoiceController(
            context = this,
            db = db,
            lifecycleScope = lifecycleScope,
            displayMessages = displayMessages,
            adapterProvider = { adapter },
            layoutVoiceSelectionBarProvider = { layoutVoiceSelectionBar },
            tvVoiceSelectionCountProvider = { tvVoiceSelectionCount },
            pendingTranscriptRevealAnimations = pendingTranscriptRevealAnimations,
            visibleTranscriptPaths = visibleTranscriptPaths,
            transcribingPaths = transcribingPaths,
            transcribeVoiceToTextWithFallback = { file -> transcribeVoiceToTextWithFallback(file) },
            scrollToBottom = { scrollToBottom() },
            showCustomConfirmDialog = { title, message, confirmText, isDanger, onConfirm ->
                uiHelperController.showCustomConfirmDialog(title, message, confirmText, isDanger, onConfirm)
            },
            findDependentAssistantMessageIds = { ids -> findDependentAssistantMessageIds(ids) },
            refreshSessionRows = { sessionController.refreshSessionRows() }
        )
    }
    internal val adapter: ChatAdapter by lazy {
        ChatAdapter(
            context = this,
            displayMessages = displayMessages,
            db = db,
            lifecycleScope = lifecycleScope,
            isMessageSelected = { voiceController.isItemSelected(it) },
            pendingVoiceBubbleAnimations = pendingVoiceBubbleAnimations,
            pendingTranscriptRevealAnimations = pendingTranscriptRevealAnimations,
            visibleTranscriptPaths = visibleTranscriptPaths,
            transcribingPaths = transcribingPaths,
            isVoiceSelectionMode = { voiceController.isVoiceSelectionMode() },
            currentPlayingPath = { voiceController.currentPlayingPath() },
            isMediaPlaying = { voiceController.isMediaPlaying() },
            onToggleVoiceSelection = { item -> voiceController.toggleVoiceSelection(item) },
            onPlayVoiceMessage = { item -> voiceController.playVoiceMessage(item) },
            onShowVoiceMessageMenu = { anchor, item -> messageMenuController.showVoiceMessageMenu(anchor, item) },
            onShowTranscriptMenu = { anchor, item -> messageMenuController.showTranscriptMenu(anchor, item) },
            onShowTextMessageMenu = { anchor, item -> messageMenuController.showTextMessageMenu(anchor, item) },
            parseVoicePayload = { content -> voiceController.parseVoicePayload(content) },
            copyToClipboard = { label, text, toast -> uiHelperController.copyToClipboard(label, text, toast) },
            loadUserAvatar = { iv -> uiHelperController.loadUserAvatar(iv) },
            loadAiAvatar = { iv -> uiHelperController.loadAiAvatar(iv) },
            formatChatMessageTime = { ms -> uiHelperController.formatChatMessageTime(ms) },
            shouldShowTimestamp = { position, timestamp -> uiHelperController.shouldShowTimestamp(position, timestamp) },
            formatTime = { ms -> uiHelperController.formatTime(ms) },
            showSoftKeyboard = { view -> uiHelperController.showSoftKeyboard(view) },
            hideSoftKeyboard = { view -> uiHelperController.hideSoftKeyboard(view) },
            getInlineAmountEditingBillId = { inlineAmountEditingBillId },
            setInlineAmountEditingBillId = { inlineAmountEditingBillId = it },
            onMaybeShowRuleDialogForChatBillCategoryEdit = { item, originalBill, updatedBill ->
                maybeShowRuleDialogForChatBillCategoryEdit(item, originalBill, updatedBill)
            },
            showCustomConfirmDialog = { title, message, confirmText, isDanger, onConfirm ->
                uiHelperController.showCustomConfirmDialog(title, message, confirmText, isDanger, onConfirm)
            },
            onInteractiveBillAction = { item, bill, action -> onInteractiveBillAction(item, bill, action) },
            onOpenImagePreview = { item -> openImagePreview(item) },
            onInterruptAiLoading = { interruptAiResponse() },
            isBillMessageExpanded = { item -> isBillMessageExpanded(item) },
            onToggleBillExpand = { item -> toggleBillMessageExpand(item) },
            onShowBillMessageMenu = { anchor, item -> messageMenuController.showBillMessageMenu(anchor, item) },
            onBillsDeleted = { ids, messageDbId -> showBillDeleteUndo(ids, messageDbId) },
            onConfirmAllBills = { item -> confirmAllBillsInMessage(item) },
            onSwitchConversationModeClick = { onModeNudgeClick() },
            isConversationMode = { chatMode == MODE_CONVERSATION }
        )
    }
    internal val sessionAdapter by lazy {
        SessionListAdapter(
            onClick = { row ->
                messagePipeline.cancelCurrentRequest(showInterruptedMessage = false)
                currentBookName = row.bookName
                currentConversationId = row.conversationId
                drawerSessions.closeDrawer(GravityCompat.END)
                loadHistoryMessages()
            },
            onRename = { row, newTitle -> sessionController.renameSessionInline(row, newTitle) },
            onDelete = { row -> sessionController.showDeleteSessionDialog(row) }
        )
    }
    internal val searchResultAdapter by lazy {
        DrawerSearchResultAdapter(
            onClick = { msg: com.taostudio.tapaccounting.data.local.entity.ChatMessage ->
                messagePipeline.cancelCurrentRequest(showInterruptedMessage = false)
                pendingScrollToMessageId = msg.id
                currentBookName = msg.bookName.ifBlank { currentBookName }
                currentConversationId = msg.conversationId.ifBlank { currentConversationId }
                drawerSessions.closeDrawer(GravityCompat.END)
                loadHistoryMessages()
            },
            aiNameProvider = { Prefs.getAiChatName(this) },
            parseVoicePayload = { content -> voiceController.parseVoicePayload(content) },
            parseBillsFromMessageContent = { content -> parseBillsFromMessageContent(content) }
        )
    }
    internal val sessionController: ChatSessionController by lazy {
        ChatSessionController(
            context = this,
            db = db,
            lifecycleScope = lifecycleScope,
            drawerSessions = drawerSessions,
            drawerContainer = drawerContainer,
            etSessionSearch = etSessionSearch,
            btnNewSession = btnNewSession,
            btnReplyStyle = btnReplyStyle,
            btnChangeChatBg = btnChangeChatBg,
            btnClearCurrentSession = btnClearCurrentSession,
            rvSessionList = rvSessionList,
            sessionAdapter = sessionAdapter,
            searchResultAdapter = searchResultAdapter,
            allSessionRows = allSessionRows,
            displayMessages = displayMessages,
            adapterProvider = { adapter },
            getCurrentBookName = { currentBookName },
            setCurrentBookName = { currentBookName = it },
            getCurrentConversationId = { currentConversationId },
            setCurrentConversationId = { currentConversationId = it },
            newConversationId = { newConversationId() },
            loadHistoryMessages = { loadHistoryMessages() },
            parseVoicePayload = { content -> voiceController.parseVoicePayload(content) },
            parseBillIds = { json -> parseBillIds(json) },
            parseDeprecatedBillIdsFromContent = { content -> parseDeprecatedBillIdsFromContent(content) },
            parseBillsFromMessageContent = { content -> parseBillsFromMessageContent(content) },
            isDeprecatedBillMessage = { billIds -> isDeprecatedBillMessage(billIds) },
            showPageCenterDialog = { dialog, widthRatio -> uiHelperController.showPageCenterDialog(dialog, widthRatio) },
            showCustomConfirmDialog = { title, message, confirmText, isDanger, onConfirm ->
                uiHelperController.showCustomConfirmDialog(title, message, confirmText, isDanger, onConfirm)
            },
            onPickBgImage = { mediaController.pickBgImage() },
            onShowReplyStyleDialog = { panelController.showReplyStyleDialog() },
            onConversationSubtitleChanged = { updateConversationSubtitle() },
            cancelCurrentRequest = { messagePipeline.cancelCurrentRequest(showInterruptedMessage = false) }
        )
    }
    internal val mediaController: ChatMediaController by lazy {
        ChatMediaController(
            context = this,
            lifecycleScope = lifecycleScope,
            tvAiNameProvider = { tvAiName },
            ivAiAvatarProvider = { ivAiAvatar },
            ivChatBgProvider = { ivChatBg },
            adapterProvider = { adapter },
            ensureAiImageFeatureEnabled = { ensureAiImageFeatureEnabled() },
            showPageCenterDialog = { dialog, widthRatio -> uiHelperController.showPageCenterDialog(dialog, widthRatio) },
            updateConversationSubtitle = { updateConversationSubtitle() },
            appendUserMessage = { text, type, uri -> appendUserMessage(text, type, uri) },
            onAttachmentReady = { attachment -> onAttachmentReady(attachment) },
            pendingAttachmentCount = { pendingImages.size },
            appendAiTextMessage = { text, loading -> appendAiTextMessage(text, loading) },
            showPageBottomDialog = { dialog -> showBottomDialogWithInsets(dialog) },
            requestGalleryPermission = { requestGalleryPermission() },
            requestCameraPermission = { requestCameraPermission() },
            reqPickImage = REQ_PICK_IMAGE,
            reqTakePhoto = REQ_TAKE_PHOTO,
            reqPickFile = REQ_PICK_FILE,
            reqPickBg = REQ_PICK_BG,
            reqCropBg = REQ_CROP_BG,
            reqPickAiAvatar = REQ_PICK_AI_AVATAR,
            reqPickUserAvatar = REQ_PICK_USER_AVATAR,
            reqCropAiAvatar = REQ_CROP_AI_AVATAR,
            reqCropUserAvatar = REQ_CROP_USER_AVATAR,
            msgTypeUserImage = MSG_TYPE_USER_IMAGE
        )
    }
    internal val panelController: ChatPanelController by lazy {
        ChatPanelController(
            context = this,
            onConversationSubtitleChanged = { updateConversationSubtitle() },
            refreshVoiceSupportHint = { refreshVoiceSupportHint() },
            showPageBottomDialog = { dialog -> showBottomDialogWithInsets(dialog) }
        )
    }
    internal val messageMenuController: ChatMessageMenuController by lazy {
        ChatMessageMenuController(
            context = this,
            parseVoicePayload = { content -> voiceController.parseVoicePayload(content) },
            hideVoiceTranscript = { item -> voiceController.hideVoiceTranscript(item) },
            transcribeVoiceMessage = { item, showResult, force -> voiceController.transcribeVoiceMessage(item, showResult, force) },
            isVoiceTranscriptVisible = { item -> voiceController.isTranscriptVisible(item) },
            copyToClipboard = { label, text, toast -> uiHelperController.copyToClipboard(label, text, toast) },
            enterVoiceSelectionMode = { item -> voiceController.enterVoiceSelectionMode(item) },
            requestDeleteFromLongPressMenu = { item -> requestDeleteFromLongPressMenu(item) },
            isVoiceMode = { isVoiceMode },
            setVoiceMode = { isVoiceMode = it },
            updateVoiceModeUi = { voiceInputController.updateVoiceModeUi() },
            etInputProvider = { etInput },
            showSoftKeyboard = { view -> uiHelperController.showSoftKeyboard(view) },
            updateInputActionUi = { updateInputActionUi() },
            deleteBillsFromMenu = { item -> deleteBillsFromMenu(item) },
            openBillCalendar = { item -> openBillCalendarForItem(item) },
            selectAllInTextView = { tv -> startSelectAllInTextView(tv) },
            sharePlainText = { text -> sharePlainText(text) },
            readAloud = { text -> readAloudText(text) }
        )
    }
    internal val uiHelperController: ChatUiHelperController by lazy {
        ChatUiHelperController(
            context = this,
            displayMessagesProvider = { displayMessages }
        )
    }
    internal val audioRecordController: ChatAudioRecordController by lazy {
        ChatAudioRecordController(
            context = this,
            sampleRate = sampleRate,
            channelConfig = channelConfig,
            audioFormat = audioFormat,
            audioBufferSizeProvider = { audioBufferSize },
            btnVoiceHoldProvider = { btnVoiceHold },
            onVoiceHoldRecording = voiceInputController::setVoiceHoldRecordingAppearance,
            getAudioRecord = { audioRecord },
            setAudioRecord = { audioRecord = it },
            getAudioFile = { audioFile },
            setAudioFile = { audioFile = it },
            getRecordingThread = { recordingThread },
            setRecordingThread = { recordingThread = it },
            isRecording = { isRecording },
            setIsRecording = { isRecording = it },
            getRecordingStartAt = { recordingStartAt },
            setRecordingStartAt = { recordingStartAt = it },
            startRecordingButtonPulse = { voiceInputController.startRecordingButtonPulse() },
            stopRecordingButtonPulse = { voiceInputController.stopRecordingButtonPulse() },
            showVoiceRecordOverlay = { cancel -> voiceInputController.showVoiceRecordOverlay(cancel) },
            hideVoiceRecordOverlay = { voiceInputController.hideVoiceRecordOverlay() },
            clearPendingLongPress = { clearPendingLongPress() }
        )
    }
    internal val historyController: ChatHistoryController by lazy {
        ChatHistoryController(
            context = this,
            db = db,
            lifecycleScope = lifecycleScope,
            displayMessages = displayMessages,
            adapterProvider = { adapter },
            rvMessagesProvider = { rvMessages },
            drawerSessionsProvider = { drawerSessions },
            etSessionSearchProvider = { etSessionSearch },
            rvSessionListProvider = { rvSessionList },
            sessionAdapterProvider = { sessionAdapter },
            allSessionRowsProvider = { allSessionRows },
            getCurrentBookName = { currentBookName },
            getCurrentConversationId = { currentConversationId },
            getPendingScrollToMessageId = { pendingScrollToMessageId },
            setPendingScrollToMessageId = { pendingScrollToMessageId = it },
            parseVoicePayload = { content -> voiceController.parseVoicePayload(content) },
            parseVoicePayloadStrict = { content -> voiceController.parseVoicePayloadStrict(content) },
            parseBillIds = { json -> parseBillIds(json) },
            isDeprecatedBillMessage = { billIds -> isDeprecatedBillMessage(billIds) },
            parseBillsFromMessageContent = { content -> parseBillsFromMessageContent(content) },
            parseDeprecatedBillIdsFromContent = { content -> parseDeprecatedBillIdsFromContent(content) },
            parseEditedBillIdsFromContent = { content -> parseEditedBillIdsFromContent(content) },
            parseSnapshotOnlyFromContent = { content -> parseSnapshotOnlyFromContent(content) },
            mergeChatBillSnapshots = { liveBills, snapshots -> mergeChatBillSnapshots(liveBills, snapshots) },
            markBillIdsAsDeprecated = { billIds -> markBillIdsAsDeprecated(billIds) },
            updateConversationSubtitle = { updateConversationSubtitle() },
            scrollToBottom = { scrollToBottom() },
            refreshSessionRows = { sessionController.refreshSessionRows() },
            onHistoryLoaded = { syncBillReplyGrouping() }
        )
    }
    internal val messagePersistenceController: ChatMessagePersistenceController by lazy {
        ChatMessagePersistenceController(
            context = this,
            db = db,
            lifecycleScope = lifecycleScope,
            aiWorkScope = aiWorkScope,
            displayMessages = displayMessages,
            pendingVoiceBubbleAnimations = pendingVoiceBubbleAnimations,
            adapterProvider = { adapter },
            rvSessionListProvider = { rvSessionList },
            drawerSessionsProvider = { drawerSessions },
            etSessionSearchProvider = { etSessionSearch },
            sessionAdapterProvider = { sessionAdapter },
            allSessionRowsProvider = { allSessionRows },
            getCurrentBookName = { currentBookName },
            getCurrentConversationId = { currentConversationId },
            buildVoicePayload = { path, duration, transcript -> voiceController.buildVoicePayload(path, duration, transcript) },
            scrollToBottom = { force -> scrollToBottom(force) },
            followStreamUpdates = { isUserPinnedToBottom() },
            refreshSessionRows = { sessionController.refreshSessionRows() }
        )
    }
    internal val voiceInputController: ChatVoiceInputController by lazy {
        ChatVoiceInputController(
            context = this,
            etInputProvider = { etInput },
            btnSendProvider = { btnSend },
            btnStopProvider = { btnStop },
            btnAttachProvider = { btnAttach },
            isAiGenerating = { isAiGenerating() },
            btnVoiceToggleProvider = { btnVoiceToggle },
            btnVoiceHoldProvider = { btnVoiceHold },
            layoutVoiceRecordOverlayProvider = { layoutVoiceRecordOverlay },
            viewVoiceRecordDotProvider = { viewVoiceRecordDot },
            ivVoiceRecordStateProvider = { ivVoiceRecordState },
            tvVoiceRecordTitleProvider = { tvVoiceRecordTitle },
            tvVoiceRecordSubtitleProvider = { tvVoiceRecordSubtitle },
            tvVoiceRecordTimerProvider = { tvVoiceRecordTimer },
            isVoiceMode = { isVoiceMode },
            setVoiceMode = { isVoiceMode = it },
            isRecording = { isRecording },
            setIsRecording = { isRecording = it },
            isWannaCancel = { isWannaCancel },
            setIsWannaCancel = { isWannaCancel = it },
            setIsFingerDown = { isFingerDown = it },
            setLongPressTriggered = { longPressTriggered = it },
            getRecordingStartAt = { recordingStartAt },
            ensureAiVoiceFeatureEnabled = { ensureAiVoiceFeatureEnabled() },
            ensureRecordPermission = { ensureRecordPermission() },
            clearPendingLongPress = { clearPendingLongPress() },
            startVoiceRecording = { audioRecordController.startVoiceRecording() },
            stopVoiceRecording = { onFileReady -> audioRecordController.stopVoiceRecording(onFileReady) },
            onVoiceRecorded = { file, duration -> onVoiceRecorded(file, duration) },
            isInlineAmountEditing = { isInlineAmountEditing() },
            ensureLastMessageVisible = { ensureLastMessageVisible(force = true) },
            refreshVoiceSupportHint = { refreshVoiceSupportHint() }
        )
    }
    internal val displayMessages = mutableListOf<ChatDisplayItem>()
    internal val expandedBillMessageKeys = mutableSetOf<String>()
    internal val allSessionRows = mutableListOf<ChatSessionRow>()
    internal val pendingImages = mutableListOf<PendingImage>()

    internal var currentBookName: String = BookAccountManager.DEFAULT_BOOK
    /** 上次观察到的全局选中账本；只有外部真的切换了账本才重新加载会话。 */
    private var lastObservedSelectedBook: String = ""
    internal var currentConversationId: String = ""
    internal var chatMode: Int = MODE_ACCOUNTING
    internal var pendingScrollToMessageId: Long = -1L
    internal val deprecatedBillMessageIds = mutableSetOf<Long>()
    internal var pendingHabitSuggestion: HabitRuleSuggestion? = null
    internal var isVoiceMode = false
    internal var audioRecord: AudioRecord? = null
    internal var audioFile: File? = null
    internal var recordingThread: Thread? = null
    internal var isRecording = false
    internal var isWannaCancel = false
    internal var isFingerDown = false
    internal var longPressTriggered = false
    internal var pendingLongPressRunnable: Runnable? = null
    internal val voiceHandler = Handler(Looper.getMainLooper())
    internal var recordingStartAt = 0L
    internal var audioSupportProbeJob: Job? = null
    internal val pendingVoiceBubbleAnimations = mutableSetOf<String>()
    internal val pendingTranscriptRevealAnimations = mutableSetOf<String>()
    internal val visibleTranscriptPaths = mutableSetOf<String>()
    internal val transcribingPaths = mutableSetOf<String>()
    internal var inlineAmountEditingBillId: Long? = null

    internal var userPinnedToBottom: Boolean = true

    internal val sampleRate = 16000
    internal val channelConfig = AudioFormat.CHANNEL_IN_MONO
    internal val audioFormat = AudioFormat.ENCODING_PCM_16BIT
    internal val audioBufferSize by lazy {
        AudioRecord.getMinBufferSize(sampleRate, channelConfig, audioFormat).coerceAtLeast(sampleRate * 2)
    }

    internal var tts: TextToSpeech? = null
    internal var ttsReady = false
    internal val ttsInitListener = TextToSpeech.OnInitListener { status ->
        ttsReady = status == TextToSpeech.SUCCESS
        if (ttsReady) {
            tts?.language = java.util.Locale.SIMPLIFIED_CHINESE
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_chat)

        StatusBarStyle.applyByColor(window, getColor(R.color.chat_toolbar_bg))

        currentBookName = resolveEntryBookName(intent)
        lastObservedSelectedBook = BookAccountManager.getSelectedBook(this)
        chatMode = Prefs.getChatPageMode(this)
        pendingScrollToMessageId = intent?.getLongExtra(EXTRA_SCROLL_TO_MSG_ID, -1L) ?: -1L

        bindViews()
        setupToolbar()
        setupRecyclerView()
        sessionController.setupSessionDrawer()
        setupInput()
        setupKeyboardInsets()
        setupFallbackVoiceUi()
        mediaController.refreshAiProfile()
        applyChatMode()
        mediaController.applyBackground()

        lifecycleScope.launch {
            bootstrapConversationState()
            loadHistoryMessages()
        }
    }

    override fun onResume() {
        super.onResume()
        syncSelectedBookIfChanged()
        adapter.reconcileDeletedBillCards()
        if (::tvAiModel.isInitialized) {
            updateConversationSubtitle()
            ensureModelAudioSupportProbed()
            updateEmptyState()
        }
    }

    /**
     * 用户可能在首页/账本管理里切换了全局账本，再回到聊天页必须跟随，
     * 否则新消息会写进旧账本（私账记到共享账本是最严重的一类串账）。
     */
    private fun syncSelectedBookIfChanged() {
        val selectedBook = BookAccountManager.getSelectedBook(this)
        if (selectedBook == lastObservedSelectedBook) return
        lastObservedSelectedBook = selectedBook
        if (selectedBook == currentBookName) return
        messagePipeline.cancelCurrentRequest(showInterruptedMessage = false)
        currentBookName = selectedBook
        // 入口携带的旧账本会话/定位消息不能带进新账本，否则会读到别的账本的会话。
        intent?.removeExtra(EXTRA_CONVERSATION_ID)
        intent?.removeExtra(EXTRA_SOURCE_BOOK)
        pendingScrollToMessageId = -1L
        lifecycleScope.launch {
            bootstrapConversationState()
            loadHistoryMessages()
        }
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.action == MotionEvent.ACTION_DOWN) {
            clearInlineAmountFocusIfTouchOutside(ev)
        }
        return super.dispatchTouchEvent(ev)
    }

    private fun clearInlineAmountFocusIfTouchOutside(ev: MotionEvent) {
        inlineAmountEditingBillId ?: return
        val focusedAmountInput = currentFocus as? EditText ?: return
        if (focusedAmountInput.id != R.id.et_chat_bill_amount) return

        val inputBounds = Rect()
        if (focusedAmountInput.getGlobalVisibleRect(inputBounds) &&
            inputBounds.contains(ev.rawX.toInt(), ev.rawY.toInt())
        ) {
            return
        }

        uiHelperController.hideSoftKeyboard(focusedAmountInput)
        focusedAmountInput.clearFocus()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_IMAGE_PERMISSION) {
            if (grantResults.firstOrNull() != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                Utils.toast(this, getString(R.string.toast_album_permission))
            }
            mediaController.pickImagesFromSystem(pendingImages.size)
        } else if (requestCode == REQ_CAMERA_PERMISSION) {
            if (grantResults.firstOrNull() == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                mediaController.onCameraPermissionGranted()
            } else {
                mediaController.onCameraPermissionDenied()
            }
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (mediaController.handleActivityResult(requestCode, resultCode, data)) return
        super.onActivityResult(requestCode, resultCode, data)
    }

    override fun onDestroy() {
        messagePipeline.cancelCurrentRequest(showInterruptedMessage = false)
        aiScopeJob.cancel()
        clearPendingLongPress()
        voiceController.stopVoicePlayback()
        releaseTts()
        if (isRecording) {
            audioRecordController.stopVoiceRecording { _, _ -> }
        }
        super.onDestroy()
    }

    override fun onBackPressed() {
        if (voiceController.isVoiceSelectionMode()) {
            voiceController.exitVoiceSelectionMode()
            return
        }
        if (::drawerSessions.isInitialized && drawerSessions.isDrawerOpen(GravityCompat.END)) {
            drawerSessions.closeDrawer(GravityCompat.END)
            return
        }
        super.onBackPressed()
    }

    // 薄转发：供控制器装配与同包扩展复用
    internal fun updateInputActionUi() {
        voiceInputController.updateInputActionUi()
    }

    internal fun isInlineAmountEditing(): Boolean = inlineAmountEditingBillId != null

    internal fun isChatEmptyStateViewInitialized(): Boolean = ::layoutChatEmptyState.isInitialized
    internal fun isScrollToLatestViewInitialized(): Boolean = ::btnScrollToLatest.isInitialized
    internal fun isPendingImagesViewInitialized(): Boolean =
        ::containerPendingImages.isInitialized && ::layoutPendingImages.isInitialized
    internal fun isComposerGenerationViewInitialized(): Boolean = ::btnStop.isInitialized

    internal fun isUserPinnedToBottom(): Boolean = userPinnedToBottom

    internal fun newConversationId(): String {
        return "conv_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(8)}"
    }

    private fun resolveEntryBookName(intent: Intent?): String {
        val fromIntent = intent?.getStringExtra(EXTRA_SOURCE_BOOK).orEmpty().trim()
        if (fromIntent.isNotEmpty()) return BookAccountManager.normalizeBookName(fromIntent)
        return BookAccountManager.getSelectedBook(this)
    }

    internal fun loadHistoryMessages() {
        historyController.loadHistoryMessages()
    }

    internal fun appendUserMessage(text: String, type: Int, imageUri: String = "") {
        messagePersistenceController.appendUserMessage(text, type, imageUri)
    }

    internal fun appendUserVoiceMessage(audioFile: File, durationSec: Int, transcript: String): ChatDisplayItem {
        return messagePersistenceController.appendUserVoiceMessage(audioFile, durationSec, transcript)
    }

    internal fun appendAiTextMessage(
        text: String,
        isLoading: Boolean,
        bookName: String? = null,
        conversationId: String? = null,
        showConversationModeNudge: Boolean = false
    ): String {
        val uiKey = messagePersistenceController.appendAiTextMessage(
            text,
            isLoading,
            bookName,
            conversationId,
            showConversationModeNudge
        )
        if (!isLoading) {
            syncBillReplyGrouping()
        }
        updateComposerGenerationState()
        return uiKey
    }

    internal suspend fun persistAiTextMessage(text: String, bookName: String, conversationId: String) {
        messagePersistenceController.persistAiTextMessage(text, bookName, conversationId)
    }

    internal fun removeLoadingMessage(uiKey: String) {
        messagePersistenceController.removeLoadingMessage(uiKey)
        updateComposerGenerationState()
    }

    internal fun updateLoadingMessage(uiKey: String, text: String) {
        messagePersistenceController.updateLoadingMessage(uiKey, text)
    }

    internal fun finalizeLoadingMessage(
        uiKey: String,
        text: String,
        bookName: String,
        conversationId: String,
        showConversationModeNudge: Boolean = false
    ): Boolean {
        val converted = messagePersistenceController.finalizeLoadingMessage(
            uiKey,
            text,
            bookName,
            conversationId,
            showConversationModeNudge
        )
        if (converted) {
            syncBillReplyGrouping()
        }
        updateComposerGenerationState()
        return converted
    }

    internal fun parseBillIds(json: String): List<Long> {
        return ChatBillMessageParser.parseBillIds(json)
    }

    internal fun isDeprecatedBillMessage(billIds: String): Boolean =
        ChatBillMessageParser.isDeprecatedBillMessage(billIds)

    internal fun markBillIdsAsDeprecated(billIds: String): String {
        return ChatBillMessageParser.markBillIdsAsDeprecated(billIds)
    }

    internal fun parseBillsFromMessageContent(content: String): List<Bill> {
        return ChatBillMessageParser.parseBillsFromMessageContent(
            content = content,
            currentBookName = currentBookName,
            parseTimeToMillis = { timeStr -> parseTimeToMillis(timeStr) }
        )
    }

    internal fun parseDeprecatedBillIdsFromContent(content: String): Set<Long> {
        return ChatBillMessageParser.parseDeprecatedBillIdsFromContent(content)
    }

    internal fun parseEditedBillIdsFromContent(content: String): Set<Long> {
        return ChatBillMessageParser.parseEditedBillIdsFromContent(content)
    }

    internal fun parseSnapshotOnlyFromContent(content: String): Boolean {
        return ChatBillMessageParser.parseSnapshotOnlyFromContent(content)
    }

    internal fun mergeChatBillSnapshots(liveBills: List<Bill>, snapshots: List<Bill>): List<Bill> {
        return ChatBillMessageParser.mergeChatBillSnapshots(liveBills, snapshots)
    }

    internal fun buildBillMessageContent(
        bills: List<Bill>,
        deprecatedBillIds: Set<Long> = emptySet(),
        editedBillIds: Set<Long> = emptySet(),
        snapshotOnly: Boolean = false
    ): String {
        return ChatBillMessageParser.buildBillMessageContent(
            bills = bills,
            formatTime = { ms -> uiHelperController.formatTime(ms) },
            deprecatedBillIds = deprecatedBillIds,
            editedBillIds = editedBillIds,
            snapshotOnly = snapshotOnly
        )
    }
}
