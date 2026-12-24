package dev.jev.wechatmood.glass

internal object NavigationIndicatorMotion {
    const val DURATION_MS = 220L
    const val WIDTH_DP = 58f
    const val HEIGHT_DP = 34f
    const val CORNER_RADIUS_DP = 17f

    fun centerX(lowerCenter: Float, upperCenter: Float, fraction: Float): Float =
        lowerCenter + (upperCenter - lowerCenter) * fraction

    fun indicatorWidthPx(itemWidthPx: Int, density: Float): Int {
        val desiredWidthPx = (WIDTH_DP * density + .5f).toInt()
        val horizontalInsetPx = (8f * density + .5f).toInt()
        val minimumWidthPx = (32f * density + .5f).toInt()
        return desiredWidthPx.coerceAtMost((itemWidthPx - horizontalInsetPx).coerceAtLeast(minimumWidthPx))
    }

    fun interpolate(start: Float, end: Float, fraction: Float): Float {
        val clamped = fraction.coerceIn(0f, 1f)
        val eased = clamped * clamped * (3f - 2f * clamped)
        return start + (end - start) * eased
    }
}

internal object FloatingNavigationGeometry {
    const val HORIZONTAL_MARGIN_DP = 16
    const val BOTTOM_MARGIN_DP = 16
    const val BAR_HEIGHT_DP = 72
    const val CONTENT_BOTTOM_PADDING_DP = 108
    const val PAGE_BOTTOM_PADDING_DP = 24
    const val CORNER_RADIUS_DP = 34
    const val ELEVATION_DP = 4
    const val MIN_TINT_ALPHA = .62f

    fun tintAlpha(base: Float, backgroundOpacity: Int): Float =
        GlassTintPolicy.alpha(base, backgroundOpacity, MIN_TINT_ALPHA)

    fun bottomMarginPx(density: Float, bottomInsetPx: Int): Int {
        require(density.isFinite() && density > 0f)
        return (BOTTOM_MARGIN_DP * density + .5f).toInt() + bottomInsetPx.coerceAtLeast(0)
    }

    fun contentBottomPaddingPx(density: Float, bottomInsetPx: Int): Int {
        require(density.isFinite() && density > 0f)
        return (CONTENT_BOTTOM_PADDING_DP * density + .5f).toInt() + bottomInsetPx.coerceAtLeast(0)
    }

    fun pageBottomPaddingPx(density: Float, bottomInsetPx: Int): Int {
        require(density.isFinite() && density > 0f)
        return (PAGE_BOTTOM_PADDING_DP * density + .5f).toInt() + bottomInsetPx.coerceAtLeast(0)
    }
}
