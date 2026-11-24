package com.taostudio.tapaccounting

import com.taostudio.tapaccounting.data.local.entity.Bill
import java.util.UUID

/**
 * 聊天列表里的一条可渲染消息。原先放在 ChatActivity.kt 文件末尾，
 * 这里保持同包、同字段、同顺序，所有既有调用方无需改动。
 */
data class ChatDisplayItem(
    val dbId: Long = 0,
    val uiKey: String = UUID.randomUUID().toString(),
    val msgType: Int,
    val content: String = "",
    val imageUri: String = "",
    val voice: VoicePayload? = null,
    val bills: MutableList<Bill> = mutableListOf(),
    val timestamp: Long = System.currentTimeMillis(),
    val isLoading: Boolean = false,
    val isDeprecated: Boolean = false,
    val deprecatedBillIds: MutableSet<Long> = mutableSetOf(),
    val editedBillIds: MutableSet<Long> = mutableSetOf(),
    val billHint: String = "",
    val groupedWithBillReply: Boolean = false,
    val compactGroupedLayout: Boolean = false,
    val billInteractionMode: Int = ChatActivity.BILL_INTERACTION_NONE,
    val billInteractionToken: String = "",
    val showConversationModeNudge: Boolean = false
)

data class VoicePayload(
    val audioPath: String = "",
    val durationSec: Int = 1,
    val transcript: String = ""
)

data class ChatSessionRow(
    val bookName: String,
    val conversationId: String,
    val title: String,
    val preview: String,
    val displayTime: String,
    val timestamp: Long,
    val isCurrent: Boolean
)

data class HabitRuleSuggestion(
    val keyword: String,
    val targetType: Int?,
    val targetCategory: String?,
    val targetAccount1: String?,
    val targetAccount2: String?
) {
    val summaryText: String
        get() = buildString {
            append("关键词：$keyword")
            targetCategory?.takeIf { it.isNotBlank() }?.let { append("，分类：$it") }
            targetAccount1?.takeIf { it.isNotBlank() }?.let { append("，账户：$it") }
            targetAccount2?.takeIf { it.isNotBlank() }?.let { append("，目标账户：$it") }
        }
}
