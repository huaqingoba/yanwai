package dev.jev.wechatmood.glass

internal object WeChatTabBarGlassGeometry {
    const val HORIZONTAL_INSET_DP = 12f
    const val BOTTOM_INSET_DP = 8f
    const val CORNER_RADIUS_DP = 34f
    const val INDICATOR_WIDTH_DP = 58f
    const val INDICATOR_HEIGHT_DP = 34f
    const val INDICATOR_DURATION_MS = 220L

    data class Capsule(val left: Float, val top: Float, val right: Float,
        val bottom: Float, val radius: Float)

    fun capsule(widthPx: Int, heightPx: Int, density: Float, bottomInsetPx: Int): Capsule? {
        require(density.isFinite() && density > 0f)
        if (widthPx <= 0 || heightPx <= 0) return null
        val inset = HORIZONTAL_INSET_DP * density
        val bottom = heightPx - BOTTOM_INSET_DP * density - bottomInsetPx.coerceAtLeast(0)
        if (widthPx - inset * 2f <= 0f || bottom <= 0f) return null
        return Capsule(inset, 0f, widthPx - inset, bottom, CORNER_RADIUS_DP * density)
    }

    fun indicatorCenterX(widthPx: Int, density: Float, tabCount: Int, index: Int): Float? {
        require(density.isFinite() && density > 0f)
        if (tabCount <= 0 || widthPx <= 0) return null
        val left = HORIZONTAL_INSET_DP * density
        val right = widthPx - left
        if (right <= left) return null
        return left + (right - left) * (index.coerceIn(0, tabCount - 1) + .5f) / tabCount
    }

    fun interpolate(start: Float, end: Float, fraction: Float): Float {
        val clamped = fraction.coerceIn(0f, 1f)
        val eased = clamped * clamped * (3f - 2f * clamped)
        return start + (end - start) * eased
    }
}
