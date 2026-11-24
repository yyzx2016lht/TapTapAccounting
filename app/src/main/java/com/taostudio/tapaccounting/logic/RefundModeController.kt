package com.taostudio.tapaccounting.logic

/**
 * 退款模式 ↔ 原账单状态机（纯 Kotlin/JVM，无 Android 依赖）。
 *
 * 由 `AccountingFormController` 抽取，行为一字不差平移：
 * - 模式位（进入/退出/是否在退款模式）唯一真相源；
 * - P0-4 未链拦截谓词唯一归口（经由 [TransferConstraintGuard]）；
 * - 原账单对象本身（含账本跟随、金额/账户/分类回填、选择器对话框、Toast）
 *   留在 `AccountingFormController`（Android/DB 侧），本类只拥有转移规则。
 *
 * 方法 ↔ 原实现对照：
 * - [enterRefundMode] ↔ AFC `enterRefundMode` 的模式位一半；
 * - [exitRefundMode] ↔ AFC `exitRefundMode` 的模式位一半；
 * - [isInRefundMode] ↔ AFC `isInRefundMode`；
 * - [shouldInterceptUnlinkedRefund]（实例）↔ AFC `interceptUnlinkedRefundIfNeeded` 的判定一半
 *   （为真时调用方弹退款来源选择器，禁止按普通收入落账）；
 * - [shouldInterceptUnlinkedRefund]（companion）↔ AFC companion 同名方法，
 *   AFC companion 仅做委托转发，外部调用方与既有单测零感知；
 * - `showRefundSourcePicker`：调用方在 [shouldInterceptUnlinkedRefund] 为真时弹选择器；
 * - `applyRefundSource`：调用方选中原账单后先落账单对象、再调 [enterRefundMode]；
 * - `clearRefundSource`：调用方用户显式退出时调 [exitRefundMode]（只有显式退出后才按普通收入走）。
 */
class RefundModeController {

    private var refundMode: Boolean = false

    /** 进入退款模式（分类行被退款来源行替换）。 */
    fun enterRefundMode() {
        refundMode = true
    }

    /** 退出退款模式（恢复分类行；调用方同时清空已选原账单对象）。 */
    fun exitRefundMode() {
        refundMode = false
    }

    /** 当前是否处于退款模式。 */
    fun isInRefundMode(): Boolean = refundMode

    /**
     * P0-4：退款模式没选原账单时是否应拦截保存。
     *
     * @param hasRefundSource 调用方持有的已选原账单是否为非空（AFC：`selectedRefundSourceBill != null`）。
     * @return true 表示调用方必须弹退款来源选择器并直接 return，禁止按普通收入落账。
     */
    fun shouldInterceptUnlinkedRefund(hasRefundSource: Boolean): Boolean =
        shouldInterceptUnlinkedRefund(refundMode, hasRefundSource)

    companion object {
        /**
         * 是否应拦截“退款模式但没选原账单”的保存（纯函数，便于单测）：
         * 退款模式下没选原账单必须弹退款选择器，禁止按普通收入落账；
         * 只有显式退出退款模式后才按普通收入走。
         * 实现见 [TransferConstraintGuard.shouldInterceptUnlinkedRefund]，此处仅委托。
         */
        fun shouldInterceptUnlinkedRefund(
            isRefundMode: Boolean,
            hasRefundSource: Boolean,
        ): Boolean = TransferConstraintGuard.shouldInterceptUnlinkedRefund(isRefundMode, hasRefundSource)
    }
}
