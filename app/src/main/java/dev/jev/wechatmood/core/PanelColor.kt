package dev.jev.wechatmood.core

internal object PanelColor {
    fun mix(from: Int, to: Int, fraction: Float): Int {
        val amount = fraction.coerceIn(0f, 1f)
        fun channel(shift: Int): Int = (((from ushr shift) and 255) * (1f - amount) +
            ((to ushr shift) and 255) * amount + .5f).toInt().coerceIn(0, 255)
        return (channel(24) shl 24) or (channel(16) shl 16) or (channel(8) shl 8) or channel(0)
    }

    fun alpha(color: Int, fraction: Float): Int =
        ((color and 0x00FFFFFF) or (((color ushr 24) * fraction.coerceIn(0f, 1f) + .5f).toInt() shl 24))
}
