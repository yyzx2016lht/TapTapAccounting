package com.taostudio.tapaccounting.capture.notify

/**
 * 付款气泡的「能否收起」策略。
 *
 * 单独放在纯 Kotlin 文件里，JVM 单测可以直接验证，不必初始化 Android Handler/WindowManager。
 * 状态枚举见同包 [BubbleState] / [PeekBgStatus]（`BubbleModels.kt`）。
 */
internal object BubbleStatePolicy {

    /**
     * 下拉 / 点外侧收起策略：
     * - 摘要、输入、归类中、结果都可以收起；
     * - busy 只阻止重复提交，绝不阻止收起（AI 可以在后台继续跑）；
     * - SPLIT 是整页拆分确认面板、RECORDED 即将自动关闭，都不适合收起。
     */
    fun canCollapse(state: BubbleState, busy: Boolean = false): Boolean {
        if (state == BubbleState.SPLIT || state == BubbleState.RECORDED) return false
        return true
    }
}
