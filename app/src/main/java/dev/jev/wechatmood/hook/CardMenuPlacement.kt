package dev.jev.wechatmood.hook

/** Coordinates are all relative to the overlay, after converting the screen's safe frame. */
internal object CardMenuPlacement {
    data class Bounds(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val width get() = (right - left).coerceAtLeast(1)
        val height get() = (bottom - top).coerceAtLeast(1)
    }
    data class Placement(val left: Int, val top: Int, val width: Int, val height: Int, val above: Boolean)

    fun place(anchor: Bounds, safe: Bounds, measuredWidth: Int, measuredHeight: Int, gap: Int): Placement {
        val width = measuredWidth.coerceIn(1, safe.width)
        val height = measuredHeight.coerceIn(1, safe.height)
        val below = anchor.bottom + gap.coerceAtLeast(0)
        val above = anchor.top - gap.coerceAtLeast(0) - height
        val useAbove = below + height > safe.bottom &&
            (above >= safe.top || anchor.top - safe.top > safe.bottom - anchor.bottom)
        val left = (anchor.left + (anchor.right - anchor.left - width) / 2)
            .coerceIn(safe.left, (safe.right - width).coerceAtLeast(safe.left))
        val top = (if (useAbove) above else below)
            .coerceIn(safe.top, (safe.bottom - height).coerceAtLeast(safe.top))
        return Placement(left, top, width, height, useAbove)
    }
}
