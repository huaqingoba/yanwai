package dev.jev.wechatmood.hook

/** One ordered vocabulary for chat and Moments, including unavailable actions. */
internal enum class CardMenuAction(val itemId: Int, val label: String,
    val destructive: Boolean = false, val separatorBefore: Boolean = false) {
    COPY(0x4a455604, "复制结果"),
    SHARE(0x4a455605, "分享结果"),
    HISTORY(0x4a455606, "查看历史"),
    WEB(0x4a455609, "生成网页版解读"),
    EXPORT_IMAGE(0x4a455610, "导出图片"),
    REANALYZE(0x4a455601, "重新分析"),
    CLEAR_POST(0x4a455607, "清空本条历史", destructive = true, separatorBefore = true),
    CLEAR_ALL(0x4a455608, "清空全部历史", destructive = true),
    CLOSE(0x4a455603, "关闭卡片", separatorBefore = true),
}

internal data class CardMenuAvailability(val hasResult: Boolean, val hasHistory: Boolean, val hasAnyHistory: Boolean)
internal data class CardMenuItem(val action: CardMenuAction, val enabled: Boolean) {
    val itemId get() = action.itemId
    val label get() = action.label
}

internal object CardMenuModel {
    fun items(available: CardMenuAvailability): List<CardMenuItem> = CardMenuAction.entries.map { action ->
        CardMenuItem(action, when (action) {
            CardMenuAction.COPY, CardMenuAction.SHARE, CardMenuAction.WEB, CardMenuAction.EXPORT_IMAGE -> available.hasResult
            CardMenuAction.HISTORY, CardMenuAction.CLEAR_POST -> available.hasHistory
            CardMenuAction.CLEAR_ALL -> available.hasAnyHistory
            CardMenuAction.REANALYZE, CardMenuAction.CLOSE -> true
        })
    }
}
