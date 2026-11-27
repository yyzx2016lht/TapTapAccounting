package com.taostudio.tapaccounting

import android.widget.ImageView
import com.bumptech.glide.RequestManager
import com.bumptech.glide.load.engine.DiskCacheStrategy
import java.io.File

/**
 * 分类图标 Glide 统一出口。
 *
 * 口径：
 * - 本地内置分类图标（assets 打包，随版本走）、`text://` 首字图标、`square-grid`
 *   四格图标：一律允许内存缓存（`skipMemoryCache(false)`）+ 磁盘 `AUTOMATIC`。
 *   之前 CategorySort/Settings/OverlayDialogs/AddCategory 里对它们误用了
 *   `DiskCacheStrategy.NONE + skipMemoryCache(true)`，每次滚回都重解码，是列表
 *   滚动掉帧的来源之一。
 * - 用户本地裁剪图（`File`）：Glide 按文件 `lastModified` 签名，换图自动失效，
 *   同样可进内存/磁盘缓存。
 * - 仅聊天原图/票据文件这类一次性大图保留 `NONE + skipMemoryCache(true)`
 *  （见 `ChatMediaController` 等，那些调用点不走这里，原策略不变）。
 */
object CategoryIconGlide {

    fun loadCategoryIcon(
        requests: RequestManager,
        icon: String,
        imageView: ImageView,
        ephemeralFile: Boolean = false
    ) {
        if (icon.isBlank()) {
            imageView.setImageDrawable(null)
            return
        }
        val file = File(icon)
        if (file.exists()) {
            loadFile(requests, file, imageView, ephemeralFile)
        } else {
            requests
                .load(icon)
                .diskCacheStrategy(DiskCacheStrategy.AUTOMATIC)
                .skipMemoryCache(false)
                .into(imageView)
        }
    }

    fun loadFile(
        requests: RequestManager,
        file: File,
        imageView: ImageView,
        ephemeralFile: Boolean = false
    ) {
        if (ephemeralFile) {
            // 一次性大图（聊天原图/票据）：不落盘、不进内存。
            requests
                .load(file)
                .diskCacheStrategy(DiskCacheStrategy.NONE)
                .skipMemoryCache(true)
                .into(imageView)
        } else {
            requests
                .load(file)
                .diskCacheStrategy(DiskCacheStrategy.AUTOMATIC)
                .skipMemoryCache(false)
                .into(imageView)
        }
    }
}
