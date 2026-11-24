package com.taostudio.tapaccounting

/**
 * 已知的加载状态文案。只有这些（以及同样短小、以省略号结尾的状态式文本）
 * 才显示“打字点”小气泡；真实流式回复一律用与最终消息相同的气泡样式渲染，
 * 避免流式期间 13sp 灰字、完成后跳变为 15sp 深色 Markdown 的“缩小→变大”感。
 *
 * 放在顶层是为了让它保持纯 JVM 可测（不依赖 Android 的 ChatAdapter 类）。
 * [ChatAdapter.LOADING_STATUS_TEXTS] 仍以别名形式暴露，保持既有引用兼容。
 */
internal val ChatLoadingStatusTexts: Set<String> = setOf(
    "正在分析...",
    "正在思考...",
    "正在听语音...",
    "正在读懂这笔账...",
    "正在整理账单...",
    "正在看图识别交易...",
    "正在直接从图片生成账单...",
    "正在按确认内容整理账单...",
    "识别好了，等你核对草稿..."
)

/**
 * 判定一段加载文案是否属于“状态阶段”（显示打字点小气泡），而不是流式正文。
 */
internal fun isTransientStatusText(text: String): Boolean {
    if (text.isEmpty()) return true
    if (text in ChatLoadingStatusTexts) return true
    // 短且以省略号结尾、无换行的状态式文案（如“正在从3张图片生成账单...”）
    if (text.length <= 24 && !text.contains('\n') && text.endsWith("...")) {
        return text.startsWith("正在") ||
            text.contains("思考") ||
            text.contains("分析") ||
            text.contains("识别") ||
            text.contains("整理") ||
            text.contains("听懂")
    }
    return false
}
