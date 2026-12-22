package dev.jev.wechatmood.hook

internal object MomentsExportMediaSummary {
    fun summary(loaded: Boolean, images: Int, videos: Int, fallback: String, failed: Boolean): String = when {
        failed -> "媒体信息读取失败"
        loaded -> listOfNotNull(
            images.takeIf { it > 0 }?.let { "图$it" },
            videos.takeIf { it > 0 }?.let { "视频$it" },
        ).joinToString("  ·  ").ifBlank { "无媒体" }
        fallback.isNotBlank() -> fallback
        else -> "媒体读取中…"
    }
}
