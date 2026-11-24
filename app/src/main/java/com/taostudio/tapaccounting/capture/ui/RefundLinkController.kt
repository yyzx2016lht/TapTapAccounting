package com.taostudio.tapaccounting.capture.ui

import com.taostudio.tapaccounting.capture.data.CaptureTypeRules
import com.taostudio.tapaccounting.capture.data.PaymentCapture

/**
 * 退款链判定唯一归口（纯 Kotlin/JVM，无 Android 依赖）。
 *
 * 由 `PendingListActivity` 抽取，行为一字不差平移：
 * - [isRefundCapture]/[isLinkedRefund] ↔ PendingList 同名私有扩展；
 * - [requiresRefundSource] ↔ 未链退款必须弹关联选择器的判定（P0-4）；
 * - [shouldBlockUnlinkedRefundImport] ↔ `directImport` L4368
 *   `refund && !asNormalIncome && (refundSourceBillId ?: 0L) <= 0L` 原样平移；
 * - [canConvertToNormalIncome] ↔ `convertRefundToNormalIncome` 入口资格：
 *   仅退款形态可走，且必须由用户显式点击触发，不得静默落账。
 *
 * 红线：`toImportBill(asNormalIncome)`（气泡侧预填独立分支）与本链路无关，
 * 绝不混用；气泡侧未链拦截仍由 [com.taostudio.tapaccounting.capture.notify.BubbleRecordPolicy]
 * 负责，本类不碰。
 */
object RefundLinkController {

    /** 是否为退款形态：`subType == 2 || needsRefundLink`（口径见 [CaptureTypeRules]）。 */
    fun isRefundCapture(item: PaymentCapture): Boolean =
        CaptureTypeRules.isRefundLike(item.subType, item.needsRefundLink)

    /** 是否为已链退款：退款形态且 `refundSourceBillId > 0`，分类由原账单继承。 */
    fun isLinkedRefund(item: PaymentCapture): Boolean =
        isRefundCapture(item) && (item.refundSourceBillId ?: 0L) > 0L

    /**
     * 是否必须先关联原账单：未链退款一律为 true。
     * 为 true 时调用方必须弹退款来源选择器，禁止按普通收入落账（P0-4）。
     */
    fun requiresRefundSource(item: PaymentCapture): Boolean =
        isRefundCapture(item) && !isLinkedRefund(item)

    /**
     * 是否允许走“转为普通收入”入口：仅退款形态（已链/未链均可，用户主动改主意）。
     * 调用方仍须由用户显式点击触发（现有 chip 点击即确认），不得静默调用。
     */
    fun canConvertToNormalIncome(item: PaymentCapture): Boolean =
        isRefundCapture(item)

    /**
     * 待记导入守卫（与 `directImport` 原实现同口径）：
     * 退款形态、未显式转普通收入、且无原账单 → 拦截，调用方弹选择器。
     */
    fun shouldBlockUnlinkedRefundImport(item: PaymentCapture, asNormalIncome: Boolean): Boolean =
        isRefundCapture(item) && !asNormalIncome && (item.refundSourceBillId ?: 0L) <= 0L
}
