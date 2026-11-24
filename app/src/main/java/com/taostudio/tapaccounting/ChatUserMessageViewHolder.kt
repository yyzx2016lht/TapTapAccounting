package com.taostudio.tapaccounting

import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.bumptech.glide.load.DataSource
import com.bumptech.glide.load.engine.DiskCacheStrategy
import com.bumptech.glide.load.engine.GlideException
import com.bumptech.glide.load.resource.bitmap.FitCenter
import com.bumptech.glide.load.resource.bitmap.RoundedCorners
import com.bumptech.glide.request.RequestListener
import com.bumptech.glide.request.RequestOptions
import com.bumptech.glide.request.target.Target
import com.taostudio.tapaccounting.ui.common.UiMotion
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.roundToInt

/**
 * 语音波形的柱数量：纯计算，便于 JVM 单测。
 */
internal fun calculateWaveBarCount(durationSec: Int, waveWidthPx: Int, density: Float): Int {
    val slotPx = (4.3f * density).coerceAtLeast(1f)
    val maxByWidth = (waveWidthPx / slotPx).toInt().coerceIn(8, 36)
    val fillRatio = when {
        durationSec <= 3 -> 0.58f
        durationSec <= 8 -> 0.72f
        durationSec <= 20 -> 0.86f
        else -> 0.92f
    }
    val byWidth = (maxByWidth * fillRatio).roundToInt()
    val byDuration = 6 + durationSec.coerceAtMost(60) / 2
    return maxOf(byWidth, byDuration).coerceIn(8, maxByWidth)
}

/**
 * 用户侧消息气泡（文本 / 图片 / 文件 / 语音）。
 * 原为 ChatAdapter 的 inner class，这里改为接收 adapter 的顶层类，逻辑逐行保留。
 */
internal class UserVH(
    private val adapter: ChatAdapter,
    v: View
) : RecyclerView.ViewHolder(v) {
    private val context = adapter.context
    private val tvText: TextView = v.findViewById(R.id.tv_user_text)
    private val tvTime: TextView = v.findViewById(R.id.tv_user_time)
    private val ivImage: ImageView = v.findViewById(R.id.iv_user_image)
    private val layoutImageBroken: View = v.findViewById(R.id.layout_user_image_broken)
    private val layoutFile: LinearLayout = v.findViewById(R.id.layout_user_file)
    private val ivFileIcon: ImageView = v.findViewById(R.id.iv_user_file_icon)
    private val tvFileName: TextView = v.findViewById(R.id.tv_user_file_name)
    private val tvFileType: TextView = v.findViewById(R.id.tv_user_file_type)
    private val layoutVoice: LinearLayout = v.findViewById(R.id.layout_user_voice)
    private val tvVoice: TextView = v.findViewById(R.id.tv_voice_text)
    private val ivVoicePlay: ImageView = v.findViewById(R.id.iv_voice_play)
    private val layoutVoiceWave: LinearLayout = v.findViewById(R.id.layout_voice_wave)
    private val layoutVoiceTranscript: LinearLayout = v.findViewById(R.id.layout_voice_transcript)
    private val tvVoiceTranscript: TextView = v.findViewById(R.id.tv_voice_transcript)
    private val ivVoiceTranscriptCopy: ImageView = v.findViewById(R.id.iv_voice_transcript_copy)
    private var waveBars: List<View> = emptyList()
    private val cbSelect: CheckBox = v.findViewById(R.id.cb_user_select)
    private val ivUserAvatar: ImageView = v.findViewById(R.id.iv_user_avatar)

    fun bind(item: ChatDisplayItem) {
        tvTime.text = adapter.formatChatMessageTime(item.timestamp)
        tvTime.visibility = if (adapter.shouldShowTimestamp(adapterPosition, item.timestamp)) View.VISIBLE else View.GONE
        adapter.loadUserAvatar(ivUserAvatar)
        val supportsSelection = item.msgType == ChatActivity.MSG_TYPE_USER_TEXT ||
            item.msgType == ChatActivity.MSG_TYPE_USER_VOICE
        cbSelect.visibility = if (adapter.isVoiceSelectionMode() && supportsSelection) View.VISIBLE else View.GONE
        cbSelect.isChecked = adapter.isMessageSelected(item)
        layoutFile.visibility = View.GONE
        when (item.msgType) {
            ChatActivity.MSG_TYPE_USER_IMAGE -> {
                tvText.visibility = View.GONE
                layoutVoice.visibility = View.GONE
                layoutVoiceTranscript.visibility = View.GONE
                val imageUri = item.imageUri
                val parsedUri = runCatching { Uri.parse(imageUri) }.getOrNull()
                val fileMissing = imageUri.isBlank() || (
                    parsedUri?.scheme == "file" &&
                        !File(parsedUri.path.orEmpty()).let { it.exists() && it.length() > 0L }
                    )
                if (fileMissing) {
                    ivImage.visibility = View.GONE
                    layoutImageBroken.visibility = View.VISIBLE
                    layoutImageBroken.setOnClickListener { adapter.onOpenImagePreview(item) }
                } else {
                    layoutImageBroken.visibility = View.GONE
                    ivImage.visibility = View.VISIBLE
                    ivImage.tag = imageUri
                    ivImage.setPadding(0, 0, 0, 0)
                    ivImage.scaleType = ImageView.ScaleType.FIT_CENTER
                    adapter.imageThumbSizeCache[imageUri]?.let { (width, height) ->
                        applyImageThumbSize(intrinsicWidth = width, intrinsicHeight = height)
                    } ?: run {
                        applyImageThumbSize(intrinsicWidth = 4, intrinsicHeight = 3)
                        loadImageThumbSize(imageUri)
                    }
                    Glide.with(itemView.context)
                        .load(parsedUri)
                        .diskCacheStrategy(DiskCacheStrategy.NONE)
                        .skipMemoryCache(true)
                        .apply(
                            RequestOptions().transform(
                                FitCenter(),
                                RoundedCorners((12f * itemView.resources.displayMetrics.density).roundToInt())
                            )
                        )
                        .listener(object : RequestListener<android.graphics.drawable.Drawable> {
                            override fun onLoadFailed(
                                e: GlideException?,
                                model: Any?,
                                target: Target<android.graphics.drawable.Drawable>,
                                isFirstResource: Boolean
                            ): Boolean {
                                ivImage.post {
                                    if (ivImage.tag == imageUri) {
                                        ivImage.visibility = View.GONE
                                        layoutImageBroken.visibility = View.VISIBLE
                                        layoutImageBroken.setOnClickListener { adapter.onOpenImagePreview(item) }
                                    }
                                }
                                return true
                            }

                            override fun onResourceReady(
                                resource: android.graphics.drawable.Drawable,
                                model: Any,
                                target: Target<android.graphics.drawable.Drawable>?,
                                dataSource: DataSource,
                                isFirstResource: Boolean
                            ): Boolean {
                                return false
                            }
                        })
                        .into(ivImage)
                    ivImage.isClickable = true
                    ivImage.isFocusable = true
                    ivImage.contentDescription = context.getString(R.string.view_large_image)
                    ivImage.setOnClickListener {
                        adapter.onOpenImagePreview(item)
                    }
                }
            }

            ChatActivity.MSG_TYPE_USER_FILE -> {
                tvText.visibility = View.GONE
                ivImage.visibility = View.GONE
                layoutImageBroken.visibility = View.GONE
                layoutVoice.visibility = View.GONE
                layoutVoiceTranscript.visibility = View.GONE
                layoutFile.visibility = View.VISIBLE
                val decoded = ChatAttachmentHelper.decodeFileMessageContent(item.content)
                val fileName = decoded?.second?.ifBlank { context.getString(R.string.chat_attach_file) }
                    ?: item.content.ifBlank { context.getString(R.string.chat_attach_file) }
                val mime = decoded?.first.orEmpty()
                tvFileName.text = fileName
                tvFileType.text = ChatAttachmentHelper.fileTypeLabel(context, mime, fileName)
                ivFileIcon.setImageResource(R.drawable.ic_chat_file)
                layoutFile.setOnClickListener {
                    openUserFile(item)
                }
                layoutFile.setOnLongClickListener {
                    adapter.onShowTextMessageMenu(tvFileName, item.copy(content = fileName))
                    true
                }
            }

            ChatActivity.MSG_TYPE_USER_VOICE -> {
                tvText.visibility = View.GONE
                ivImage.visibility = View.GONE
                layoutImageBroken.visibility = View.GONE
                layoutVoice.visibility = View.VISIBLE
                val voice = item.voice ?: adapter.parseVoicePayload(item.content)
                tvVoice.text = "${voice.durationSec}\""
                val width = (44 + voice.durationSec.coerceAtMost(45) * 3.4f) * itemView.resources.displayMetrics.density
                val waveWidth = width.toInt().coerceAtLeast(0)
                layoutVoiceWave.layoutParams = layoutVoiceWave.layoutParams.apply {
                    this.width = waveWidth
                }
                updateWaveBarsForVoice(voice.durationSec, waveWidth)
                val isPlaying = adapter.currentPlayingPath() == voice.audioPath && adapter.isMediaPlaying()
                ivVoicePlay.setImageResource(
                    if (isPlaying) R.drawable.ic_voice_pause_telegram else R.drawable.ic_voice_play_telegram
                )
                val playTint = ContextCompat.getColor(
                    itemView.context,
                    R.color.chat_voice_bubble_text
                )
                ivVoicePlay.setColorFilter(playTint)
                bindWaveBars(voice.audioPath, isPlaying)
                bindVoiceTranscript(item, voice)
                maybeAnimateFreshVoiceBubble(voice.audioPath)
                maybeAnimateTranscriptReveal(voice.audioPath)
                layoutVoice.alpha = if (adapter.isVoiceSelectionMode() && adapter.isMessageSelected(item)) 0.8f else 1f
                layoutVoice.setOnClickListener {
                    if (adapter.isVoiceSelectionMode()) {
                        adapter.onToggleVoiceSelection(item)
                    } else {
                        adapter.onPlayVoiceMessage(item)
                    }
                }
                layoutVoice.setOnLongClickListener {
                    adapter.onShowVoiceMessageMenu(layoutVoice, item)
                    true
                }
            }

            else -> {
                tvText.visibility = View.VISIBLE
                ivImage.visibility = View.GONE
                layoutImageBroken.visibility = View.GONE
                layoutVoice.visibility = View.GONE
                layoutVoiceTranscript.visibility = View.GONE
                tvText.maxWidth = resolveUserBubbleMaxWidth(
                    itemView,
                    checkboxVisible = cbSelect.visibility == View.VISIBLE
                )
                ChatMarkdownFormatter.applyTo(tvText, item.content)
                tvText.setTextIsSelectable(false)
                tvText.alpha = if (adapter.isVoiceSelectionMode() && adapter.isMessageSelected(item)) 0.8f else 1f
                itemView.setOnClickListener {
                    if (adapter.isVoiceSelectionMode()) adapter.onToggleVoiceSelection(item)
                }
                val textLongClick = View.OnLongClickListener {
                    adapter.onShowTextMessageMenu(tvText, item)
                    true
                }
                tvText.setTag(R.id.tv_ai_text, textLongClick)
                tvText.setOnLongClickListener(textLongClick)
                itemView.setOnLongClickListener(textLongClick)
            }
        }
        if (item.msgType != ChatActivity.MSG_TYPE_USER_VOICE) {
            layoutVoice.setOnClickListener(null)
            layoutVoice.setOnLongClickListener(null)
            layoutVoiceTranscript.setOnLongClickListener(null)
            tvVoiceTranscript.setOnLongClickListener(null)
            ivVoiceTranscriptCopy.setOnClickListener(null)
        }
        if (item.msgType != ChatActivity.MSG_TYPE_USER_IMAGE) {
            ivImage.setOnClickListener(null)
            ivImage.isClickable = false
        }
        if (item.msgType != ChatActivity.MSG_TYPE_USER_FILE) {
            layoutFile.setOnClickListener(null)
            layoutFile.setOnLongClickListener(null)
        }
        ivUserAvatar.setOnClickListener(null)
        itemView.setOnClickListener {
            if (adapter.isVoiceSelectionMode() && supportsSelection) adapter.onToggleVoiceSelection(item)
        }
    }

    private fun openUserFile(item: ChatDisplayItem) {
        val uriText = item.imageUri.trim()
        if (uriText.isBlank()) return
        val file = runCatching {
            val parsed = Uri.parse(uriText)
            if (parsed.scheme == "file") File(parsed.path ?: return) else File(uriText)
        }.getOrNull()
        if (file == null || !file.exists()) {
            Utils.toast(context, context.getString(R.string.chat_open_file_failed))
            return
        }
        val mime = ChatAttachmentHelper.decodeFileMessageContent(item.content)?.first ?: "*/*"
        val contentUri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file
        )
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(contentUri, mime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching {
            context.startActivity(Intent.createChooser(intent, context.getString(R.string.chat_open_file)))
        }.onFailure {
            Utils.toast(context, context.getString(R.string.chat_open_file_failed))
        }
    }

    private fun loadImageThumbSize(imageUri: String) {
        if (imageUri.isBlank() || !adapter.imageThumbSizeLoading.add(imageUri)) return
        adapter.lifecycleScope.launch {
            val size = withContext(Dispatchers.IO) {
                decodeImageBounds(imageUri)
            }
            adapter.imageThumbSizeLoading.remove(imageUri)
            if (size == null) return@launch
            adapter.imageThumbSizeCache[imageUri] = size
            if (ivImage.tag == imageUri) {
                applyImageThumbSize(size.first, size.second)
            }
        }
    }

    private fun decodeImageBounds(imageUri: String): Pair<Int, Int>? {
        return runCatching {
            val uri = Uri.parse(imageUri)
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri)?.use { input ->
                BitmapFactory.decodeStream(input, null, options)
            }
            if (options.outWidth > 0 && options.outHeight > 0) {
                options.outWidth to options.outHeight
            } else {
                null
            }
        }.getOrNull()
    }

    private fun applyImageThumbSize(intrinsicWidth: Int, intrinsicHeight: Int) {
        val density = itemView.resources.displayMetrics.density
        val maxWidth = minOf((184f * density).roundToInt(), (itemView.resources.displayMetrics.widthPixels * 0.52f).roundToInt())
        val minWidth = (92f * density).roundToInt()
        val maxHeight = (220f * density).roundToInt()
        val minHeight = (72f * density).roundToInt()
        val ratio = if (intrinsicWidth > 0 && intrinsicHeight > 0) {
            intrinsicWidth.toFloat() / intrinsicHeight.toFloat()
        } else {
            4f / 3f
        }.coerceIn(0.42f, 2.4f)

        var width: Int
        var height: Int
        if (ratio >= 1f) {
            width = maxWidth
            height = (width / ratio).roundToInt()
            if (height < minHeight) {
                height = minHeight
                width = (height * ratio).roundToInt()
            }
        } else {
            height = maxHeight
            width = (height * ratio).roundToInt()
            if (width < minWidth) {
                width = minWidth
                height = (width / ratio).roundToInt()
            }
        }

        width = width.coerceIn(minWidth, maxWidth)
        height = height.coerceIn(minHeight, maxHeight)
        ivImage.layoutParams = ivImage.layoutParams.apply {
            this.width = width
            this.height = height
        }
    }

    private fun updateWaveBarsForVoice(durationSec: Int, waveWidthPx: Int) {
        val density = itemView.resources.displayMetrics.density
        val barCount = calculateWaveBarCount(durationSec, waveWidthPx, density)
        val barWidth = (2.4f * density).roundToInt().coerceAtLeast(2)
        val marginEnd = (1.9f * density).roundToInt().coerceAtLeast(1)
        if (layoutVoiceWave.childCount != barCount) {
            layoutVoiceWave.removeAllViews()
            repeat(barCount) {
                val bar = View(itemView.context).apply {
                    setBackgroundResource(R.drawable.bg_chat_voice_wave_bar)
                }
                layoutVoiceWave.addView(bar)
            }
        }
        waveBars = (0 until layoutVoiceWave.childCount).map { layoutVoiceWave.getChildAt(it) }
        waveBars.forEachIndexed { index, bar ->
            val heightDp = 5 + ((index * 5 + durationSec * 3) % 9)
            val params = (bar.layoutParams as? LinearLayout.LayoutParams)
                ?: LinearLayout.LayoutParams(barWidth, (heightDp * density).toInt())
            params.width = barWidth
            params.height = (heightDp * density).roundToInt()
            params.marginEnd = if (index == waveBars.lastIndex) 0 else marginEnd
            bar.layoutParams = params
            bar.alpha = 0.6f + ((index + durationSec) % 5) * 0.07f
        }
    }

    private fun bindVoiceTranscript(item: ChatDisplayItem, voice: VoicePayload) {
        val transcript = voice.transcript.trim()
        val isVisible = adapter.visibleTranscriptPaths.contains(voice.audioPath)
        val isTranscribing = adapter.transcribingPaths.contains(voice.audioPath)

        if ((!isVisible || transcript.isBlank()) && !isTranscribing) {
            layoutVoiceTranscript.visibility = View.GONE
            layoutVoiceTranscript.alpha = 1f
            layoutVoiceTranscript.translationY = 0f
            ivVoiceTranscriptCopy.setOnClickListener(null)
            layoutVoiceTranscript.setOnLongClickListener(null)
            tvVoiceTranscript.setOnLongClickListener(null)
            return
        }

        layoutVoiceTranscript.visibility = View.VISIBLE
        tvVoiceTranscript.text = if (isTranscribing) "正在转换文字，请稍候..." else transcript
        ivVoiceTranscriptCopy.visibility = if (isTranscribing) View.GONE else View.VISIBLE

        if (isTranscribing) {
            ivVoiceTranscriptCopy.setOnClickListener(null)
            layoutVoiceTranscript.setOnLongClickListener(null)
            tvVoiceTranscript.setOnLongClickListener(null)
        } else {
            ivVoiceTranscriptCopy.setOnClickListener {
                adapter.copyToClipboard("voice_transcript", transcript, "已复制转写文本")
            }
            val transcriptLongClick = View.OnLongClickListener {
                if (adapter.isVoiceSelectionMode()) return@OnLongClickListener false
                adapter.onShowTranscriptMenu(layoutVoiceTranscript, item)
                true
            }
            layoutVoiceTranscript.setOnLongClickListener(transcriptLongClick)
            tvVoiceTranscript.setOnLongClickListener(transcriptLongClick)
        }
    }

    private fun bindWaveBars(audioPath: String, isPlaying: Boolean) {
        waveBars.forEachIndexed { index, bar ->
            bar.animate().cancel()
            if (isPlaying) {
                val minScale = 0.45f + (index % 5) * 0.08f
                bar.scaleY = minScale
                bar.alpha = 0.55f + (index % 4) * 0.1f
                animateWaveBar(bar, audioPath, index)
            } else {
                bar.scaleY = 1f
                if (bar.alpha < 0.62f) bar.alpha = 0.7f
            }
        }
    }

    private fun maybeAnimateFreshVoiceBubble(audioPath: String) {
        if (!adapter.pendingVoiceBubbleAnimations.remove(audioPath)) return
        layoutVoice.animate().cancel()
        layoutVoice.alpha = 0f
        layoutVoice.translationX = 20f
        layoutVoice.scaleX = 0.97f
        layoutVoice.scaleY = 0.97f
        layoutVoice.animate()
            .alpha(1f)
            .translationX(0f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(UiMotion.NORMAL)
            .setInterpolator(UiMotion.STANDARD_EASING)
            .start()
    }

    private fun maybeAnimateTranscriptReveal(audioPath: String) {
        if (layoutVoiceTranscript.visibility != View.VISIBLE) return
        if (!adapter.pendingTranscriptRevealAnimations.remove(audioPath)) return
        layoutVoiceTranscript.animate().cancel()
        layoutVoiceTranscript.alpha = 0f
        layoutVoiceTranscript.translationY = 10f
        layoutVoiceTranscript.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(UiMotion.FAST)
            .setInterpolator(UiMotion.STANDARD_EASING)
            .start()
    }

    private fun animateWaveBar(bar: View, audioPath: String, index: Int) {
        val targetScale = 1.4f - (index % 5) * 0.08f
        val duration = 170L + (index % 6) * 40L
        bar.animate()
            .scaleY(targetScale)
            .alpha(1f)
            .setDuration(duration)
            .withEndAction {
                if (adapter.currentPlayingPath() == audioPath) {
                    bar.animate()
                        .scaleY(0.45f + index * 0.08f)
                        .alpha(0.55f + index * 0.08f)
                        .setDuration(duration)
                        .withEndAction {
                            if (adapter.currentPlayingPath() == audioPath) {
                                animateWaveBar(bar, audioPath, index)
                            }
                        }
                        .start()
                }
            }
            .start()
    }
}

internal fun resolveUserBubbleMaxWidth(itemView: View, checkboxVisible: Boolean): Int {
    val res = itemView.resources
    val density = res.displayMetrics.density
    var reserved = res.getDimensionPixelSize(R.dimen.chat_message_side_inset) +
        res.getDimensionPixelSize(R.dimen.chat_msg_spacing_horizontal) +
        res.getDimensionPixelSize(R.dimen.chat_avatar_size) +
        res.getDimensionPixelSize(R.dimen.chat_avatar_margin_end)
    if (checkboxVisible) {
        reserved += (36f * density).roundToInt()
    }
    return (res.displayMetrics.widthPixels - reserved).coerceAtLeast((120f * density).roundToInt())
}
