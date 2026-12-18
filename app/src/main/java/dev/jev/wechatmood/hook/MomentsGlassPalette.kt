package dev.jev.wechatmood.hook

/** Select a readable frosted tint from the native action ink, not the host app's day/night flag. */
internal object MomentsGlassPalette {
    /** Neutral blue-gray on dark hosts, matching WeChat's native action popup material. */
    const val DARK_FILL = 0xFF202935.toInt()
    const val LIGHT_FILL = 0xFFF4F6F8.toInt()
    // Keep enough sampled background visible to read as glass while preserving ink contrast.
    const val DARK_TINT_ALPHA = .68f
    const val LIGHT_TINT_ALPHA = .68f

    fun usesDarkSurface(textColor: Int) = luminance(textColor) >= .45
    fun fillForText(textColor: Int) = if (usesDarkSurface(textColor)) DARK_FILL else LIGHT_FILL
    fun tintAlphaForText(textColor: Int) = if (usesDarkSurface(textColor)) DARK_TINT_ALPHA else LIGHT_TINT_ALPHA

    fun contrastRatio(first: Int, second: Int): Double {
        val a = luminance(first)
        val b = luminance(second)
        return (maxOf(a, b) + .05) / (minOf(a, b) + .05)
    }

    fun composite(foreground: Int, background: Int, alpha: Float): Int {
        val amount = alpha.coerceIn(0f, 1f)
        fun channel(shift: Int) = ((((foreground ushr shift) and 255) * amount +
            ((background ushr shift) and 255) * (1f - amount) + .5f).toInt()).coerceIn(0, 255)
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
