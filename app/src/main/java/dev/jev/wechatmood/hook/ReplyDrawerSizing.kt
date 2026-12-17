package dev.jev.wechatmood.hook

internal object ReplyDrawerSizing {
    // Compact labels such as "身份 · 朋友" fit while leaving room for the chevron.
    const val MIN_SELECTOR_WIDTH_DP = 92f
    const val CONTROL_GAP_DP = 8
    const val TOOL_CONTROL_HEIGHT_DP = 44
    const val TOOL_GAP_DP = 4

    /** Generated reply choices expand the drawer; topic batches keep their existing compact behavior. */
    fun expandsResults(hasResult: Boolean, hasTopicBatch: Boolean) = hasResult && !hasTopicBatch

    /** Two-line tool labels keep room to wrap even when system fonts are enlarged. */
    fun toolControlHeight(fontScale: Float): Int =
        kotlin.math.ceil(TOOL_CONTROL_HEIGHT_DP * fontScale.coerceAtLeast(1f)).toInt()

    /** Main-page selectors use three columns when they fit, then wrap to two or one. */
    fun columns(availableWidthDp: Float, fontScale: Float): Int {
        val scale = fontScale.coerceAtLeast(1f)
        return when {
            availableWidthDp >= 3 * MIN_SELECTOR_WIDTH_DP * scale + 2 * CONTROL_GAP_DP -> 3
            availableWidthDp >= 2 * MIN_SELECTOR_WIDTH_DP * scale + CONTROL_GAP_DP -> 2
            else -> 1
        }
    }

    enum class Selector { IDENTITY, EFFORT, HISTORY }

    fun selectorRows(availableWidthDp: Float, fontScale: Float): List<List<Selector>> =
        Selector.entries.chunked(columns(availableWidthDp, fontScale))

    /** Current window bounds between the status and navigation bars, including runtime cutouts. */
    fun availableHeight(screenHeight: Int, statusBarHeight: Int, navigationBarHeight: Int): Int =
        (screenHeight - statusBarHeight - navigationBarHeight).coerceAtLeast(0)

    /** Only the report reader fills the bounds; other pages keep their natural height up to 95%. */
    fun height(page: ReplyPage, available: Int, contentHeight: Int, expandResults: Boolean = false): Int =
        if (page == ReplyPage.DETAIL) available.coerceAtLeast(0)
        else {
            val cap = (available.coerceAtLeast(0) * 0.95f).toInt()
            val minimum = if (page == ReplyPage.HOME && expandResults) (available.coerceAtLeast(0) * 0.88f).toInt() else 0
            minOf(maxOf(contentHeight.coerceAtLeast(0), minimum), cap)
        }

    /** Fullscreen paints behind the visible status bar; its widgets use a separate top inset. */
    fun windowHeight(page: ReplyPage, screenHeight: Int, statusBarHeight: Int, navigationBarHeight: Int,
        fullscreen: Boolean, expandResults: Boolean = false): Int {
        if (page == ReplyPage.DETAIL && fullscreen) return screenHeight.coerceAtLeast(0)
        val available = availableHeight(screenHeight, statusBarHeight, navigationBarHeight)
        return height(page, available, available, expandResults) + navigationBarHeight
    }
}
