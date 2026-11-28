package com.taostudio.tapaccounting.data.backup

import java.net.URI

data class CloudWebDavPreset(
    val id: String,
    val displayName: String,
    val defaultUrl: String,
    val urlHint: String,
    val guide: String
)

object CloudWebDavPresets {
    val all: List<CloudWebDavPreset> = listOf(
        CloudWebDavPreset(
            id = "cstcloud",
            displayName = "中科院·数据胶囊（推荐 · 20GB 免费不限流）",
            defaultUrl = "https://data.cstcloud.cn/dav/",
            urlHint = "https://data.cstcloud.cn/dav/",
            guide = "在 data.cstcloud.cn 实名开通后获取 WebDAV 用户名与应用密码，填入下方账号与密码即可连接。"
        ),
        CloudWebDavPreset(
            id = "jianguoyun",
            displayName = "坚果云",
            defaultUrl = "https://dav.jianguoyun.com/dav/",
            urlHint = "https://dav.jianguoyun.com/dav/",
            guide = "在坚果云网页版安全选项中生成第三方应用密码后填入下方（免费版限 1GB 上传 / 3GB 下载及请求频次）。"
        ),
        CloudWebDavPreset(
            id = "infinicloud",
            displayName = "InfiniCLOUD（20GB 免费）",
            defaultUrl = "",
            urlHint = "https://<你的节点>.teracloud.jp/dav/",
            guide = "在 InfiniCLOUD 个人中心开启「外部应用连接」后复制你的专属 WebDAV URL、连接 ID 和应用密码填入下方。"
        ),
        CloudWebDavPreset(
            id = "custom",
            displayName = "自定义 WebDAV（NAS / 自建服务）",
            defaultUrl = "",
            urlHint = "https://your-domain.example/dav/",
            guide = "填入你的 NAS 或自建 WebDAV 服务地址，需使用 HTTPS 地址，并确保路径以 /dav/ 或服务要求的前缀结尾。"
        )
    )

    fun byId(id: String): CloudWebDavPreset? = all.firstOrNull { it.id == id }

    /**
     * 统一 WebDAV 地址规范化：去空白、缺协议补 `https://`、校验 scheme/host，并保证末尾带 `/`。
     *
     * @param requireHttps 为 true 时拒绝 `http://`（备份与共享账本都要求 HTTPS）。
     * @param rejectUserInfo 为 true 时拒绝把账号密码写进 URL（备份侧策略）。
     */
    fun normalizeUrl(
        raw: String,
        requireHttps: Boolean = true,
        rejectUserInfo: Boolean = false
    ): String {
        val trimmed = raw.trim()
        require(trimmed.isNotBlank()) { "WebDAV 地址不能为空" }
        val withScheme = if (trimmed.contains("://")) trimmed else "https://$trimmed"
        val uri = runCatching { URI(withScheme) }.getOrNull()
        require(uri != null && !uri.host.isNullOrBlank()) { "WebDAV 地址无效" }
        val scheme = uri.scheme.orEmpty()
        if (requireHttps) {
            require(scheme.equals("https", ignoreCase = true)) { "WebDAV 必须使用 HTTPS 地址" }
        } else {
            require(scheme.equals("https", ignoreCase = true) || scheme.equals("http", ignoreCase = true)) {
                "WebDAV 地址无效"
            }
        }
        if (rejectUserInfo) {
            require(uri.userInfo.isNullOrBlank()) { "请勿把账号密码写入 WebDAV 地址" }
        }
        return if (withScheme.endsWith('/')) withScheme else "$withScheme/"
    }

    /** 根据完整 URL 或纯 host 给出云厂商名称；无法识别时回退到 host 或「自定义 WebDAV」。 */
    fun providerLabel(urlOrHost: String): String {
        val text = urlOrHost.trim()
        if (text.isBlank()) return "自定义 WebDAV"
        val host = runCatching {
            URI(if (text.contains("://")) text else "https://$text").host.orEmpty()
        }.getOrDefault("").lowercase()
        return when {
            host.contains("cstcloud.cn") -> "中科院·数据胶囊"
            host.contains("jianguoyun.com") -> "坚果云 WebDAV"
            host.contains("teracloud.jp") || host.contains("infini-cloud.net") -> "InfiniCLOUD"
            host.isNotBlank() -> host
            else -> "自定义 WebDAV"
        }
    }
}
