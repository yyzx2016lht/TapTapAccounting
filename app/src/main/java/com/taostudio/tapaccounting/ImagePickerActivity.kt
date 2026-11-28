package com.taostudio.tapaccounting

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import com.taostudio.tapaccounting.capture.contract.CaptureContract
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 透明中间人 Activity，专门用于从 Service/OverlayManager 中触发系统图片选择器。
 * Service 无法直接 startActivityForResult，通过此 Activity 做桥接。
 *
 * 使用方式：
 *   OverlayManager 通过广播或接口回调通知本 Activity，
 *   本 Activity 拿到图片 URI 后通过静态回调传回给 OverlayManager。
 *
 * 安全边界：本 Activity **只在主应用进程内部**被拉起（OverlayManager /
 * PendingListActivity / CaptureBridgeProvider 等，见 android:exported="false"）。
 * 它接受 EXTRA_CAPTURE_ID 并把选好的图片交给 [CaptureImageAccountingActivity]，
 * 一旦改回 exported="true"，外部任意 App 就能伪造待记 id 注入内部记账流程。
 */
class ImagePickerActivity : Activity() {

    companion object {
        private const val REQUEST_PICK_IMAGE = 1001
        const val EXTRA_MAX_ITEMS = "maxItems"
        private const val DEFAULT_MAX_ITEMS = 5

        /** P2-25: 宿主销毁时清空静态回调，避免悬挂 OverlayManager */
        fun clearCallbacks() {
            onImagesPicked = null
            onImagePicked = null
            onPickCancelled = null
        }
        var onImagesPicked: ((List<Uri>) -> Unit)? = null
        /** 单图兼容回调 */
        var onImagePicked: ((Uri) -> Unit)? = null
        var onPickCancelled: (() -> Unit)? = null

        /**
         * 统一入口：浮层（Service）里启动会落到独立任务，取消后回到原来的 App，
         * 不会把记账主界面顶到前台。Activity 里启动则留在当前任务。
         */
        fun launch(
            context: Context,
            maxItems: Int = DEFAULT_MAX_ITEMS,
            onPicked: (List<Uri>) -> Unit,
            onCancelled: () -> Unit,
        ) {
            onImagesPicked = onPicked
            onImagePicked = null
            onPickCancelled = onCancelled
            val intent = Intent(context, ImagePickerActivity::class.java).apply {
                putExtra(EXTRA_MAX_ITEMS, maxItems.coerceAtLeast(1))
                var flags = Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS or
                    Intent.FLAG_ACTIVITY_NO_ANIMATION
                if (context !is Activity) {
                    flags = flags or Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_MULTIPLE_TASK
                }
                addFlags(flags)
            }
            context.startActivity(intent)
        }
    }

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 透明窗口，不显示任何界面
        openImagePicker()
    }

    private fun openImagePicker() {
        val maxItems = intent?.getIntExtra(EXTRA_MAX_ITEMS, DEFAULT_MAX_ITEMS)
            ?.coerceAtLeast(1) ?: DEFAULT_MAX_ITEMS
        val pickerIntent = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            Intent(android.provider.MediaStore.ACTION_PICK_IMAGES).apply {
                type = "image/*"
                putExtra(android.provider.MediaStore.EXTRA_PICK_IMAGES_MAX, maxItems)
            }
        } else {
            Intent(Intent.ACTION_GET_CONTENT).apply {
                type = "image/*"
                if (maxItems > 1) putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                addCategory(Intent.CATEGORY_OPENABLE)
            }
        }
        runCatching {
            startActivityForResult(pickerIntent, REQUEST_PICK_IMAGE)
        }.onFailure {
            Toast.makeText(this, getString(R.string.image_read_failed), Toast.LENGTH_SHORT).show()
            onPickCancelled?.invoke()
            clearCallbacks()
            finish()
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_PICK_IMAGE) {
            val isCaptureMode = !intent?.getStringExtra(CaptureContract.EXTRA_CAPTURE_ID).isNullOrBlank()
            Logger.d(this, "StreamPreview", "onActivityResult: resultCode=$resultCode, data=${data != null}, clipData=${data?.clipData?.itemCount}, isCaptureMode=$isCaptureMode")
            if (resultCode == RESULT_OK && data != null) {
                val uris = mutableListOf<Uri>()
                val clipData = data.clipData
                if (clipData != null) {
                    // 多选
                    for (i in 0 until clipData.itemCount) {
                        uris.add(clipData.getItemAt(i).uri)
                    }
                } else if (data.data != null) {
                    // 单选
                    uris.add(data.data!!)
                }
                Logger.d(this, "StreamPreview", "onActivityResult: uris=${uris.size}, onImagesPicked=${onImagesPicked != null}, onImagePicked=${onImagePicked != null}")
                if (uris.isEmpty()) {
                    if (isCaptureMode) {
                        Toast.makeText(this, "未选择图片，待记仍保留", Toast.LENGTH_SHORT).show()
                    } else {
                        onPickCancelled?.invoke()
                        clearCallbacks()
                    }
                    finish()
                } else {
                    ioScope.launch {
                        val stableUris = withContext(Dispatchers.IO) {
                            uris.mapIndexedNotNull { index, uri ->
                                runCatching { copyImageToCache(uri, index) }.getOrNull()
                            }
                        }
                        if (isFinishing || isDestroyed) return@launch
                        if (stableUris.isEmpty()) {
                            Toast.makeText(this@ImagePickerActivity, getString(R.string.image_read_failed), Toast.LENGTH_SHORT).show()
                            if (!isCaptureMode) {
                                onPickCancelled?.invoke()
                                clearCallbacks()
                            }
                        } else if (isCaptureMode) {
                            // 待记图片记账：选图完成后交给 capture 专用 Activity，不走 OverlayManager 回调
                            if (!launchCaptureAccounting(stableUris)) {
                                Toast.makeText(this@ImagePickerActivity, "启动图片记账失败，待记仍保留", Toast.LENGTH_SHORT).show()
                            }
                        } else {
                            // 优先调多图回调，兼容单图回调
                            val multiCb = onImagesPicked
                            val singleCb = onImagePicked
                            clearCallbacks()
                            if (multiCb != null) {
                                multiCb(stableUris)
                            } else {
                                singleCb?.invoke(stableUris.first())
                            }
                        }
                        finish()
                    }
                    return
                }
            } else {
                if (isCaptureMode) {
                    Toast.makeText(this, "已取消图片记账，待记仍保留", Toast.LENGTH_SHORT).show()
                } else {
                    onPickCancelled?.invoke()
                    clearCallbacks()
                }
            }
        }
        finish()
    }

    /**
     * 待记图片记账模式：把已复制到缓存的图片 Uri 和 capture 上下文交给
     * [CaptureImageAccountingActivity]。返回 false 表示不是该模式。
     */
    private fun launchCaptureAccounting(uris: List<Uri>): Boolean {
        val captureId = intent?.getStringExtra(CaptureContract.EXTRA_CAPTURE_ID)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: return false
        val next = Intent(this, CaptureImageAccountingActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putStringArrayListExtra(
                CaptureImageAccountingActivity.EXTRA_IMAGE_URIS,
                ArrayList(uris.map { it.toString() })
            )
            putExtra(CaptureContract.EXTRA_CAPTURE_ID, captureId)
            intent.getStringExtra(CaptureContract.EXTRA_CAPTURE_PAYLOAD)?.let {
                putExtra(CaptureContract.EXTRA_CAPTURE_PAYLOAD, it)
            }
            intent.getStringExtra(CaptureContract.EXTRA_REQUEST_ID)?.let {
                putExtra(CaptureContract.EXTRA_REQUEST_ID, it)
            }
        }
        return try {
            startActivity(next)
            true
        } catch (t: Throwable) {
            Logger.e(this, "StreamPreview", "launchCaptureAccounting failed: ${t.message}")
            false
        }
    }

    override fun onDestroy() {
        ioScope.cancel()
        clearCallbacks()
        super.onDestroy()
    }

    private fun copyImageToCache(sourceUri: Uri, index: Int = 0): Uri {
        val input = contentResolver.openInputStream(sourceUri)
            ?: throw IllegalArgumentException("无法打开图片流")
        val imageDir = File(cacheDir, "picked_images").apply { mkdirs() }
        val outFile = File(imageDir, "receipt_${System.currentTimeMillis()}_${index}_${System.nanoTime() % 10000}.jpg")

        input.use { ins ->
            outFile.outputStream().use { outs ->
                ins.copyTo(outs)
            }
        }
        return Uri.fromFile(outFile)
    }
}
