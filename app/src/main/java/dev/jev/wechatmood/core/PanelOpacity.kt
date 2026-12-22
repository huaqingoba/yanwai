package dev.jev.wechatmood.core

/** Drawer glass opacity, rounded to the nearest five percentage points. */
internal object PanelOpacity {
    const val KEY = "reply_panel_opacity"
    const val MIN = 0
    const val MAX = 100
    const val STEP = 5
    const val DEFAULT = 45

    fun normalize(value: Int): Int = ((value.toLong() + STEP / 2) / STEP * STEP)
        .coerceIn(MIN.toLong(), MAX.toLong()).toInt()

    fun fraction(percent: Int): Float = normalize(percent) / 100f
}
