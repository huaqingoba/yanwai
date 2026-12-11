package dev.jev.wechatmood.hook

internal object ReplyDrawerSizing {
    // 120dp fits a short identity label, its arrow and padding at 12.5sp. Four
    // selectors need 4 × 120dp plus three 8dp gaps; scale text space with fonts.
    const val MIN_SELECTOR_WIDTH_DP = 120f
    const val CONTROL_GAP_DP = 8

    /** 1 means one row of four; 2 means two columns on two rows. Width excludes drawer padding. */
    fun columns(availableWidthDp: Float, fontScale: Float): Int =
        if (availableWidthDp >= 4 * MIN_SELECTOR_WIDTH_DP * fontScale.coerceAtLeast(1f) + 3 * CONTROL_GAP_DP) 1 else 2

    enum class Selector { IDENTITY, HISTORY, EFFORT, VARIANTS }

    fun selectorRows(availableWidthDp: Float, fontScale: Float): List<List<Selector>> =
        Selector.entries.chunked(if (columns(availableWidthDp, fontScale) == 2) 2 else 4)

    /** Follow content height; only cap overflow, never add a screen-sized empty spacer. */
    fun height(available: Int, contentHeight: Int): Int =
        minOf(contentHeight, (available * 0.95f).toInt())
}
