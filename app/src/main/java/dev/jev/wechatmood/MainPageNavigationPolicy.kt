package dev.jev.wechatmood

/** Only the five root tabs own the floating navigation bar. */
internal object MainPageNavigationPolicy {
    fun isPrimaryTab(pageId: Int, primaryTabs: Set<Int>): Boolean = pageId in primaryTabs
}
