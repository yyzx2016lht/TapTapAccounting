package com.taostudio.tapaccounting.ui.dialog

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.os.Build
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.WindowManager.BadTokenException
import android.widget.ArrayAdapter
import android.widget.ImageView
import android.widget.ListPopupWindow
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.view.ContextThemeWrapper
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import com.bumptech.glide.Glide
import com.bumptech.glide.load.engine.DiskCacheStrategy
import com.taostudio.tapaccounting.CategoryNode
import com.taostudio.tapaccounting.R
import java.io.File

/**
 * 对话框统一样式与调度入口。
 *
 * 本文件只保留：
 * 1. 窗口 / Context / Overlay 判定 / 动画 / 图标加载等共享原语；
 * 2. 居中和底部通用对话框、锚点菜单的直接实现；
 * 3. 分类、资产退款、账本时间汇率等细分实现的 thin facade（对外签名保持不变）。
 *
 * 注意：所有状态都必须参数级持有，禁止在本 object 上缓存 Activity / Context / Window / View。
 */
object OverlayDialogs {
    private const val TAG = "OverlayDialogs"

    private fun setExactVisibleRowsHeight(target: View, rowHeight: Int, rows: Int = 4) {
        if (rowHeight <= 0) return
        val lp = target.layoutParams ?: return
        val maxPickerHeight = (target.resources.displayMetrics.heightPixels * 0.46f).toInt()
        val desired = (rowHeight * rows).coerceAtMost(maxPickerHeight)
        if (lp.height != desired) {
            lp.height = desired
            target.layoutParams = lp
        }
    }

    private fun navigationBarHeight(ctx: Context): Int {
        val res = ctx.resources
        val id = res.getIdentifier("navigation_bar_height", "dimen", "android")
        return if (id > 0) res.getDimensionPixelSize(id) else 0
    }

    private fun bottomDialogYOffset(ctx: Context, legacyYOffset: Int): Int {
        if (legacyYOffset <= 0) return legacyYOffset
        val baseOffset = (48f * ctx.resources.displayMetrics.density).toInt()
        return baseOffset + navigationBarHeight(ctx)
    }

    internal fun loadSafeCategoryIcon(ctx: Context, icon: String, imageView: ImageView) {
        if (icon.isBlank()) {
            imageView.setImageDrawable(null)
            return
        }
        val file = File(icon)
        if (file.exists()) {
            Glide.with(ctx)
                .load(file)
                .diskCacheStrategy(DiskCacheStrategy.NONE)
                .skipMemoryCache(true)
                .into(imageView)
        } else {
            Glide.with(ctx)
                .load(icon)
                .diskCacheStrategy(DiskCacheStrategy.AUTOMATIC)
                .into(imageView)
        }
    }

    private fun canUseOverlayWindow(ctx: Context): Boolean {
        return if (ctx is Activity) Settings.canDrawOverlays(ctx) else true
    }

    internal fun unwrapContext(ctx: Context): Context {
        return if (ctx is ContextThemeWrapper) ctx.baseContext else ctx
    }

    internal fun shouldUseOverlayWindow(ctx: Context): Boolean {
        return unwrapContext(ctx) !is Activity
    }

    private fun isContextAlive(ctx: Context): Boolean {
        val unwrapped = unwrapContext(ctx)
        if (unwrapped !is Activity) return true
        if (unwrapped.isFinishing) return false
        return !(Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1 && unwrapped.isDestroyed)
    }

    private fun isAnchorReady(anchor: View): Boolean {
        return anchor.isAttachedToWindow && anchor.windowToken != null
    }

    private fun applyOverlayTypeIfAllowed(dialog: AlertDialog, ctx: Context) {
        if (!canUseOverlayWindow(ctx)) return
        dialog.window?.setType(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else
                WindowManager.LayoutParams.TYPE_PHONE
        )
    }

    internal fun applyBottomPickerEnterAnimation(
        dialog: AlertDialog,
        panelView: View,
        vararg contentViews: View?,
        onShown: (() -> Unit)? = null
    ) {
        dialog.setOnShowListener {
            val offsetY = 18f * panelView.resources.displayMetrics.density
            panelView.animate().cancel()
            panelView.alpha = 0f
            panelView.translationY = offsetY
            contentViews.filterNotNull().forEach { content ->
                content.animate().cancel()
                content.alpha = 0f
            }
            panelView.animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(com.taostudio.tapaccounting.ui.common.UiMotion.NORMAL)
                .setInterpolator(com.taostudio.tapaccounting.ui.common.UiMotion.STANDARD_EASING)
                .start()
            contentViews.filterNotNull().forEach { content ->
                content.animate()
                    .alpha(1f)
                    .setStartDelay(70L)
                    .setDuration(180L)
                    .start()
            }
            onShown?.invoke()
        }
    }

    private fun styleDialogWindow(
        dialog: AlertDialog,
        ctx: Context,
        widthRatio: Float = 0.86f,
        gravity: Int = Gravity.CENTER,
        y: Int = 0,
        height: Int = WindowManager.LayoutParams.WRAP_CONTENT,
        dimAmount: Float = 0.34f,
        clearDecorPadding: Boolean = false
    ) {
        dialog.window?.let { window ->
            WindowCompat.setDecorFitsSystemWindows(window, false)
            val animationStyle = if (gravity and Gravity.BOTTOM == Gravity.BOTTOM) {
                R.style.Animation_TapAccounting_BottomDialogSoft
            } else {
                R.style.Animation_TapAccounting_DialogSoft
            }
            window.setWindowAnimations(animationStyle)
            window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            window.setGravity(gravity)
            window.setDimAmount(dimAmount)
            if (clearDecorPadding) {
                window.decorView.setPadding(0, 0, 0, 0)
            }
            val width = (ctx.resources.displayMetrics.widthPixels * widthRatio).toInt()
            val resolvedY = if (gravity and Gravity.BOTTOM == Gravity.BOTTOM) {
                bottomDialogYOffset(ctx, y)
            } else {
                y
            }
            window.attributes = window.attributes.apply {
                this.width = width
                this.height = height
                this.y = resolvedY
            }
        }
    }

    internal fun showStyledDialog(
        dialog: AlertDialog,
        ctx: Context,
        widthRatio: Float = 0.86f,
        gravity: Int = Gravity.CENTER,
        y: Int = 0,
        height: Int = WindowManager.LayoutParams.WRAP_CONTENT,
        dimAmount: Float = 0.34f,
        clearDecorPadding: Boolean = false,
        applyOverlayType: Boolean = false
    ) {
        styleDialogWindow(
            dialog = dialog,
            ctx = ctx,
            widthRatio = widthRatio,
            gravity = gravity,
            y = y,
            height = height,
            dimAmount = dimAmount,
            clearDecorPadding = clearDecorPadding
        )
        if (!isContextAlive(ctx)) return
        if (applyOverlayType || shouldUseOverlayWindow(ctx)) applyOverlayTypeIfAllowed(dialog, ctx)
        try {
            dialog.show()
        } catch (e: BadTokenException) {
            Log.w(TAG, "Ignore dialog show due to invalid token: ${e.message}")
        } catch (e: IllegalStateException) {
            Log.w(TAG, "Ignore dialog show due to illegal window state: ${e.message}")
        }
    }

    fun showPageCenterDialog(
        dialog: AlertDialog,
        ctx: Context,
        widthRatio: Float = 0.88f,
        cancelOnTouchOutside: Boolean = true,
        dimAmount: Float = 0.34f,
        useSolidPanelBackground: Boolean = true,
        isDanger: Boolean = false
    ) {
        dialog.setCanceledOnTouchOutside(cancelOnTouchOutside)
        showStyledDialog(
            dialog = dialog,
            ctx = ctx,
            widthRatio = widthRatio,
            gravity = Gravity.CENTER,
            y = 0,
            height = WindowManager.LayoutParams.WRAP_CONTENT,
            dimAmount = dimAmount,
            clearDecorPadding = false,
            applyOverlayType = false
        )
        if (useSolidPanelBackground) {
            dialog.window?.setBackgroundDrawableResource(R.drawable.shape_dialog_bg)
        }
        if (isDanger) {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(
                ContextCompat.getColor(ctx, R.color.danger_color)
            )
        }
    }

    fun showOverlayCenterDialog(
        dialog: AlertDialog,
        ctx: Context,
        widthRatio: Float = 0.88f,
        cancelOnTouchOutside: Boolean = true,
        dimAmount: Float = 0.34f,
        useSolidPanelBackground: Boolean = true
    ) {
        dialog.setCanceledOnTouchOutside(cancelOnTouchOutside)
        showStyledDialog(
            dialog = dialog,
            ctx = ctx,
            widthRatio = widthRatio,
            gravity = Gravity.CENTER,
            y = 0,
            height = WindowManager.LayoutParams.WRAP_CONTENT,
            dimAmount = dimAmount,
            clearDecorPadding = false,
            applyOverlayType = true
        )
        if (useSolidPanelBackground) {
            dialog.window?.setBackgroundDrawableResource(R.drawable.shape_dialog_bg)
        }
    }

    fun showPageBottomDialog(
        dialog: AlertDialog,
        ctx: Context,
        widthRatio: Float = 0.94f,
        y: Int = 0,
        cancelOnTouchOutside: Boolean = true,
        dimAmount: Float = 0.34f,
        useSolidPanelBackground: Boolean = true
    ) {
        dialog.setCanceledOnTouchOutside(cancelOnTouchOutside)
        showStyledDialog(
            dialog = dialog,
            ctx = ctx,
            widthRatio = widthRatio,
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
            y = y,
            height = WindowManager.LayoutParams.WRAP_CONTENT,
            dimAmount = dimAmount,
            clearDecorPadding = false,
            applyOverlayType = false
        )
        if (useSolidPanelBackground) {
            dialog.window?.setBackgroundDrawableResource(R.drawable.shape_dialog_bg)
        }
    }

    fun showOverlayBottomDialog(
        dialog: AlertDialog,
        ctx: Context,
        widthRatio: Float = 0.94f,
        y: Int = 0,
        cancelOnTouchOutside: Boolean = true,
        dimAmount: Float = 0.34f,
        useSolidPanelBackground: Boolean = true
    ) {
        dialog.setCanceledOnTouchOutside(cancelOnTouchOutside)
        showStyledDialog(
            dialog = dialog,
            ctx = ctx,
            widthRatio = widthRatio,
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
            y = y,
            height = WindowManager.LayoutParams.WRAP_CONTENT,
            dimAmount = dimAmount,
            clearDecorPadding = false,
            applyOverlayType = true
        )
        if (useSolidPanelBackground) {
            dialog.window?.setBackgroundDrawableResource(R.drawable.shape_dialog_bg)
        }
    }

    fun showAnchoredMenu(ctx: Context, anchor: View, items: List<String>, onSelected: (String) -> Unit) {
        if (!isContextAlive(ctx) || !isAnchorReady(anchor) || items.isEmpty()) return
        val popup = ListPopupWindow(ctx).apply {
            setAdapter(ArrayAdapter(ctx, android.R.layout.simple_list_item_1, items))
            anchorView = anchor
            width = anchor.width
            isModal = true
            setOnItemClickListener { _, _, pos, _ ->
                onSelected(items[pos])
                dismiss()
            }
        }
        try {
            popup.show()
        } catch (e: BadTokenException) {
            Log.w(TAG, "Ignore anchored menu show due to invalid token: ${e.message}")
        } catch (e: IllegalStateException) {
            Log.w(TAG, "Ignore anchored menu show due to illegal window state: ${e.message}")
        }
    }

    // —— 以下为拆分后的 thin facade，签名 / 参数名 / 默认值必须与拆分前完全一致 ——

    fun showGridCategoryPicker(
        ctx: Context,
        currentSelectionText: String,
        type: Int,
        allowClear: Boolean = true,
        title: String? = null,
        onCancel: (() -> Unit)? = null,
        onConfirm: (String) -> Unit
    ) {
        OverlayCategoryPickerDialogs.showGridCategoryPicker(
            ctx = ctx,
            currentSelectionText = currentSelectionText,
            type = type,
            allowClear = allowClear,
            title = title,
            onCancel = onCancel,
            onConfirm = onConfirm
        )
    }

    fun showCategoryMultiPicker(
        ctx: Context,
        initialSelected: Set<String>,
        onConfirm: (Set<String>) -> Unit
    ) {
        OverlayCategoryPickerDialogs.showCategoryMultiPicker(
            ctx = ctx,
            initialSelected = initialSelected,
            onConfirm = onConfirm
        )
    }

    fun showCategorySortDialog(ctx: Context, type: Int, onSaved: (() -> Unit)? = null) {
        OverlayCategoryPickerDialogs.showCategorySortDialog(
            ctx = ctx,
            type = type,
            onSaved = onSaved
        )
    }

    fun showMigrationTargetPicker(
        ctx: Context,
        excludeIds: Set<Long>,
        title: String = ctx.getString(R.string.select_migration_target),
        dbType: Int,
        onConfirm: (CategoryNode) -> Unit
    ) {
        OverlayCategoryPickerDialogs.showMigrationTargetPicker(
            ctx = ctx,
            excludeIds = excludeIds,
            title = title,
            dbType = dbType,
            onConfirm = onConfirm
        )
    }

    fun showGridAssetPicker(
        ctx: Context,
        currentSelectionText: String,
        title: String,
        assetFilter: ((com.taostudio.tapaccounting.data.local.entity.Asset) -> Boolean)? = null,
        allowClear: Boolean = true,
        onCancel: (() -> Unit)? = null,
        onConfirm: (String) -> Unit
    ) {
        OverlayAssetAndRefundDialogs.showGridAssetPicker(
            ctx = ctx,
            currentSelectionText = currentSelectionText,
            title = title,
            assetFilter = assetFilter,
            allowClear = allowClear,
            onCancel = onCancel,
            onConfirm = onConfirm
        )
    }

    fun showRefundBillPickerDialog(
        ctx: Context,
        onConfirm: (com.taostudio.tapaccounting.data.local.entity.Bill) -> Unit,
        onDismiss: (() -> Unit)? = null,
        showUnlink: Boolean = false,
        onUnlink: (() -> Unit)? = null,
        afterTimeMillis: Long = System.currentTimeMillis() - 180L * 24 * 60 * 60 * 1000,
        defaultLimit: Int = 60,
        enableScrollPagination: Boolean = true,
        footerHintText: String? = null,
    ) {
        OverlayAssetAndRefundDialogs.showRefundBillPickerDialog(
            ctx = ctx,
            onConfirm = onConfirm,
            onDismiss = onDismiss,
            showUnlink = showUnlink,
            onUnlink = onUnlink,
            afterTimeMillis = afterTimeMillis,
            defaultLimit = defaultLimit,
            enableScrollPagination = enableScrollPagination,
            footerHintText = footerHintText
        )
    }

    fun showBookPickerDialog(
        ctx: Context,
        books: List<String>,
        currentBook: String,
        onCancel: (() -> Unit)? = null,
        onConfirm: (String) -> Unit
    ) {
        OverlayBookTimeCurrencyDialogs.showBookPickerDialog(
            ctx = ctx,
            books = books,
            currentBook = currentBook,
            onCancel = onCancel,
            onConfirm = onConfirm
        )
    }

    fun showCustomTimePicker(
        ctx: Context,
        initialTimeMillis: Long? = null,
        onConfirm: (String) -> Unit
    ) {
        OverlayBookTimeCurrencyDialogs.showCustomTimePicker(
            ctx = ctx,
            initialTimeMillis = initialTimeMillis,
            onConfirm = onConfirm
        )
    }

    fun showShizukuPrompt(ctx: Context) {
        OverlayBookTimeCurrencyDialogs.showShizukuPrompt(ctx)
    }

    fun showExchangeRateDialog(
        ctx: Context,
        sourceAmount: Double,
        sourceCurrency: String,
        targetCurrency: String,
        initialRate: Double?,
        onConfirm: (Double, Double, Double) -> Unit,
        onDismissed: (() -> Unit)? = null,
        isTransfer: Boolean = true
    ) {
        OverlayBookTimeCurrencyDialogs.showExchangeRateDialog(
            ctx = ctx,
            sourceAmount = sourceAmount,
            sourceCurrency = sourceCurrency,
            targetCurrency = targetCurrency,
            initialRate = initialRate,
            onConfirm = onConfirm,
            onDismissed = onDismissed,
            isTransfer = isTransfer
        )
    }
}
