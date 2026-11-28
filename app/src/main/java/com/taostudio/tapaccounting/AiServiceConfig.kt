package com.taostudio.tapaccounting

/**
 * `AIService` 深度拆分后的共享常量。
 *
 * 所有数值与拆分前逐字一致（零行为变更）；调整这些常量等于改变线上行为，需单独评审。
 */
internal object AiServiceConfig {
    const val MAX_AUDIO_INLINE_BYTES = 8L * 1024L * 1024L
    /**
     * 视频内联上限。Base64 编码后体积约膨胀 1/3，且解码/编码过程会同时驻留原始字节与
     * 字符串，50MB 源文件在低内存机型上很容易触发 OOM，因此收紧到 12MB。
     */
    const val MAX_VIDEO_INLINE_BYTES = 12L * 1024L * 1024L
    const val MAX_ACCOUNTING_INPUT_CHARS = 12000
    const val MAX_ASSISTANT_INPUT_CHARS = 4000
    const val MAX_ASSISTANT_SUMMARY_CHARS = 2500

    const val API_CONNECT_TIMEOUT_SECONDS = 60L
    const val API_READ_TIMEOUT_SECONDS = 90L
    const val API_WRITE_TIMEOUT_SECONDS = 90L
    const val SPEECH_CONNECT_TIMEOUT_SECONDS = 60L
    const val SPEECH_READ_TIMEOUT_SECONDS = 180L
    const val SPEECH_WRITE_TIMEOUT_SECONDS = 180L

    /** 轻量归类只等一小会儿；超时就按“判断不了”处理，绝不拖住待记提交。 */
    const val CATEGORY_CLASSIFY_TIMEOUT_MS = 15_000L
    const val CATEGORY_CLASSIFY_BATCH_TIMEOUT_MS = 25_000L

    /** 文字拆分只做一次轻量解析；超时由调用方提示改备注或重试。 */
    const val SPLIT_PREVIEW_TIMEOUT_MS = 45_000L
    const val IMAGE_SPLIT_PREVIEW_TIMEOUT_MS = 35_000L

    /** 规则关键词只是后台副作用，超时就留给插件下次启动补跑。 */
    const val RULE_KEYWORD_TIMEOUT_MS = 10_000L
    const val AUTO_RULE_TIMEOUT_MS = 45_000L

    const val DEFAULT_CUSTOM_REPLY_STYLE_GUIDE = "回复风格：按用户自定义要求回复。"

    const val LOG_ACCOUNTING_MULTI = "AccountingMulti"
    const val LOG_ACCOUNTING_AUDIO_MULTI = "AccountingAudioMulti"
    const val LOG_RECEIPT_VISION = "ReceiptVision"
    const val LOG_SCREEN_ACCOUNTING = "ScreenAccounting"
    const val LOG_ACCOUNTING_ASSISTANT = "AccountingAssistant"
    const val LOG_GENERAL_CHAT = "GeneralChat"
    const val LOG_SIMPLE_CHAT = "SimpleChat"
    const val LOG_CATEGORY_CLASSIFY = "CategoryClassify"
    const val LOG_AI_IO = "AI_IO"
    const val LOG_AI_CACHE = "AICache"
}
