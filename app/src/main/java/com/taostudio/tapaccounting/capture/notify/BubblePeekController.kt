package com.taostudio.tapaccounting.capture.notify

import android.os.SystemClock

/**
 * 气泡 peek（收起小圈）生命周期的状态机与调度决策（无 View/WindowManager 依赖，可 JVM 单测）。
 *
 * 由 `CaptureBubbleManager` 抽取：状态唯一归口于此，View/窗口/主线程投递等
 * 生效动作仍留在 `CaptureBubbleManager`（调用方按本类的返回值执行对应动作）。
 * 几何计算继续委托 [BubbleWindowGeometry]。
 *
 * 绝不能变的不变量（本类即其可测规格）：
 * - 合并语义：peeking 无条件合并、非 peeking 仅 SUMMARY 态合并（`tryMergeNewCapture`
 *   仍在调用方，不在本类；本类只提供 `isPeekingActive` 供其判断）；
 * - 胶囊 60 秒硬截止：只在第一次出现时定 deadline，拖动/吸附/展开再收起都不续期；
 *   普通收起剩余不足 20 秒时续到 45 秒；AI 后台运行时不续期；
 * - 抑制计数对称：`suspend` 同一 reason 重复压栈只记一次；`resume` 未压过的 reason
 *   直接忽略；全部解除且未过期才恢复显示，过期则直接走消退不清闪；
 * - 选图 60 秒未返回自动销毁隐形窗口释放状态锁。
 *
 * @param clock 时间源（默认 elapsedRealtime；单测注入假时钟）。
 */
internal class BubblePeekController(
    private val clock: () -> Long = { SystemClock.elapsedRealtime() },
) {

    companion object {
        /** 胶囊第一次出现就定死的 60 秒硬截止。 */
        const val FIRST_PEEK_TIMEOUT_MS = 60_000L

        /** 胶囊续期：AI 后台完成或展开再收起时，把倒计时推到 45 秒。 */
        const val EXTEND_MS = 45_000L

        /** 普通收起剩余不足 20 秒时才续期，避免频繁重置倒计时。 */
        const val RENEW_THRESHOLD_MS = 20_000L

        /** 选图悬挂超时：60 秒未返回则自动销毁隐形窗口释放状态锁。 */
        const val PICKER_SUSPEND_TIMEOUT_MS = 60_000L
    }

    /** 胶囊第一次出现就定死的硬截止时间（elapsedRealtime）；0 = 未启动计时。 */
    private var deadlineAt = 0L

    /** 胶囊被临时隐藏的原因（敲击页面 / 图片选择），全部解除才恢复。 */
    private val suppressors = mutableSetOf<String>()

    /** 抑制前窗口 flags，恢复时还原（原实现从不重置，此处同口径保留）。 */
    private var flagsBeforeSuppress = 0

    /** 选图期间卡片是否连带隐藏及其隐藏前 flags。 */
    private var cardHiddenForPicker = false
    private var cardFlagsBeforePicker = 0

    /** 胶囊当前吸附边（默认右侧）与纵向比例：旋转后按新屏幕尺寸还原。 */
    var anchoredRight: Boolean = BubbleWindowGeometry.DEFAULT_ANCHOR_RIGHT
    var verticalFraction: Float = BubbleWindowGeometry.DEFAULT_VERTICAL_FRACTION

    val suppressorCount: Int get() = suppressors.size

    fun hasDeadline(): Boolean = deadlineAt > 0L

    fun remainingMs(): Long = (deadlineAt - clock()).coerceAtLeast(0L)

    /** 已启动计时且已耗尽（调用方：不再生成胶囊 / 直接收掉，不闪一下再淡出）。 */
    fun isExpired(): Boolean = deadlineAt > 0L && remainingMs() <= 0L

    /** 把倒计时推到 45 秒（AI 后台完成或展开再收起时）。 */
    fun extendDeadline() {
        deadlineAt = clock() + EXTEND_MS
    }

    fun clearDeadline() {
        deadlineAt = 0L
    }

    /**
     * showPeek 口径：第一次出现给 60 秒；普通收起剩余不足 20 秒时续到 45 秒；
     * AI 后台运行中不启动销毁倒计时（完成后由调用方续期并开始计时）。
     */
    fun ensureDeadline(isBusy: Boolean) {
        if (deadlineAt <= 0L) {
            deadlineAt = clock() + FIRST_PEEK_TIMEOUT_MS
        } else if (!isBusy && remainingMs() < RENEW_THRESHOLD_MS) {
            extendDeadline()
        }
    }

    /** 压栈抑制。HIDE = 首个抑制者（调用方隐藏胶囊并记 flags）；SUPPRESSED = 已有抑制；IGNORED = 重复压栈。 */
    enum class SuspendOutcome { IGNORED, SUPPRESSED, HIDE }

    fun suspend(reason: String): SuspendOutcome {
        if (!suppressors.add(reason)) return SuspendOutcome.IGNORED
        return if (suppressors.size == 1) SuspendOutcome.HIDE else SuspendOutcome.SUPPRESSED
    }

    /** 弹栈恢复。SHOW = 全部解除且未过期（调用方恢复显示并重排销毁计时）；EXPIRED_DISMISS = 已过期直接收掉。 */
    sealed interface ResumeOutcome {
        data object Ignored : ResumeOutcome
        data object StayHidden : ResumeOutcome
        data object Show : ResumeOutcome
        data object ExpiredDismiss : ResumeOutcome
    }

    fun resume(reason: String): ResumeOutcome {
        if (!suppressors.remove(reason)) return ResumeOutcome.Ignored
        if (suppressors.isNotEmpty()) return ResumeOutcome.StayHidden
        if (isExpired()) {
            deadlineAt = 0L
            return ResumeOutcome.ExpiredDismiss
        }
        return ResumeOutcome.Show
    }

    fun saveFlagsBeforeSuppress(flags: Int) {
        flagsBeforeSuppress = flags
    }

    fun flagsBeforeSuppress(): Int = flagsBeforeSuppress

    /** 销毁计时排期。HOLD = 抑制中/无胶囊/未计时；FIRE_NOW = 已耗尽（调用方直接淡出）；SCHEDULE = 按剩余排期。 */
    sealed interface DismissDecision {
        data object Hold : DismissDecision
        data object FireNow : DismissDecision
        data class Schedule(val remainMs: Long) : DismissDecision
    }

    fun peekDismissDecision(hasPeekView: Boolean): DismissDecision {
        if (suppressors.isNotEmpty() || !hasPeekView) return DismissDecision.Hold
        if (deadlineAt <= 0L) return DismissDecision.Hold
        val remain = remainingMs()
        return if (remain <= 0L) DismissDecision.FireNow else DismissDecision.Schedule(remain)
    }

    /** 选图超时触发条件：卡片仍隐藏或 picker 抑制仍在（调用方销毁隐形窗口）。 */
    fun shouldDismissOnPickerTimeout(): Boolean =
        cardHiddenForPicker || "picker" in suppressors

    fun markCardHiddenForPicker(flagsBefore: Int) {
        cardHiddenForPicker = true
        cardFlagsBeforePicker = flagsBefore
    }

    fun isCardHiddenForPicker(): Boolean = cardHiddenForPicker

    /**
     * 取回选图隐藏标记：隐藏过则返回隐藏前 flags 并清除标记（调用方恢复窗口），
     * 未隐藏返回 null（调用方什么都不做）。
     */
    fun consumeCardHiddenForPicker(): Int? {
        if (!cardHiddenForPicker) return null
        cardHiddenForPicker = false
        return cardFlagsBeforePicker
    }

    /** dismissImmediate 口径：清 deadline + 全部抑制 + 卡片隐藏标记（窗口移除由调用方执行）。 */
    fun clearLifecycle() {
        deadlineAt = 0L
        suppressors.clear()
        cardHiddenForPicker = false
    }
}
