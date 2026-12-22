package dev.jev.wechatmood.hook

/** App-aligned ice/mint material colors used by the complete two-row Moments card. */
internal object MomentsGlassPalette {
    const val DARK_FILL = 0xFF192A24.toInt()
    const val DARK_TOP = 0xFF20312B.toInt()
    const val DARK_INK = 0xFFE1EEE6.toInt()
    const val DARK_ACCENT = 0xFF8CD7C0.toInt()
    const val DARK_BORDER = 0xFF394B40.toInt()
    const val DARK_DIVIDER = 0x8067A991.toInt()

    const val LIGHT_FILL = 0xFFF8FFFC.toInt()
    const val LIGHT_TOP = 0xFFFCFEFC.toInt()
    const val LIGHT_INK = 0xFF182B24.toInt()
    const val LIGHT_ACCENT = 0xFF20685C.toInt()
    const val LIGHT_BORDER = 0xFFD1DDD5.toInt()
    const val LIGHT_DIVIDER = 0x885C786D.toInt()

    const val PANEL_RADIUS_DP = 18f
    const val TEXT_SIZE_SP = MomentsGlassBarLayout.TEXT_SIZE_SP
    const val GLASS_TINT_ALPHA = .45f
    const val WINDOW_BLUR_RADIUS_DP = 24f
    const val LIVE_BACKDROP_INTERVAL_MS = 150L

    // Independent frost under the tint keeps ink readable over either backdrop extreme,
    // including the lens's 15% inner shadow. At least 27% of the scene remains visible.
    const val LIGHT_FROST_TOP = 0x70FFFFFF
    const val LIGHT_FROST_BOTTOM = 0x66FFFFFF
    const val DARK_FROST_TOP = 0x80000000.toInt()
    const val DARK_FROST_BOTTOM = 0x75000000

    fun fill(darkTheme: Boolean): Int = if (darkTheme) DARK_FILL else LIGHT_FILL
    fun top(darkTheme: Boolean): Int = if (darkTheme) DARK_TOP else LIGHT_TOP
    fun ink(darkTheme: Boolean): Int = if (darkTheme) DARK_INK else LIGHT_INK
    fun accent(darkTheme: Boolean): Int = if (darkTheme) DARK_ACCENT else LIGHT_ACCENT
    fun border(darkTheme: Boolean): Int = if (darkTheme) DARK_BORDER else LIGHT_BORDER
    fun divider(darkTheme: Boolean): Int = if (darkTheme) DARK_DIVIDER else LIGHT_DIVIDER
    fun frostTop(darkTheme: Boolean): Int = if (darkTheme) DARK_FROST_TOP else LIGHT_FROST_TOP
    fun frostBottom(darkTheme: Boolean): Int = if (darkTheme) DARK_FROST_BOTTOM else LIGHT_FROST_BOTTOM

    fun contrastRatio(first: Int, second: Int): Double {
        val a = luminance(first)
        val b = luminance(second)
        return (maxOf(a, b) + .05) / (minOf(a, b) + .05)
    }

    fun isNeutral(color: Int): Boolean {
        val red = (color ushr 16) and 255
        val green = (color ushr 8) and 255
        val blue = color and 255
        return maxOf(red, green, blue) - minOf(red, green, blue) <= 22
    }

    /** Composite used by tests to bound contrast over either extreme of a captured backdrop. */
    fun composite(foreground: Int, background: Int, alpha: Float): Int {
        val t = alpha.coerceIn(0f, 1f)
        fun channel(shift: Int) = ((((foreground ushr shift) and 255) * t +
            ((background ushr shift) and 255) * (1f - t) + .5f).toInt()).coerceIn(0, 255)
        return (0xFF shl 24) or (channel(16) shl 16) or (channel(8) shl 8) or channel(0)
    }

    private fun luminance(color: Int): Double {
        fun linear(shift: Int): Double {
            val value = ((color ushr shift) and 255) / 255.0
            return if (value <= .04045) value / 12.92 else Math.pow((value + .055) / 1.055, 2.4)
        }
        return .2126 * linear(16) + .7152 * linear(8) + .0722 * linear(0)
    }
}
