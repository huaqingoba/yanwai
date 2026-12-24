package dev.jev.wechatmood.core

import kotlin.math.ceil
import kotlin.math.sqrt

internal object PanelBlur {
    fun radius(sigmaScreenPx: Float, textureScale: Float): Int {
        require(sigmaScreenPx.isFinite() && sigmaScreenPx >= 0f && textureScale.isFinite() && textureScale > 0f)
        if (sigmaScreenPx == 0f) return 0
        val sigma = sigmaScreenPx.toDouble() * textureScale
        return ceil((sqrt(1.0 + 4.0 * sigma * sigma) - 1.0) / 2.0).toInt().coerceIn(1, 48)
    }

    fun boxBlur(pixels: IntArray, width: Int, height: Int, radius: Int): IntArray {
        require(width > 0 && height > 0 && pixels.size.toLong() == width.toLong() * height)
        val result = pixels.copyOf()
        val boundedRadius = radius.coerceIn(0, 48)
        if (boundedRadius == 0) return result
        val scratch = IntArray(pixels.size)
        repeat(3) {
            boxPass(result, scratch, width, height, boundedRadius, vertical = false)
            boxPass(scratch, result, width, height, boundedRadius, vertical = true)
        }
        return result
    }

    private fun boxPass(source: IntArray, target: IntArray, width: Int, height: Int,
        radius: Int, vertical: Boolean) {
        val length = if (vertical) height else width
        val lines = if (vertical) width else height
        val stride = if (vertical) width else 1
        val taps = radius * 2 + 1
        val rounding = taps / 2
        for (line in 0 until lines) {
            val start = if (vertical) line else line * width
            var alpha = 0
            var red = 0
            var green = 0
            var blue = 0
            for (offset in -radius..radius) {
                val color = source[start + offset.coerceIn(0, length - 1) * stride]
                alpha += color ushr 24
                red += (color ushr 16) and 255
                green += (color ushr 8) and 255
                blue += color and 255
            }
            for (position in 0 until length) {
                target[start + position * stride] = (((alpha + rounding) / taps) shl 24) or
                    (((red + rounding) / taps) shl 16) or (((green + rounding) / taps) shl 8) or
                    ((blue + rounding) / taps)
                val leaving = source[start + (position - radius).coerceIn(0, length - 1) * stride]
                val entering = source[start + (position + radius + 1).coerceIn(0, length - 1) * stride]
                alpha += (entering ushr 24) - (leaving ushr 24)
                red += ((entering ushr 16) and 255) - ((leaving ushr 16) and 255)
                green += ((entering ushr 8) and 255) - ((leaving ushr 8) and 255)
                blue += (entering and 255) - (leaving and 255)
            }
        }
    }
}
