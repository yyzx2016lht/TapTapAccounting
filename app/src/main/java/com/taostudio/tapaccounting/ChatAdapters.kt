package com.taostudio.tapaccounting

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import androidx.lifecycle.LifecycleCoroutineScope
import androidx.recyclerview.widget.RecyclerView
import com.taostudio.tapaccounting.data.local.AppDatabase
import com.taostudio.tapaccounting.data.local.entity.Bill
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 聊天消息适配器：只保留构造参数、payload 常量、ViewHolder 分发与账单卡片对账。
 *
 * 具体绑定实现拆到同包文件：
 * - [UserVH] → ChatUserMessageViewHolder.kt（文本/图片/文件/语音气泡、波形动画、转写展开）
 * - [AiTextVH] / [AiBillVH] → ChatAiMessageViewHolders.kt（流式加载/Markdown、账单卡内联编辑与展开）
 *
 * 构造参数与对外行为保持不变；为了让同包 ViewHolder 访问，参数改为 internal 只读属性。
 */
class ChatAdapter(
    internal val context: ChatActivity,
    internal val displayMessages: MutableList<ChatDisplayItem>,
    internal val db: AppDatabase,
    internal val lifecycleScope: LifecycleCoroutineScope,
    internal val isMessageSelected: (ChatDisplayItem) -> Boolean,
    internal val pendingVoiceBubbleAnimations: MutableSet<String>,
    internal val pendingTranscriptRevealAnimations: MutableSet<String>,
    internal val visibleTranscriptPaths: MutableSet<String>,
    internal val transcribingPaths: MutableSet<String>,
    internal val isVoiceSelectionMode: () -> Boolean,
    internal val currentPlayingPath: () -> String?,
    internal val isMediaPlaying: () -> Boolean,
    internal val onToggleVoiceSelection: (ChatDisplayItem) -> Unit,
    internal val onPlayVoiceMessage: (ChatDisplayItem) -> Unit,
    internal val onShowVoiceMessageMenu: (View, ChatDisplayItem) -> Unit,
    internal val onShowTranscriptMenu: (View, ChatDisplayItem) -> Unit,
    internal val onShowTextMessageMenu: (View, ChatDisplayItem) -> Unit,
    internal val parseVoicePayload: (String) -> VoicePayload,
    internal val copyToClipboard: (String, String, String) -> Unit,
    internal val loadUserAvatar: (ImageView) -> Unit,
    internal val loadAiAvatar: (ImageView) -> Unit,
    internal val formatChatMessageTime: (Long) -> String,
    internal val shouldShowTimestamp: (Int, Long) -> Boolean,
    internal val formatTime: (Long) -> String,
    internal val showSoftKeyboard: (View) -> Unit,
    internal val hideSoftKeyboard: (View) -> Unit,
    internal val getInlineAmountEditingBillId: () -> Long?,
    internal val setInlineAmountEditingBillId: (Long?) -> Unit,
    internal val onMaybeShowRuleDialogForChatBillCategoryEdit: (ChatDisplayItem, Bill, Bill) -> Unit,
    internal val showCustomConfirmDialog: (String, String, String, Boolean, () -> Unit) -> Unit,
    internal val onInteractiveBillAction: (ChatDisplayItem, Bill, Int) -> Unit,
    internal val onOpenImagePreview: (ChatDisplayItem) -> Unit,
    internal val onInterruptAiLoading: () -> Unit,
    internal val isBillMessageExpanded: (ChatDisplayItem) -> Boolean,
    internal val onToggleBillExpand: (ChatDisplayItem) -> Unit,
    internal val onShowBillMessageMenu: (View, ChatDisplayItem) -> Unit,
    internal val onBillsDeleted: (List<Long>, Long) -> Unit,
    internal val onConfirmAllBills: (ChatDisplayItem) -> Unit,
    internal val onSwitchConversationModeClick: () -> Unit = {},
    /** 当前是否处于对话模式（用于选择 nudge 文案与点击行为）。 */
    internal val isConversationMode: () -> Boolean = { false }
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
    internal val imageThumbSizeCache = mutableMapOf<String, Pair<Int, Int>>()
    internal val imageThumbSizeLoading = mutableSetOf<String>()

    companion object {
        const val PAYLOAD_LOADING_TEXT = "loading_text"

        /**
         * 已知的加载状态文案。纯 JVM 逻辑放在 [ChatLoadingStatusTexts]，
         * 这里保留原有名字作为别名，确保既有引用不变。
         */
        internal val LOADING_STATUS_TEXTS: Set<String> = ChatLoadingStatusTexts
    }

    override fun getItemCount(): Int = displayMessages.size

    fun reconcileDeletedBillCards() {
        val activeBillIds = displayMessages
            .flatMap { item ->
                item.bills.mapNotNull { bill ->
                    bill.id.takeIf {
                        it > 0L &&
                            !item.isDeprecated &&
                            !item.deprecatedBillIds.contains(it)
                    }
                }
            }
            .distinct()
        if (activeBillIds.isEmpty()) return

        lifecycleScope.launch {
            val existingIds = withContext(Dispatchers.IO) {
                db.billDao().getBillsByIds(activeBillIds).map { it.id }.toSet()
            }
            val missingIds = activeBillIds.filterNot(existingIds::contains).toSet()
            if (missingIds.isEmpty()) return@launch

            displayMessages.toList().forEach { item ->
                val deletedForMessage = item.bills
                    .map { it.id }
                    .filter { it in missingIds }
                if (deletedForMessage.isNotEmpty()) {
                    markBillCardsDeleted(item.dbId, deletedForMessage)
                }
            }
        }
    }

    internal suspend fun markBillCardsDeleted(messageDbId: Long, billIds: Collection<Long>) {
        val result = ChatBillMessageActions.markBillsDeletedFromMessage(
            db = db,
            displayMessages = displayMessages,
            messageDbId = messageDbId,
            deletedBillIds = billIds,
            formatTime = formatTime
        ) ?: return
        val msgIdx = displayMessages.indexOfFirst { it.dbId == messageDbId }
        if (msgIdx >= 0) notifyItemChanged(msgIdx)
        onBillsDeleted(result.deletedBillIds, messageDbId)
    }

    override fun getItemViewType(position: Int): Int = displayMessages[position].msgType

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return when (viewType) {
            ChatActivity.MSG_TYPE_USER_TEXT, ChatActivity.MSG_TYPE_USER_IMAGE,
            ChatActivity.MSG_TYPE_USER_VOICE, ChatActivity.MSG_TYPE_USER_FILE ->
                UserVH(this, inflater.inflate(R.layout.item_chat_user, parent, false))

            ChatActivity.MSG_TYPE_AI_BILL ->
                AiBillVH(this, inflater.inflate(R.layout.item_chat_bill, parent, false))

            else ->
                AiTextVH(this, inflater.inflate(R.layout.item_chat_ai, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        val item = displayMessages[position]
        when (holder) {
            is UserVH -> holder.bind(item)
            is AiTextVH -> holder.bind(item)
            is AiBillVH -> holder.bind(item)
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int, payloads: MutableList<Any>) {
        if (payloads.isEmpty()) {
            onBindViewHolder(holder, position)
            return
        }
        val item = displayMessages[position]
        if (holder is AiTextVH && item.isLoading && payloads.contains(PAYLOAD_LOADING_TEXT)) {
            holder.updateLoadingText(item.content)
            return
        }
        onBindViewHolder(holder, position)
    }
}
