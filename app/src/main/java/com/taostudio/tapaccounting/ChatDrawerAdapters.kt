package com.taostudio.tapaccounting

import android.content.Context
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.taostudio.tapaccounting.data.local.entity.Bill
import com.taostudio.tapaccounting.data.local.entity.ChatMessage
import com.taostudio.tapaccounting.ui.common.UiMotion
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/**
 * 抽屉里的三个轻量适配器：模型选项、会话列表（含滑动操作/内联重命名）、搜索命中。
 * 从 ChatAdapters.kt 原样搬出，构造签名与行为保持不变。
 */

class ModelOptionAdapter(
    private val current: String,
    private val onSelect: (String) -> Unit
) : RecyclerView.Adapter<ModelOptionAdapter.VH>() {
    private val list = mutableListOf<String>()

    fun submit(data: List<String>) {
        list.clear()
        list.addAll(data)
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_model_option, parent, false)
        return VH(v)
    }

    override fun getItemCount(): Int = list.size

    override fun onBindViewHolder(holder: VH, position: Int) = holder.bind(list[position])

    inner class VH(v: View) : RecyclerView.ViewHolder(v) {
        private val tvName: TextView = v.findViewById(R.id.tv_model_name)
        private val tvTag: TextView = v.findViewById(R.id.tv_model_selected_tag)
        fun bind(model: String) {
            tvName.text = model
            tvTag.visibility = if (model == current) View.VISIBLE else View.GONE
            itemView.setOnClickListener { onSelect(model) }
        }
    }
}

class SessionListAdapter(
    private val onClick: (ChatSessionRow) -> Unit,
    private val onRename: (ChatSessionRow, String) -> Unit,
    private val onDelete: (ChatSessionRow) -> Unit
) : RecyclerView.Adapter<SessionListAdapter.VH>() {
    private val list = mutableListOf<ChatSessionRow>()
    private var openedPosition: Int = RecyclerView.NO_POSITION
    private var editingPosition: Int = RecyclerView.NO_POSITION

    fun submit(data: List<ChatSessionRow>) {
        val openedKey = list.getOrNull(openedPosition)?.let { it.bookName to it.conversationId }
        val editingKey = list.getOrNull(editingPosition)?.let { it.bookName to it.conversationId }
        list.clear()
        list.addAll(data)
        openedPosition = list.indexOfFirst {
            (it.bookName to it.conversationId) == openedKey
        }.takeIf { it >= 0 } ?: RecyclerView.NO_POSITION
        editingPosition = list.indexOfFirst {
            (it.bookName to it.conversationId) == editingKey
        }.takeIf { it >= 0 } ?: RecyclerView.NO_POSITION
        notifyDataSetChanged()
    }

    fun closeSwipeActions() {
        if (openedPosition == RecyclerView.NO_POSITION) return
        val old = openedPosition
        openedPosition = RecyclerView.NO_POSITION
        notifyItemChanged(old)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_chat_session_drawer, parent, false)
        return VH(v)
    }

    override fun getItemCount(): Int = list.size
    override fun onBindViewHolder(holder: VH, position: Int) {
        holder.bind(
            item = list[position],
            opened = position == openedPosition,
            editing = position == editingPosition
        )
    }

    inner class VH(v: View) : RecyclerView.ViewHolder(v) {
        private val foreground: View = v.findViewById(R.id.layout_session_foreground)
        private val actionLayer: View = v.findViewById(R.id.layout_session_actions)
        private val tvTitle: TextView = v.findViewById(R.id.tv_session_title)
        private val etTitle: EditText = v.findViewById(R.id.et_session_title)
        private val tvPreview: TextView = v.findViewById(R.id.tv_session_preview)
        private val tvTime: TextView = v.findViewById(R.id.tv_session_time)
        private val btnRename: ImageView = v.findViewById(R.id.btn_session_rename)
        private val btnDelete: ImageView = v.findViewById(R.id.btn_session_delete)
        private val slop = ViewConfiguration.get(v.context).scaledTouchSlop
        private val actionsWidthPx = 112f * v.resources.displayMetrics.density
        private var boundItem: ChatSessionRow? = null
        private var downX = 0f
        private var downY = 0f
        private var startTx = 0f
        private var dragging = false

        init {
            foreground.setOnTouchListener { _, ev -> onForegroundTouch(ev) }
            foreground.setOnClickListener {
                val pos = adapterPosition
                if (pos == RecyclerView.NO_POSITION) return@setOnClickListener
                if (editingPosition == pos) return@setOnClickListener
                val item = list.getOrNull(pos) ?: return@setOnClickListener
                if (openedPosition == pos) {
                    closeSwipeActions()
                    return@setOnClickListener
                }
                closeSwipeActions()
                onClick(item)
            }
            btnRename.setOnClickListener {
                val pos = adapterPosition
                if (pos == RecyclerView.NO_POSITION) return@setOnClickListener
                closeSwipeActions()
                startInlineEdit(pos)
            }
            btnDelete.setOnClickListener {
                val pos = adapterPosition
                if (pos == RecyclerView.NO_POSITION) return@setOnClickListener
                val item = list.getOrNull(pos) ?: return@setOnClickListener
                closeSwipeActions()
                onDelete(item)
            }
            etTitle.setOnEditorActionListener { _, actionId, event ->
                val imeDone = actionId == EditorInfo.IME_ACTION_DONE
                val keyDone = event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_UP
                if (imeDone || keyDone) {
                    commitInlineRename()
                    true
                } else {
                    false
                }
            }
            etTitle.setOnFocusChangeListener { _, hasFocus ->
                val pos = adapterPosition
                if (!hasFocus && pos != RecyclerView.NO_POSITION && editingPosition == pos) {
                    commitInlineRename()
                }
            }
        }

        private fun onForegroundTouch(ev: MotionEvent): Boolean {
            val pos = adapterPosition
            if (pos == RecyclerView.NO_POSITION) return false
            if (editingPosition == pos) return false
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.rawX
                    downY = ev.rawY
                    startTx = foreground.translationX
                    dragging = false
                    if (openedPosition != RecyclerView.NO_POSITION && openedPosition != pos) {
                        val old = openedPosition
                        openedPosition = RecyclerView.NO_POSITION
                        notifyItemChanged(old)
                    }
                    // 不在 DOWN 抢事件：先让 RecyclerView 正常判断纵向滚动，
                    // 只有确认横向位移占优时才请求拦截（见 ACTION_MOVE）。
                    return true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - downX
                    val dy = ev.rawY - downY
                    if (!dragging) {
                        val absDx = abs(dx)
                        val absDy = abs(dy)
                        when {
                            absDx > slop && absDx > absDy * 1.2f -> {
                                // 横向手势明确占优：此时才独占事件，避免垂直滚动黏手。
                                itemView.parent?.requestDisallowInterceptTouchEvent(true)
                                dragging = true
                            }
                            absDy > slop -> {
                                // 纵向滚动：交还给 RecyclerView。
                                itemView.parent?.requestDisallowInterceptTouchEvent(false)
                                return false
                            }
                        }
                    }
                    if (dragging) {
                        val tx = (startTx + dx).coerceIn(-actionsWidthPx, 0f)
                        foreground.translationX = tx
                        updateActionLayerVisibility(tx)
                        boundItem?.let { updateForegroundBackground(it, tx) }
                        return true
                    }
                    return true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    itemView.parent?.requestDisallowInterceptTouchEvent(false)
                    if (dragging) {
                        settleSwipe(pos)
                        dragging = false
                        return true
                    }
                    if (ev.actionMasked == MotionEvent.ACTION_UP) {
                        foreground.performClick()
                        return true
                    }
                }
            }
            return false
        }

        private fun settleSwipe(pos: Int) {
            val shouldOpen = foreground.translationX < -actionsWidthPx * 0.38f
            val target = if (shouldOpen) -actionsWidthPx else 0f
            if (shouldOpen) {
                val old = openedPosition
                openedPosition = pos
                if (old != RecyclerView.NO_POSITION && old != pos) notifyItemChanged(old)
            } else if (openedPosition == pos) {
                openedPosition = RecyclerView.NO_POSITION
            }
            foreground.animate().translationX(target).setDuration(UiMotion.FAST).setInterpolator(UiMotion.STANDARD_EASING)
                .withEndAction {
                    updateActionLayerVisibility(target)
                    boundItem?.let { updateForegroundBackground(it, target) }
                }
                .start()
        }

        private fun resolveSessionBgRes(item: ChatSessionRow, openedLike: Boolean): Int = when {
            item.isCurrent && openedLike -> R.drawable.bg_chat_session_item_selected_opened
            item.isCurrent -> R.drawable.bg_chat_session_item_selected
            openedLike -> R.drawable.bg_chat_session_item_opened
            else -> R.drawable.bg_chat_session_item
        }

        private fun updateForegroundBackground(item: ChatSessionRow, translationX: Float) {
            val openedLike = translationX < -actionsWidthPx * 0.08f
            val bgRes = resolveSessionBgRes(item, openedLike)
            if (foreground.tag != bgRes) {
                foreground.tag = bgRes
                foreground.setBackgroundResource(bgRes)
                foreground.clipToOutline = true
            }
        }

        private fun updateActionLayerVisibility(translationX: Float = foreground.translationX) {
            actionLayer.visibility =
                if (translationX < -slop * 0.5f) View.VISIBLE else View.GONE
        }

        private fun startInlineEdit(pos: Int) {
            val old = editingPosition
            editingPosition = pos
            if (old != RecyclerView.NO_POSITION && old != pos) notifyItemChanged(old)
            notifyItemChanged(pos)
        }

        private fun commitInlineRename() {
            val pos = adapterPosition
            if (pos == RecyclerView.NO_POSITION) return
            val item = list.getOrNull(pos) ?: return
            val newTitle = etTitle.text?.toString().orEmpty().trim()
            editingPosition = RecyclerView.NO_POSITION
            hideKeyboard(etTitle)
            notifyItemChanged(pos)
            if (newTitle.isBlank() || newTitle == item.title) return
            onRename(item, newTitle)
        }

        private fun hideKeyboard(view: View) {
            val imm = view.context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(view.windowToken, 0)
        }

        fun bind(item: ChatSessionRow, opened: Boolean, editing: Boolean) {
            boundItem = item
            tvTitle.text = item.title
            tvPreview.text = item.preview
            tvTime.text = item.displayTime
            foreground.animate().cancel()
            foreground.translationX = if (opened) -actionsWidthPx else 0f
            updateActionLayerVisibility(foreground.translationX)
            updateForegroundBackground(item, foreground.translationX)
            if (editing) {
                tvTitle.visibility = View.GONE
                etTitle.visibility = View.VISIBLE
                if (etTitle.text?.toString() != item.title) etTitle.setText(item.title)
                etTitle.post {
                    if (adapterPosition != RecyclerView.NO_POSITION && adapterPosition == editingPosition) {
                        etTitle.requestFocus()
                        etTitle.setSelection(etTitle.text?.length ?: 0)
                        val imm = etTitle.context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                        imm?.showSoftInput(etTitle, InputMethodManager.SHOW_IMPLICIT)
                    }
                }
            } else {
                tvTitle.visibility = View.VISIBLE
                etTitle.visibility = View.GONE
            }
        }
    }
}

class DrawerSearchResultAdapter(
    private val onClick: (ChatMessage) -> Unit,
    private val aiNameProvider: () -> String,
    private val parseVoicePayload: (String) -> VoicePayload,
    private val parseBillsFromMessageContent: (String) -> List<Bill>
) : RecyclerView.Adapter<DrawerSearchResultAdapter.VH>() {
    private val list = mutableListOf<ChatMessage>()

    fun submit(data: List<ChatMessage>) {
        list.clear()
        list.addAll(data)
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_chat_search_result, parent, false)
        return VH(view)
    }

    override fun getItemCount(): Int = list.size
    override fun onBindViewHolder(holder: VH, position: Int) = holder.bind(list[position])

    inner class VH(v: View) : RecyclerView.ViewHolder(v) {
        private val tvSender: TextView = v.findViewById(R.id.tv_search_sender)
        private val tvTime: TextView = v.findViewById(R.id.tv_search_time)
        private val tvContent: TextView = v.findViewById(R.id.tv_search_content)

        fun bind(msg: ChatMessage) {
            val isUser = msg.msgType in listOf(
                ChatActivity.MSG_TYPE_USER_TEXT,
                ChatActivity.MSG_TYPE_USER_IMAGE,
                ChatActivity.MSG_TYPE_USER_VOICE,
                ChatActivity.MSG_TYPE_USER_FILE
            )
            tvSender.text = if (isUser) "我" else aiNameProvider()
            tvTime.text = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(msg.timestamp))
            tvContent.text = when (msg.msgType) {
                ChatActivity.MSG_TYPE_USER_IMAGE -> "[图片]"
                ChatActivity.MSG_TYPE_USER_FILE -> {
                    val fileName = ChatAttachmentHelper.decodeFileMessageContent(msg.content)?.second
                        ?: msg.content
                    "[文件] $fileName"
                }
                ChatActivity.MSG_TYPE_USER_VOICE -> {
                    val transcript = parseVoicePayload(msg.content).transcript
                    if (transcript.isNotBlank()) "语音：${transcript.replace(Regex("\\s+"), " ").trim().take(80)}" else "[语音]"
                }

                ChatActivity.MSG_TYPE_AI_BILL -> {
                    val bill = parseBillsFromMessageContent(msg.content).lastOrNull()
                    val remark = bill?.remark?.takeIf { it.isNotBlank() }
                        ?: bill?.categoryName
                        ?: "账单记录"
                    "账单：$remark"
                }

                else -> msg.content.trim().ifBlank { "(空内容)" }.take(100)
            }
            if (tvContent.text.contains("/") || tvContent.text.contains("\\") || tvContent.text.contains("base64", true)) {
                tvContent.text = itemView.context.getString(R.string.content_hidden)
            }
            itemView.setOnClickListener { onClick(msg) }
        }
    }
}
