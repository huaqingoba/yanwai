package dev.jev.wechatmood.hook

internal object MomentsUserAlbumToggle {
    private const val FLUTTER_SELF_PAGE_KEY = "clicfg_sns_flutter_self_page"

    fun overrideFlutterSelfPage(key: String, originalValue: String?): String? =
        if (key == FLUTTER_SELF_PAGE_KEY) "0" else originalValue

    data class MenuState(val enabled: Boolean, val darkTheme: Boolean) {
        val description: String
            get() = if (enabled) "已显示本地缓存和已删除（点击隐藏）" else "显示本地缓存和已删除朋友圈"
        val iconTint: Int
            get() = if (enabled) MomentsGlassPalette.accent(darkTheme) else MomentsGlassPalette.ink(darkTheme)
    }

    fun nextEnabled(enabled: Boolean): Boolean = !enabled

    fun toastText(enabled: Boolean): String =
        if (enabled) "已显示本地缓存和已删除朋友圈" else "已隐藏本地缓存和已删除朋友圈"

    fun needsMenuUpdate(hasItem: Boolean, previous: MenuState?, current: MenuState): Boolean =
        !hasItem || previous != current
}
