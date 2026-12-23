package dev.jev.wechatmood.glass

/** Aura ik0's fixed 4x5 ColorMatrix, applied to backdrop pixels before blur and lens. */
internal object AuraColorMatrix {
    val values = floatArrayOf(
        1.3935f, -.3575f, -.0360f, 0f, 0f,
        -.1065f, 1.1425f, -.0360f, 0f, 0f,
        -.1065f, -.3575f, 1.4640f, 0f, 0f,
        0f, 0f, 0f, 1f, 0f,
    )

    fun applyInPlace(pixels: IntArray) {
        for (index in pixels.indices) pixels[index] = apply(pixels[index])
    }

    fun apply(color: Int): Int {
        val red = ((color ushr 16) and 0xff) / 255f
        val green = ((color ushr 8) and 0xff) / 255f
        val blue = (color and 0xff) / 255f
        fun channel(row: Int) = ((values[row] * red + values[row + 1] * green +
            values[row + 2] * blue + values[row + 4]).coerceIn(0f, 1f) * 255f + .5f).toInt()
        val alpha = color ushr 24 and 0xff
        return (alpha shl 24) or (channel(0) shl 16) or (channel(5) shl 8) or channel(10)
    }
}
