package dev.jev.wechatmood.hook

/** Solid fallback palette for the extension row when the host drawable cannot be inspected. */
internal object MomentsGlassPalette {
    const val DARK_FILL = 0xFF202935.toInt()
    const val LIGHT_FILL = 0xFFF4F6F8.toInt()
    const val DARK_INK = 0xFFFFFFFF.toInt()
    const val LIGHT_INK = 0xFF343A40.toInt()

    fun fill(nativeFill: Int?, darkTheme: Boolean): Int = nativeFill
        ?.takeIf { (it ushr 24) >= 0xF0 }
        ?: if (darkTheme) DARK_FILL else LIGHT_FILL

    fun ink(nativeInk: Int?, darkTheme: Boolean): Int = nativeInk
        ?.takeIf { (it ushr 24) >= 0xE0 }
        ?: if (darkTheme) DARK_INK else LIGHT_INK

    fun divider(nativeDivider: Int?, fill: Int, darkTheme: Boolean): Int = nativeDivider
        ?.takeIf { (it ushr 24) != 0 }
        ?: if (darkTheme) 0x66FFFFFF else 0x55767E82

    fun contrastRatio(first: Int, second: Int): Double {
        val a = luminance(first)
        val b = luminance(second)
        return (maxOf(a, b) + .05) / (minOf(a, b) + .05)
    }

    private fun luminance(color: Int): Double {
        fun linear(shift: Int): Double {
            val value = ((color ushr shift) and 255) / 255.0
            return if (value <= .04045) value / 12.92 else Math.pow((value + .055) / 1.055, 2.4)
        }
        return .2126 * linear(16) + .7152 * linear(8) + .0722 * linear(0)
    }
}
