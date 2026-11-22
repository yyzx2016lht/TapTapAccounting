package com.taostudio.tapaccounting.capture.bridge

/**
 * 待记桥接端点（authority / content URI）的唯一推导入口。
 *
 * 主应用与共存包（如 `com.taostudio.tapaccounting.ui_b`）的 Provider authority 由
 * manifest 的 `${applicationId}.capturebridge` 生成，所以运行时必须按当前应用包名推导，
 * 不能再硬编码 [com.taostudio.tapaccounting.capture.contract.CaptureContract.BRIDGE_AUTHORITY]。
 *
 * 拆成纯字符串函数便于 JVM 单测（不依赖 android.net.Uri）。
 */
object CaptureBridgeEndpoint {

    /** 当前包名对应的 Provider authority，例如 `com.taostudio.tapaccounting.ui_b.capturebridge`。 */
    fun authorityFor(packageName: String): String {
        val pkg = packageName.trim()
        require(pkg.isNotEmpty()) { "packageName must not be blank" }
        return "$pkg.capturebridge"
    }

    /** `ContentResolver.call()` 使用的 content URI 字符串。 */
    fun uriStringFor(packageName: String): String = "content://${authorityFor(packageName)}"
}
